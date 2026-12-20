package com.rajnishsystems.in.chatbot.service;

import com.rajnishsystems.in.chatbot.model.User;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OAuth2HandoffServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private Map<String, String> redisBackingMap;
    private OAuth2HandoffService service;

    @BeforeEach
    void setUp() {
        redisBackingMap = new ConcurrentHashMap<>();
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().doAnswer(inv -> {
            redisBackingMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> redisBackingMap.get(inv.getArgument(0)));
        lenient().when(valueOps.getAndDelete(anyString())).thenAnswer(inv -> redisBackingMap.remove(inv.getArgument(0)));

        service = new OAuth2HandoffService(redisTemplate);
    }

    @Test
    @DisplayName("Exchanges one-time handoff immediately when SHA-256(clientNonce) matches challenge and blocks replay")
    void testProofOfPossessionExchangeAndSingleUse() {
        User user = new User();
        user.setUsername("rajnish");
        user.setEmail("rc303604@gmail.com");
        user.setPasswordSet(false);

        String clientNonce = "secret-browser-nonce-value-123456";
        String challenge = OAuth2HandoffService.sha256Base64Url(clientNonce);

        String handoffId = service.createHandoff(user, challenge);
        OAuth2HandoffService.ExchangeResult result = service.exchange(handoffId, clientNonce);

        assertEquals(OAuth2HandoffService.ExchangeResult.Status.AUTHENTICATED, result.status());
        assertEquals("rajnish", result.username());
        assertTrue(result.newOAuth());

        // Single-use replay must fail
        OAuth2HandoffService.ExchangeResult replay = service.exchange(handoffId, clientNonce);
        assertEquals(OAuth2HandoffService.ExchangeResult.Status.INVALID, replay.status());
    }

    @Test
    @DisplayName("Requires explicit confirmation when cross-context browser lacks matching clientNonce")
    void testCrossContextConfirmationAndWrongTokenProtection() {
        User user = new User();
        user.setUsername("rajnish");
        user.setEmail("rc303604@gmail.com");
        user.setPasswordSet(true);

        String handoffId = service.createHandoff(user, OAuth2HandoffService.sha256Base64Url("origin-nonce"));

        // Mismatched or missing nonce must not authenticate silently
        OAuth2HandoffService.ExchangeResult missingNonce = service.exchange(handoffId, "");
        assertEquals(OAuth2HandoffService.ExchangeResult.Status.CONFIRMATION_REQUIRED, missingNonce.status());
        assertEquals("rc303604@gmail.com", missingNonce.email());
        assertEquals("rajnish", missingNonce.username());
        assertNotNull(missingNonce.confirmToken());

        // Wrong confirmToken must fail AND keep valid handoff alive
        assertTrue(service.confirm(handoffId, "wrong-confirm-token").isEmpty());

        // Valid confirmToken completes sign-in and consumes handoff
        var confirmed = service.confirm(handoffId, missingNonce.confirmToken());
        assertTrue(confirmed.isPresent());
        assertEquals("rajnish", confirmed.get().username());
        assertFalse(confirmed.get().newOAuth());

        // Replay confirm must fail
        assertTrue(service.confirm(handoffId, missingNonce.confirmToken()).isEmpty());
    }

    @Test
    @DisplayName("Falls back gracefully to bounded memory store when Redis fails")
    void testRedisFailureFallback() {
        StringRedisTemplate brokenRedis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> brokenOps = org.mockito.Mockito.mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(brokenOps);
        org.mockito.Mockito.doThrow(new QueryTimeoutException("Redis down"))
                .when(brokenOps).set(anyString(), anyString(), any(Duration.class));
        when(brokenOps.get(anyString())).thenThrow(new QueryTimeoutException("Redis down"));
        when(brokenOps.getAndDelete(anyString())).thenThrow(new QueryTimeoutException("Redis down"));

        OAuth2HandoffService fallbackService = new OAuth2HandoffService(brokenRedis);

        User user = new User();
        user.setUsername("fallback_user");
        user.setEmail("fallback@example.com");
        user.setPasswordSet(true);

        String nonce = "nonce-when-redis-down";
        String handoffId = fallbackService.createHandoff(user, OAuth2HandoffService.sha256Base64Url(nonce));
        OAuth2HandoffService.ExchangeResult res = fallbackService.exchange(handoffId, nonce);

        assertEquals(OAuth2HandoffService.ExchangeResult.Status.AUTHENTICATED, res.status());
        assertEquals("fallback_user", res.username());
    }
}
