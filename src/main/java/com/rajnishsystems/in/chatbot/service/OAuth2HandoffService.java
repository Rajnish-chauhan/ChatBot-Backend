package com.rajnishsystems.in.chatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajnishsystems.in.chatbot.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Iterator;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages short-lived, single-use OAuth2 login handoffs when the callback arrives without the
 * HTTP binding cookie (e.g., cross-browser preview handoffs or strict cookie partitioning).
 * Prevents silent Login CSRF by requiring either SHA-256 proof-of-possession of the initiating
 * browser's nonce or explicit user confirmation of the verified Google account email.
 */
@Service
public class OAuth2HandoffService {

    private static final Logger log = LoggerFactory.getLogger(OAuth2HandoffService.class);
    private static final String REDIS_KEY_PREFIX = "oauth2:handoff:";
    private static final Duration HANDOFF_TTL = Duration.ofMinutes(3);
    private static final int MAX_FALLBACK_ENTRIES = 1024;
    private static final int MAX_ID_LENGTH = 128;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentHashMap<String, HandoffRecord> fallbackStore = new ConcurrentHashMap<>();

    @Autowired
    public OAuth2HandoffService(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null);
    }

    public OAuth2HandoffService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public String createHandoff(User user, String expectedChallenge) {
        String handoffId = randomToken(24);
        String confirmToken = randomToken(24);
        String cleanChallenge = (expectedChallenge != null && !expectedChallenge.isBlank())
                ? expectedChallenge.trim()
                : null;

        HandoffRecord record = new HandoffRecord(
                handoffId,
                user.getUsername(),
                user.getEmail(),
                cleanChallenge,
                confirmToken,
                !user.isPasswordSet(),
                System.currentTimeMillis() + HANDOFF_TTL.toMillis()
        );

        saveRecord(handoffId, record);
        return handoffId;
    }

    public ExchangeResult exchange(String handoffId, String clientNonce) {
        if (!isValidTokenFormat(handoffId)) {
            return ExchangeResult.invalid();
        }

        HandoffRecord peeked = peekRecord(handoffId);
        if (peeked == null || isExpired(peeked)) {
            if (peeked != null) {
                consumeRecord(handoffId);
            }
            return ExchangeResult.invalid();
        }

        if (peeked.expectedChallenge() != null
                && clientNonce != null
                && !clientNonce.isBlank()
                && clientNonce.length() <= 256) {
            String actualChallenge = sha256Base64Url(clientNonce.trim());
            if (constantTimeEquals(peeked.expectedChallenge(), actualChallenge)) {
                HandoffRecord consumed = consumeRecord(handoffId);
                if (consumed == null || isExpired(consumed)) {
                    return ExchangeResult.invalid();
                }
                return ExchangeResult.authenticated(consumed.username(), consumed.newOAuth());
            }
        }

        return ExchangeResult.confirmationRequired(
                peeked.email(),
                peeked.username(),
                peeked.confirmToken()
        );
    }

    public Optional<AuthenticatedHandoff> confirm(String handoffId, String confirmToken) {
        if (!isValidTokenFormat(handoffId) || !isValidTokenFormat(confirmToken)) {
            return Optional.empty();
        }

        HandoffRecord peeked = peekRecord(handoffId);
        if (peeked == null || isExpired(peeked)) {
            if (peeked != null) {
                consumeRecord(handoffId);
            }
            return Optional.empty();
        }

        if (!constantTimeEquals(peeked.confirmToken(), confirmToken)) {
            return Optional.empty();
        }

        HandoffRecord consumed = consumeRecord(handoffId);
        if (consumed == null || isExpired(consumed) || !constantTimeEquals(consumed.confirmToken(), confirmToken)) {
            return Optional.empty();
        }

        return Optional.of(new AuthenticatedHandoff(consumed.username(), consumed.newOAuth()));
    }

    public static String sha256Base64Url(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hashed);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void saveRecord(String handoffId, HandoffRecord record) {
        pruneExpiredFallback();
        if (fallbackStore.size() >= MAX_FALLBACK_ENTRIES) {
            Iterator<String> keys = fallbackStore.keySet().iterator();
            if (keys.hasNext()) {
                fallbackStore.remove(keys.next());
            }
        }
        fallbackStore.put(handoffId, record);

        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    REDIS_KEY_PREFIX + handoffId,
                    objectMapper.writeValueAsString(record),
                    HANDOFF_TTL
            );
        } catch (Exception ex) {
            log.warn("Failed to persist OAuth2 handoff in Redis (using fallback): {}", ex.getMessage());
        }
    }

    private HandoffRecord peekRecord(String handoffId) {
        if (redisTemplate != null) {
            try {
                String json = redisTemplate.opsForValue().get(REDIS_KEY_PREFIX + handoffId);
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, HandoffRecord.class);
                }
            } catch (Exception ex) {
                log.warn("Failed to read OAuth2 handoff from Redis (checking fallback): {}", ex.getMessage());
            }
        }
        return fallbackStore.get(handoffId);
    }

    private HandoffRecord consumeRecord(String handoffId) {
        HandoffRecord fallback = fallbackStore.remove(handoffId);
        if (redisTemplate == null) {
            return fallback;
        }
        try {
            String json = redisTemplate.opsForValue().getAndDelete(REDIS_KEY_PREFIX + handoffId);
            if (json != null && !json.isBlank()) {
                return objectMapper.readValue(json, HandoffRecord.class);
            }
        } catch (Exception ex) {
            log.warn("Failed to consume OAuth2 handoff from Redis (checking fallback): {}", ex.getMessage());
        }
        return fallback;
    }

    private void pruneExpiredFallback() {
        long now = System.currentTimeMillis();
        fallbackStore.entrySet().removeIf(entry -> entry.getValue().expiresAtEpochMs() <= now);
    }

    private static boolean isExpired(HandoffRecord record) {
        return record.expiresAtEpochMs() <= System.currentTimeMillis();
    }

    private static boolean isValidTokenFormat(String token) {
        return token != null && !token.isBlank() && token.length() <= MAX_ID_LENGTH;
    }

    private static String randomToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    record HandoffRecord(
            String handoffId,
            String username,
            String email,
            String expectedChallenge,
            String confirmToken,
            boolean newOAuth,
            long expiresAtEpochMs
    ) {
    }

    public record AuthenticatedHandoff(String username, boolean newOAuth) {
    }

    public record ExchangeResult(
            Status status,
            String username,
            String email,
            String confirmToken,
            boolean newOAuth
    ) {
        public enum Status {
            AUTHENTICATED,
            CONFIRMATION_REQUIRED,
            INVALID
        }

        static ExchangeResult authenticated(String username, boolean newOAuth) {
            return new ExchangeResult(Status.AUTHENTICATED, username, null, null, newOAuth);
        }

        static ExchangeResult confirmationRequired(String email, String username, String confirmToken) {
            return new ExchangeResult(Status.CONFIRMATION_REQUIRED, username, email, confirmToken, false);
        }

        static ExchangeResult invalid() {
            return new ExchangeResult(Status.INVALID, null, null, null, false);
        }
    }
}
