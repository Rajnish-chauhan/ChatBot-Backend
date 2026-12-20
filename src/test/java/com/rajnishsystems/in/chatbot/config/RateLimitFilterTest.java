package com.rajnishsystems.in.chatbot.config;

import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.RateLimitingService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RateLimitFilterTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private FilterChain filterChain;

    private RateLimitFilter rateLimitFilter;

    @BeforeEach
    void setUp() {
        rateLimitFilter = new RateLimitFilter(userRepository, new RateLimitingService(), false);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Guest chat stream enforces 10/day per IP regardless of changing X-Device-Id")
    void testGuestChatLimitCannotBeBypassedViaDeviceId() throws Exception {
        User guest = new User();
        guest.setUsername("guest_abc123");
        guest.setGuest(true);
        when(userRepository.findByUsername("guest_abc123")).thenReturn(Optional.of(guest));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("guest_abc123", null, List.of())
        );

        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/101/stream");
            req.setRemoteAddr("198.51.100.10");
            req.addHeader("X-Device-Id", "device_" + i);
            MockHttpServletResponse res = new MockHttpServletResponse();

            rateLimitFilter.doFilterInternal(req, res, filterChain);
            assertEquals(200, res.getStatus());
            assertEquals(String.valueOf(9 - i), res.getHeader("X-Rate-Limit-Remaining"));
        }

        MockHttpServletRequest blockedReq = new MockHttpServletRequest("POST", "/api/chat/101/stream");
        blockedReq.setRemoteAddr("198.51.100.10");
        blockedReq.addHeader("X-Device-Id", "brand_new_device_id");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();

        rateLimitFilter.doFilterInternal(blockedReq, blockedRes, filterChain);

        assertEquals(429, blockedRes.getStatus());
        assertEquals("0", blockedRes.getHeader("X-Rate-Limit-Remaining"));
        assertNotNull(blockedRes.getHeader("X-Rate-Limit-Retry-After-Seconds"));
        assertTrue(blockedRes.getContentAsString().contains("\"isGuest\": true"));
        verify(filterChain, times(10)).doFilter(any(), any());
    }

    @Test
    @DisplayName("OTP send limit ignores spoofed X-Forwarded-For from public client IPs")
    void testOtpSendRateLimitIgnoresSpoofedForwardedFor() throws Exception {
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/send-otp");
            req.setRemoteAddr("203.0.113.55");
            req.addHeader("X-Forwarded-For", "192.0.2." + (i + 1));
            MockHttpServletResponse res = new MockHttpServletResponse();

            rateLimitFilter.doFilterInternal(req, res, filterChain);
            assertEquals(200, res.getStatus());
        }

        MockHttpServletRequest blockedReq = new MockHttpServletRequest("POST", "/api/auth/send-otp");
        blockedReq.setRemoteAddr("203.0.113.55");
        blockedReq.addHeader("X-Forwarded-For", "192.0.2.250");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();

        rateLimitFilter.doFilterInternal(blockedReq, blockedRes, filterChain);

        assertEquals(429, blockedRes.getStatus());
        assertTrue(blockedRes.getContentAsString().contains("RATE_LIMIT_EXCEEDED"));
        verify(filterChain, times(5)).doFilter(any(), any());
    }

    @Test
    @DisplayName("Voice transcription endpoint enforces per-guest daily rate limit")
    void testAudioTranscribeRateLimited() throws Exception {
        User guest = new User();
        guest.setUsername("guest_audio");
        guest.setGuest(true);
        when(userRepository.findByUsername("guest_audio")).thenReturn(Optional.of(guest));

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("guest_audio", null, List.of())
        );

        for (int i = 0; i < 15; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/transcribe");
            req.setRemoteAddr("198.51.100.25");
            MockHttpServletResponse res = new MockHttpServletResponse();

            rateLimitFilter.doFilterInternal(req, res, filterChain);
            assertEquals(200, res.getStatus());
        }

        MockHttpServletRequest blockedReq = new MockHttpServletRequest("POST", "/api/chat/transcribe");
        blockedReq.setRemoteAddr("198.51.100.25");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();

        rateLimitFilter.doFilterInternal(blockedReq, blockedRes, filterChain);

        assertEquals(429, blockedRes.getStatus());
        assertTrue(blockedRes.getContentAsString().contains("LIMIT_REACHED"));
        verify(filterChain, times(15)).doFilter(any(), any());
    }

    @Test
    @DisplayName("RateLimitingService uses Redis fixed-window script and falls back to Bucket4j if Redis throws")
    @SuppressWarnings("unchecked")
    void testRateLimitingServiceRedisAndFallback() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenReturn(List.of(1L, 60_000L))
                .thenReturn(List.of(2L, 59_000L))
                .thenThrow(new RuntimeException("Redis timeout"));

        RateLimitingService service = new RateLimitingService(redisTemplate);

        var first = service.tryConsume("chat:user:test", 1, java.time.Duration.ofMinutes(1));
        assertTrue(first.isConsumed());
        assertEquals(0L, first.getRemainingTokens());

        var second = service.tryConsume("chat:user:test", 1, java.time.Duration.ofMinutes(1));
        assertFalse(second.isConsumed());

        // Falls back to in-memory Bucket4j cleanly on Redis exception
        var fallback = service.tryConsume("chat:user:fallback", 2, java.time.Duration.ofMinutes(1));
        assertTrue(fallback.isConsumed());
        assertEquals(1L, fallback.getRemainingTokens());
    }

    @Test
    @DisplayName("Path canonicalization blocks matrix params, duplicate slashes, dot segments, and percent encoding bypasses")
    void testPathCanonicalizationBlocksBypassVariants() throws Exception {
        for (int i = 0; i < 15; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("198.51.100.88");
            MockHttpServletResponse res = new MockHttpServletResponse();
            rateLimitFilter.doFilterInternal(req, res, filterChain);
            assertEquals(200, res.getStatus());
        }

        for (String bypassPath : List.of(
                "/api/auth/login;jsessionid=evil",
                "//api/auth/login/",
                "/api/foo/../auth/%6cogin",
                "/api/auth/login;v=1/."
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", bypassPath);
            req.setRemoteAddr("198.51.100.88");
            MockHttpServletResponse res = new MockHttpServletResponse();
            rateLimitFilter.doFilterInternal(req, res, filterChain);
            assertEquals(429, res.getStatus(), "Expected rate limit enforcement on bypass path: " + bypassPath);
        }
        verify(filterChain, times(15)).doFilter(any(), any());
    }
}
