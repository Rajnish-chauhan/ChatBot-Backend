package com.rajnishsystems.in.chatbot.config;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import java.net.HttpCookie;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResilientOAuth2AuthorizationRequestRepositoryTest {

    private static final String TEST_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private Map<String, String> redisBackingMap;
    private ResilientOAuth2AuthorizationRequestRepository repository;

    @BeforeEach
    void setUp() {
        redisBackingMap = new ConcurrentHashMap<>();
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().doAnswer(inv -> {
            String key = inv.getArgument(0);
            String val = inv.getArgument(1);
            redisBackingMap.put(key, val);
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(valueOps.get(anyString())).thenAnswer(inv -> redisBackingMap.get(inv.getArgument(0)));
        lenient().when(valueOps.getAndDelete(anyString())).thenAnswer(inv -> redisBackingMap.remove(inv.getArgument(0)));

        repository = new ResilientOAuth2AuthorizationRequestRepository(redisTemplate, TEST_SECRET);
    }

    @Test
    @DisplayName("Round-trips OAuth2AuthorizationRequest across simulated restart with PKCE and OIDC attributes")
    void testSaveLoadRemoveAcrossRestart() {
        OAuth2AuthorizationRequest authRequest = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("test-google-client-id.apps.googleusercontent.com")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .scopes(Set.of("openid", "profile", "email"))
                .state("state-abc-123")
                .additionalParameters(Map.of(
                        "nonce", "hashed-nonce-xyz",
                        "code_challenge", "pkce-challenge-value",
                        "code_challenge_method", "S256"
                ))
                .attributes(Map.of(
                        "registration_id", "google",
                        "nonce", "raw-nonce-secret",
                        "code_verifier", "raw-code-verifier-secret"
                ))
                .authorizationRequestUri("https://accounts.google.com/o/oauth2/v2/auth?response_type=code&state=state-abc-123")
                .build();

        MockHttpServletRequest startReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        startReq.setScheme("http");
        startReq.setServerName("localhost");
        startReq.setServerPort(8080);
        MockHttpServletResponse startResp = new MockHttpServletResponse();

        repository.saveAuthorizationRequest(authRequest, startReq, startResp);

        String setCookieHeader = startResp.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookieHeader);
        assertTrue(setCookieHeader.contains(ResilientOAuth2AuthorizationRequestRepository.BINDING_COOKIE_NAME + "="));
        assertTrue(setCookieHeader.contains("HttpOnly"));
        assertTrue(setCookieHeader.contains("SameSite=Lax"));
        assertFalse(setCookieHeader.contains("Secure"));

        Cookie bindingCookie = parseCookie(setCookieHeader);

        // Simulate a backend / DevTools restart with a brand new repository instance sharing Redis + JWT secret
        ResilientOAuth2AuthorizationRequestRepository restartedRepo =
                new ResilientOAuth2AuthorizationRequestRepository(redisTemplate, TEST_SECRET);

        MockHttpServletRequest callbackReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callbackReq.setParameter("state", "state-abc-123");
        callbackReq.setParameter("code", "google-auth-code");
        callbackReq.setCookies(bindingCookie);

        OAuth2AuthorizationRequest loaded = restartedRepo.loadAuthorizationRequest(callbackReq);
        assertEquals(authRequest, loaded);

        MockHttpServletResponse callbackResp = new MockHttpServletResponse();
        OAuth2AuthorizationRequest removed = restartedRepo.removeAuthorizationRequest(callbackReq, callbackResp);
        assertEquals(authRequest, removed);

        // Clearing cookie should be emitted with Max-Age=0
        String clearCookieHeader = callbackResp.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(clearCookieHeader);
        assertTrue(clearCookieHeader.contains("Max-Age=0"));

        // Second replay with same state and cookie must fail
        MockHttpServletResponse replayResp = new MockHttpServletResponse();
        assertNull(restartedRepo.removeAuthorizationRequest(callbackReq, replayResp));
    }

    @Test
    @DisplayName("Supports concurrent OAuth2 tabs for same browser without overwriting earlier state")
    void testConcurrentTabsPreserveBothStates() {
        OAuth2AuthorizationRequest req1 = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("state-tab-1")
                .build();
        OAuth2AuthorizationRequest req2 = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("state-tab-2")
                .build();

        MockHttpServletRequest tab1Start = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        MockHttpServletResponse tab1StartResp = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(req1, tab1Start, tab1StartResp);
        Cookie browserCookie = parseCookie(tab1StartResp.getHeader(HttpHeaders.SET_COOKIE));

        MockHttpServletRequest tab2Start = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        tab2Start.setCookies(browserCookie);
        MockHttpServletResponse tab2StartResp = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(req2, tab2Start, tab2StartResp);

        // Completing Tab 1 must still succeed even though Tab 2 initiated afterward
        MockHttpServletRequest tab1Callback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        tab1Callback.setParameter("state", "state-tab-1");
        tab1Callback.setCookies(browserCookie);
        assertEquals(req1, repository.removeAuthorizationRequest(tab1Callback, new MockHttpServletResponse()));

        // Tab 2 state must also still be valid using same browser binding
        MockHttpServletRequest tab2Callback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        tab2Callback.setParameter("state", "state-tab-2");
        tab2Callback.setCookies(browserCookie);
        assertEquals(req2, repository.removeAuthorizationRequest(tab2Callback, new MockHttpServletResponse()));
    }

    @Test
    @DisplayName("Rejects tampered or mismatched binding cookies without burning victim state")
    void testTamperedCookieRejectedAndPreservesVictimState() {
        OAuth2AuthorizationRequest victimReq = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("victim-state-999")
                .build();

        MockHttpServletRequest victimStart = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        MockHttpServletResponse victimStartResp = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(victimReq, victimStart, victimStartResp);
        Cookie victimCookie = parseCookie(victimStartResp.getHeader(HttpHeaders.SET_COOKIE));

        // 1. Forged / tampered cookie must fail and MUST NOT delete victim's state
        MockHttpServletRequest forgedCallback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        forgedCallback.setParameter("state", "victim-state-999");
        forgedCallback.setCookies(new Cookie(
                ResilientOAuth2AuthorizationRequestRepository.BINDING_COOKIE_NAME,
                "forgedBinding.invalidSignature"
        ));
        assertNull(repository.removeAuthorizationRequest(forgedCallback, new MockHttpServletResponse()));

        // 2. Different browser's valid binding cookie must fail AND preserve victim's state
        MockHttpServletRequest otherStart = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        MockHttpServletResponse otherStartResp = new MockHttpServletResponse();
        OAuth2AuthorizationRequest otherReq = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("other-state-888")
                .build();
        repository.saveAuthorizationRequest(otherReq, otherStart, otherStartResp);
        Cookie otherCookie = parseCookie(otherStartResp.getHeader(HttpHeaders.SET_COOKIE));

        MockHttpServletRequest mismatchedCallback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        mismatchedCallback.setParameter("state", "victim-state-999");
        mismatchedCallback.setCookies(otherCookie);
        assertNull(repository.removeAuthorizationRequest(mismatchedCallback, new MockHttpServletResponse()));

        // 3. Victim's own legitimate callback still succeeds and sets ATTR_COOKIE_VERIFIED = true
        MockHttpServletRequest legitimateCallback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        legitimateCallback.setParameter("state", "victim-state-999");
        legitimateCallback.setCookies(victimCookie);
        assertEquals(victimReq, repository.removeAuthorizationRequest(legitimateCallback, new MockHttpServletResponse()));
        assertEquals(Boolean.TRUE, legitimateCallback.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED));
    }

    @Test
    @DisplayName("Delegates cookie-less callback with valid state to one-time clientChallenge handoff")
    void testCookieLessCallbackDelegatesToClientChallengeHandoff() {
        OAuth2AuthorizationRequest authReq = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("cookieless-state-555")
                .build();

        String challenge = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AbCdE";
        MockHttpServletRequest startReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        startReq.setParameter(ResilientOAuth2AuthorizationRequestRepository.CLIENT_CHALLENGE_PARAM, challenge);
        MockHttpServletResponse startResp = new MockHttpServletResponse();

        repository.saveAuthorizationRequest(authReq, startReq, startResp);

        // Simulate browser dropping cookies across accounts.google.com redirect
        MockHttpServletRequest callbackReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callbackReq.setParameter("state", "cookieless-state-555");
        OAuth2AuthorizationRequest restored = repository.removeAuthorizationRequest(callbackReq, new MockHttpServletResponse());

        assertEquals(authReq, restored);
        assertEquals(Boolean.FALSE, callbackReq.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED));
        assertEquals(challenge, callbackReq.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_CLIENT_CHALLENGE));

        // State must still be single-use even in handoff path
        assertNull(repository.removeAuthorizationRequest(callbackReq, new MockHttpServletResponse()));
    }

    @Test
    @DisplayName("Uses bounded in-memory fallback on Redis exception and sets Secure cookie for HTTPS")
    void testFallbackAndSecureFlag() {
        StringRedisTemplate brokenRedis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> brokenOps = org.mockito.Mockito.mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(brokenOps);
        org.mockito.Mockito.doThrow(new QueryTimeoutException("Redis down"))
                .when(brokenOps).set(anyString(), anyString(), any(Duration.class));
        when(brokenOps.get(anyString())).thenThrow(new QueryTimeoutException("Redis down"));
        when(brokenOps.getAndDelete(anyString())).thenThrow(new QueryTimeoutException("Redis down"));

        ResilientOAuth2AuthorizationRequestRepository fallbackRepo =
                new ResilientOAuth2AuthorizationRequestRepository(brokenRedis, TEST_SECRET);

        OAuth2AuthorizationRequest authRequest = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("https://chatbot.rajnishsystems.in/login/oauth2/code/google")
                .state("fallback-state-1")
                .build();

        MockHttpServletRequest httpsReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        httpsReq.addHeader("X-Forwarded-Proto", "https");
        MockHttpServletResponse httpsResp = new MockHttpServletResponse();

        fallbackRepo.saveAuthorizationRequest(authRequest, httpsReq, httpsResp);
        String header = httpsResp.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(header);
        assertTrue(header.contains("Secure"));
        assertTrue(header.contains("SameSite=Lax"));

        MockHttpServletRequest callbackReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callbackReq.addHeader("X-Forwarded-Proto", "https");
        callbackReq.setParameter("state", "fallback-state-1");
        callbackReq.setCookies(parseCookie(header));

        assertEquals(authRequest, fallbackRepo.removeAuthorizationRequest(callbackReq, new MockHttpServletResponse()));
    }

    @Test
    @DisplayName("Preserves allowlisted frontend origin across OAuth2 redirect and rejects untrusted origins")
    void testFrontendOriginValidationAndClearStaleCookie() {
        OAuth2AuthorizationRequest validOriginReq = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("origin-state-1")
                .build();

        MockHttpServletRequest startReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        startReq.setParameter(ResilientOAuth2AuthorizationRequestRepository.FRONTEND_ORIGIN_PARAM, "http://127.0.0.1:5173");
        MockHttpServletResponse startResp = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(validOriginReq, startReq, startResp);

        Cookie bindingCookie = parseCookie(startResp.getHeader(HttpHeaders.SET_COOKIE));
        MockHttpServletRequest callbackReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callbackReq.setParameter("state", "origin-state-1");
        callbackReq.setCookies(bindingCookie);

        assertEquals(validOriginReq, repository.removeAuthorizationRequest(callbackReq, new MockHttpServletResponse()));
        assertEquals(
                "http://127.0.0.1:5173",
                callbackReq.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_FRONTEND_ORIGIN)
        );

        // Untrusted external origin must be ignored
        OAuth2AuthorizationRequest evilOriginReq = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("client-id")
                .redirectUri("http://localhost:8080/login/oauth2/code/google")
                .state("origin-state-2")
                .build();

        MockHttpServletRequest evilStart = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        evilStart.setParameter(ResilientOAuth2AuthorizationRequestRepository.FRONTEND_ORIGIN_PARAM, "https://evil.example.com");
        MockHttpServletResponse evilStartResp = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(evilOriginReq, evilStart, evilStartResp);

        // Tampered/stale cookie must be cleared when rejected
        MockHttpServletRequest staleCookieCallback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        staleCookieCallback.setParameter("state", "origin-state-2");
        staleCookieCallback.setCookies(new Cookie(
                ResilientOAuth2AuthorizationRequestRepository.BINDING_COOKIE_NAME,
                "stale.invalid"
        ));
        MockHttpServletResponse staleCookieResp = new MockHttpServletResponse();
        assertNull(repository.removeAuthorizationRequest(staleCookieCallback, staleCookieResp));
        String clearedHeader = staleCookieResp.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(clearedHeader);
        assertTrue(clearedHeader.contains("Max-Age=0"));

        // Valid callback for origin-state-2 must have null ATTR_FRONTEND_ORIGIN since evil origin was dropped
        MockHttpServletRequest cleanCallback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        cleanCallback.setParameter("state", "origin-state-2");
        cleanCallback.setCookies(parseCookie(evilStartResp.getHeader(HttpHeaders.SET_COOKIE)));
        assertEquals(evilOriginReq, repository.removeAuthorizationRequest(cleanCallback, new MockHttpServletResponse()));
        assertNull(cleanCallback.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_FRONTEND_ORIGIN));
    }

    private Cookie parseCookie(String setCookieHeader) {
        assertNotNull(setCookieHeader, "Set-Cookie header should be present");
        List<HttpCookie> parsed = HttpCookie.parse(setCookieHeader);
        HttpCookie first = parsed.stream()
                .filter(c -> ResilientOAuth2AuthorizationRequestRepository.BINDING_COOKIE_NAME.equals(c.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing binding cookie in Set-Cookie: " + setCookieHeader));
        return new Cookie(first.getName(), first.getValue());
    }
}
