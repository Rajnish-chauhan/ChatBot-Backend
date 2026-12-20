package com.rajnishsystems.in.chatbot.service;

import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;

@Service
public class UsernameAvailabilityService {

    private static final Logger log = LoggerFactory.getLogger(UsernameAvailabilityService.class);
    private static final String CACHE_KEY_PREFIX = "username:exists:";
    private static final Duration TAKEN_TTL = Duration.ofMinutes(30);
    private static final Duration AVAILABLE_TTL = Duration.ofMinutes(5);

    private final UserRepository userRepository;
    private final StringRedisTemplate redisTemplate;

    @Autowired
    public UsernameAvailabilityService(
            UserRepository userRepository,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(userRepository, redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null);
    }

    public UsernameAvailabilityService(UserRepository userRepository, StringRedisTemplate redisTemplate) {
        this.userRepository = userRepository;
        this.redisTemplate = redisTemplate;
    }

    public boolean isUsernameTaken(String rawUsername) {
        if (rawUsername == null || rawUsername.isBlank()) {
            return false;
        }

        String cleanUsername = rawUsername.trim();
        String key = CACHE_KEY_PREFIX + cleanUsername;

        if (redisTemplate != null) {
            try {
                String cached = redisTemplate.opsForValue().get(key);
                if ("1".equals(cached)) {
                    return true;
                }
                if ("0".equals(cached)) {
                    return false;
                }
            } catch (Exception ex) {
                log.warn("Redis read failed during username check (falling back to DB): {}", ex.getMessage());
            }
        }

        boolean exists = userRepository.existsByUsername(cleanUsername);
        cacheState(cleanUsername, exists);
        return exists;
    }

    public void markUsernameTaken(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        cacheState(username.trim(), true);
    }

    public void evictUsername(String username) {
        if (username == null || username.isBlank() || redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.delete(CACHE_KEY_PREFIX + username.trim());
        } catch (Exception ex) {
            log.warn("Redis cache eviction failed for username '{}': {}", username, ex.getMessage());
        }
    }

    private void cacheState(String cleanUsername, boolean exists) {
        if (redisTemplate == null) {
            return;
        }
        try {
            String key = CACHE_KEY_PREFIX + cleanUsername;
            String value = exists ? "1" : "0";
            Duration ttl = exists ? TAKEN_TTL : AVAILABLE_TTL;
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (Exception ex) {
            log.warn("Redis cache write failed for username '{}' (continuing with DB): {}", cleanUsername, ex.getMessage());
        }
    }
}
