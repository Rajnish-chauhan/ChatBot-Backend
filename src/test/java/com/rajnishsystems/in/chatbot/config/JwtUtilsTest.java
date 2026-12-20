package com.rajnishsystems.in.chatbot.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JwtUtilsTest {

    private JwtUtils jwtUtils;
    private UserDetails userDetails;

    @BeforeEach
    void setUp() {
        jwtUtils = new JwtUtils();
        userDetails = new User("rajnish", "password123", new ArrayList<>());
    }

    @Test
    @DisplayName("Should successfully generate a valid JWT token")
    void testGenerateToken() {
        String token = jwtUtils.generateToken(userDetails);

        assertNotNull(token);
        assertFalse(token.isBlank());
        assertTrue(jwtUtils.validateJwtToken(token));
    }

    @Test
    @DisplayName("Should extract correct username from JWT token")
    void testGetUserNameFromJwtToken() {
        String token = jwtUtils.generateToken(userDetails);
        String extractedUsername = jwtUtils.getUserNameFromJwtToken(token);

        assertEquals("rajnish", extractedUsername);
    }

    @Test
    @DisplayName("Should return false for malformed or invalid token")
    void testValidateJwtTokenInvalid() {
        String invalidToken = "thisIsAnInvalidTokenString.12345.xyz";

        boolean isValid = jwtUtils.validateJwtToken(invalidToken);

        assertFalse(isValid);
    }

    @Test
    @DisplayName("Should validate tokens across instances with matching configured secret and reject mismatched secrets")
    void testConfiguredSecretVsEphemeralSecret() {
        String secret = "A_Very_Long_Configured_JWT_Secret_At_Least_32_Chars_Long";
        JwtUtils instanceA = new JwtUtils(secret, 86400000L);
        JwtUtils instanceB = new JwtUtils(secret, 86400000L);
        JwtUtils ephemeral = new JwtUtils();

        String tokenFromA = instanceA.generateToken(userDetails);
        assertTrue(instanceB.validateJwtToken(tokenFromA));
        assertFalse(ephemeral.validateJwtToken(tokenFromA));
    }

    @Test
    @DisplayName("JwtAuthenticationFilter rejects revoked tokenVersion, mismatched uid, and versionless legacy tokens")
    void testJwtFilterEnforcesTokenVersionAndUserId() throws Exception {
        SecurityContextHolder.clearContext();
        try {
            com.rajnishsystems.in.chatbot.model.User dbUser = new com.rajnishsystems.in.chatbot.model.User();
            dbUser.setId(42L);
            dbUser.setUsername("rajnish");
            dbUser.setPassword("hashed");
            dbUser.setTokenVersion(1L);

            AuthenticatedUserDetails initialPrincipal = new AuthenticatedUserDetails(
                    42L, "rajnish", "hashed", 1L, new ArrayList<>()
            );
            String validToken = jwtUtils.generateToken(initialPrincipal);

            // Legacy token minted without tv/uid claims
            String legacyToken = jwtUtils.generateToken(userDetails);

            // Token minted for a deleted previous account (uid=7) sharing the same username
            AuthenticatedUserDetails oldDeletedPrincipal = new AuthenticatedUserDetails(
                    7L, "rajnish", "old", 1L, new ArrayList<>()
            );
            String oldAccountToken = jwtUtils.generateToken(oldDeletedPrincipal);

            UserDetailsService userDetailsService = mock(UserDetailsService.class);
            when(userDetailsService.loadUserByUsername("rajnish"))
                    .thenReturn(new AuthenticatedUserDetails(dbUser))
                    .thenReturn(new AuthenticatedUserDetails(dbUser))
                    .thenReturn(new AuthenticatedUserDetails(42L, "rajnish", "hashed", 2L, new ArrayList<>()))
                    .thenReturn(new AuthenticatedUserDetails(dbUser));

            JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtUtils, userDetailsService);
            FilterChain chain = mock(FilterChain.class);

            // 1. Valid uid + tv succeeds
            MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/api/users/me");
            okReq.addHeader("Authorization", "Bearer " + validToken);
            filter.doFilter(okReq, new MockHttpServletResponse(), chain);
            assertNotNull(SecurityContextHolder.getContext().getAuthentication());
            SecurityContextHolder.clearContext();

            // 2. Old account uid mismatch fails
            MockHttpServletRequest mismatchedUidReq = new MockHttpServletRequest("GET", "/api/users/me");
            mismatchedUidReq.addHeader("Authorization", "Bearer " + oldAccountToken);
            filter.doFilter(mismatchedUidReq, new MockHttpServletResponse(), chain);
            assertNull(SecurityContextHolder.getContext().getAuthentication());

            // 3. After password reset/change (tv bumped to 2), tv=1 token fails
            MockHttpServletRequest staleTvReq = new MockHttpServletRequest("GET", "/api/users/me");
            staleTvReq.addHeader("Authorization", "Bearer " + validToken);
            filter.doFilter(staleTvReq, new MockHttpServletResponse(), chain);
            assertNull(SecurityContextHolder.getContext().getAuthentication());

            // 4. Legacy token without tv fails
            MockHttpServletRequest legacyReq = new MockHttpServletRequest("GET", "/api/users/me");
            legacyReq.addHeader("Authorization", "Bearer " + legacyToken);
            filter.doFilter(legacyReq, new MockHttpServletResponse(), chain);
            assertNull(SecurityContextHolder.getContext().getAuthentication());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}