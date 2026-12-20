package com.rajnishsystems.in.chatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajnishsystems.in.chatbot.config.JwtUtils;
import com.rajnishsystems.in.chatbot.config.OAuth2LoginSuccessHandler;
import com.rajnishsystems.in.chatbot.config.ResilientOAuth2AuthorizationRequestRepository;
import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.ChatMessageRepository;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.OAuth2HandoffService;
import com.rajnishsystems.in.chatbot.service.OtpService;
import com.rajnishsystems.in.chatbot.service.UsernameAvailabilityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class OAuth2HandoffFlowTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private AuthenticationManager authenticationManager;
    @Mock
    private UserRepository userRepository;
    @Mock
    private ChatSessionRepository sessionRepository;
    @Mock
    private ChatMessageRepository messageRepository;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private OtpService otpService;
    @Mock
    private UsernameAvailabilityService usernameAvailabilityService;

    private JwtUtils jwtUtils;
    private OAuth2HandoffService handoffService;
    private OAuth2LoginSuccessHandler successHandler;

    @BeforeEach
    void setUp() {
        jwtUtils = new JwtUtils("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", 86400000L);
        handoffService = new OAuth2HandoffService((StringRedisTemplate) null);
        successHandler = new OAuth2LoginSuccessHandler(jwtUtils, userRepository, usernameAvailabilityService, handoffService);

        AuthController controller = new AuthController(
                authenticationManager,
                userRepository,
                sessionRepository,
                messageRepository,
                passwordEncoder,
                jwtUtils,
                otpService,
                usernameAvailabilityService,
                handoffService
        );
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("Success handler issues one-time oauth_handoff instead of JWT when binding cookie was absent")
    void testCookieLessCallbackIssuesHandoffAndExchangesForJwt() throws Exception {
        User user = new User();
        user.setUsername("rajnish_oauth");
        user.setEmail("rc303604@gmail.com");
        user.setPassword("hashed");
        user.setPasswordSet(false);
        user.setGuest(false);

        when(userRepository.findByEmail("rc303604@gmail.com")).thenReturn(Optional.of(user));
        when(userRepository.findByUsername("rajnish_oauth")).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        String clientNonce = "browser-origin-nonce-987654321";
        String challenge = OAuth2HandoffService.sha256Base64Url(clientNonce);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setServerName("localhost");
        request.setAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED, Boolean.FALSE);
        request.setAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_CLIENT_CHALLENGE, challenge);
        MockHttpServletResponse response = new MockHttpServletResponse();

        OAuth2User principal = new DefaultOAuth2User(
                List.of(),
                Map.of("email", "rc303604@gmail.com", "picture", "https://example.com/pic.jpg"),
                "email"
        );
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(principal);

        successHandler.onAuthenticationSuccess(request, response, auth);

        String redirected = response.getRedirectedUrl();
        assertNotNull(redirected);
        assertTrue(redirected.startsWith("http://localhost:5173/?oauth_handoff="));
        assertFalse(redirected.contains("token="), "Cookie-less flow must never leak JWT in redirect URL");

        String handoffId = URI.create(redirected).getQuery().replace("oauth_handoff=", "");

        mockMvc.perform(post("/api/auth/oauth2/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "handoffId", handoffId,
                                "clientNonce", clientNonce
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AUTHENTICATED"))
                .andExpect(jsonPath("$.username").value("rajnish_oauth"))
                .andExpect(jsonPath("$.newOAuth").value(true))
                .andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    @DisplayName("Success handler still redirects directly with JWT when binding cookie verified")
    void testCookieVerifiedCallbackIssuesJwtDirectly() throws Exception {
        User user = new User();
        user.setUsername("rajnish_cookie");
        user.setEmail("cookie@gmail.com");
        user.setPassword("hashed");
        user.setPasswordSet(true);

        when(userRepository.findByEmail("cookie@gmail.com")).thenReturn(Optional.of(user));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setServerName("localhost");
        request.setAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED, Boolean.TRUE);
        MockHttpServletResponse response = new MockHttpServletResponse();

        OAuth2User principal = new DefaultOAuth2User(
                List.of(),
                Map.of("email", "cookie@gmail.com"),
                "email"
        );
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(principal);

        successHandler.onAuthenticationSuccess(request, response, auth);

        String redirected = response.getRedirectedUrl();
        assertNotNull(redirected);
        assertTrue(redirected.startsWith("http://localhost:5173/?token="));
        assertTrue(redirected.contains("username=rajnish_cookie"));
    }

    @Test
    @DisplayName("Cross-context handoff returns CONFIRMATION_REQUIRED then issues JWT after /oauth2/confirm")
    void testCrossContextConfirmationEndpoint() throws Exception {
        User user = new User();
        user.setUsername("cross_user");
        user.setEmail("cross@gmail.com");
        user.setPassword("hashed");
        user.setPasswordSet(true);

        when(userRepository.findByUsername("cross_user")).thenReturn(Optional.of(user));
        String handoffId = handoffService.createHandoff(user, null);

        String exchangeResponse = mockMvc.perform(post("/api/auth/oauth2/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "handoffId", handoffId,
                                "clientNonce", ""
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMATION_REQUIRED"))
                .andExpect(jsonPath("$.email").value("cross@gmail.com"))
                .andExpect(jsonPath("$.username").value("cross_user"))
                .andExpect(jsonPath("$.confirmToken").isNotEmpty())
                .andReturn()
                .getResponse()
                .getContentAsString();

        String confirmToken = objectMapper.readTree(exchangeResponse).get("confirmToken").asText();

        mockMvc.perform(post("/api/auth/oauth2/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "handoffId", handoffId,
                                "confirmToken", confirmToken
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AUTHENTICATED"))
                .andExpect(jsonPath("$.username").value("cross_user"))
                .andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    @DisplayName("Success handler honors ATTR_FRONTEND_ORIGIN and avoids guest_ prefix for OAuth usernames")
    void testFrontendOriginAndGuestPrefixSanitization() throws Exception {
        when(passwordEncoder.encode(any())).thenReturn("$2a$10$encodedPlaceholder");
        OAuth2LoginSuccessHandler handlerWithEncoder = new OAuth2LoginSuccessHandler(
                jwtUtils, userRepository, usernameAvailabilityService, handoffService, passwordEncoder
        );

        when(userRepository.findByEmail("guest_alice@gmail.com")).thenReturn(Optional.empty());
        when(userRepository.existsByUsername(any())).thenReturn(false);
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setServerName("localhost");
        request.setAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED, Boolean.TRUE);
        request.setAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_FRONTEND_ORIGIN, "http://127.0.0.1:5173");
        MockHttpServletResponse response = new MockHttpServletResponse();

        OAuth2User principal = new DefaultOAuth2User(
                List.of(),
                Map.of("email", "guest_alice@gmail.com"),
                "email"
        );
        Authentication auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(principal);

        handlerWithEncoder.onAuthenticationSuccess(request, response, auth);

        String redirected = response.getRedirectedUrl();
        assertNotNull(redirected);
        assertTrue(redirected.startsWith("http://127.0.0.1:5173/?token="));
        assertTrue(redirected.contains("username=u_alice"));
        assertFalse(redirected.contains("username=guest_"));
    }

    @Test
    @DisplayName("resolveFrontendBaseUrl ignores spoofed X-Forwarded-Host lookalike domains")
    void testResolveFrontendBaseUrlRejectsSpoofedForwardedHost() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        request.setServerName("localhost.evil.com");
        request.addHeader("X-Forwarded-Host", "rajnishsystems.in.attacker.tld");

        String resolved = OAuth2LoginSuccessHandler.resolveFrontendBaseUrl(request, "https://chatbot.rajnishsystems.in");
        assertEquals("https://chatbot.rajnishsystems.in", resolved);
    }

    @Test
    @DisplayName("Prod HTTPS scheme filter forces https://api.rajnishsystems.in while preserving http://localhost:8080")
    void testProdHttpsSchemeFilterWorksForLocalAndProd() throws Exception {
        var filter = com.rajnishsystems.in.chatbot.config.SecurityConfig.createProdHttpsSchemeFilter();

        // 1. Production domain arriving over HTTP proxy (:80 -> :8080) must normalize to https://api.rajnishsystems.in
        MockHttpServletRequest prodReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        prodReq.setScheme("http");
        prodReq.setServerName("api.rajnishsystems.in");
        prodReq.setServerPort(80);

        jakarta.servlet.http.HttpServletRequest[] captured = new jakarta.servlet.http.HttpServletRequest[1];
        filter.doFilter(prodReq, new MockHttpServletResponse(), (req, res) ->
                captured[0] = (jakarta.servlet.http.HttpServletRequest) req);

        assertNotNull(captured[0]);
        assertEquals("https", captured[0].getScheme());
        assertTrue(captured[0].isSecure());
        assertEquals(443, captured[0].getServerPort());
        assertEquals("https://api.rajnishsystems.in/oauth2/authorization/google", captured[0].getRequestURL().toString());

        // 2. Local development must keep http://localhost:8080 untouched
        MockHttpServletRequest localReq = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        localReq.setScheme("http");
        localReq.setServerName("localhost");
        localReq.setServerPort(8080);

        filter.doFilter(localReq, new MockHttpServletResponse(), (req, res) ->
                captured[0] = (jakarta.servlet.http.HttpServletRequest) req);

        assertEquals("http", captured[0].getScheme());
        assertFalse(captured[0].isSecure());
        assertEquals(8080, captured[0].getServerPort());
    }
}
