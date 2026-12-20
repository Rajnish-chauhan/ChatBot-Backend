package com.rajnishsystems.in.chatbot.service;

import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UsernameAvailabilityServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private UsernameAvailabilityService service;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        service = new UsernameAvailabilityService(userRepository, redisTemplate);
    }

    @Test
    @DisplayName("Should return cached Redis result without hitting PostgreSQL")
    void testCacheHitSkipsDatabase() {
        when(valueOps.get("username:exists:rajnish")).thenReturn("1");
        when(valueOps.get("username:exists:fresh_user")).thenReturn("0");

        assertTrue(service.isUsernameTaken(" rajnish "));
        assertFalse(service.isUsernameTaken("fresh_user"));

        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("Should query PostgreSQL on Redis miss and populate cache")
    void testCacheMissPopulatesRedis() {
        when(valueOps.get("username:exists:new_dev")).thenReturn(null);
        when(userRepository.existsByUsername("new_dev")).thenReturn(false);

        assertFalse(service.isUsernameTaken("new_dev"));

        verify(userRepository).existsByUsername("new_dev");
        verify(valueOps).set("username:exists:new_dev", "0", Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("Should gracefully fall back to PostgreSQL when Redis throws an error")
    void testRedisFailureFallsBackToDatabase() {
        when(valueOps.get("username:exists:rajnish")).thenThrow(new QueryTimeoutException("Redis down"));
        doThrow(new QueryTimeoutException("Redis down"))
                .when(valueOps).set(eq("username:exists:rajnish"), eq("1"), any(Duration.class));
        when(userRepository.existsByUsername("rajnish")).thenReturn(true);

        assertTrue(service.isUsernameTaken("rajnish"));
        verify(userRepository).existsByUsername("rajnish");
    }

    @Test
    @DisplayName("Should mark newly claimed usernames as taken and evict deleted or renamed ones")
    void testMarkAndEvict() {
        service.markUsernameTaken("claimed_user");
        service.evictUsername("old_user");

        verify(valueOps).set("username:exists:claimed_user", "1", Duration.ofMinutes(30));
        verify(redisTemplate).delete("username:exists:old_user");
    }
}
