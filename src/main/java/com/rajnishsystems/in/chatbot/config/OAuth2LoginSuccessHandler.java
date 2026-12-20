package com.rajnishsystems.in.chatbot.config;

import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.OAuth2HandoffService;
import com.rajnishsystems.in.chatbot.service.UsernameAvailabilityService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;

@Component
public class OAuth2LoginSuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(OAuth2LoginSuccessHandler.class);

    private final JwtUtils jwtUtils;
    private final UserRepository userRepository;
    private final UsernameAvailabilityService usernameAvailabilityService;
    private final OAuth2HandoffService oAuth2HandoffService;
    private final ObjectProvider<PasswordEncoder> passwordEncoderProvider;
    private final PasswordEncoder directPasswordEncoder;

    @Value("${app.frontend.url:http://localhost:5173}")
    private String configuredFrontendUrl;

    public OAuth2LoginSuccessHandler(JwtUtils jwtUtils, UserRepository userRepository) {
        this(jwtUtils, userRepository, new UsernameAvailabilityService(userRepository, (StringRedisTemplate) null), null, (PasswordEncoder) null);
    }

    public OAuth2LoginSuccessHandler(JwtUtils jwtUtils, UserRepository userRepository, UsernameAvailabilityService usernameAvailabilityService) {
        this(jwtUtils, userRepository, usernameAvailabilityService, null, (PasswordEncoder) null);
    }

    public OAuth2LoginSuccessHandler(
            JwtUtils jwtUtils,
            UserRepository userRepository,
            UsernameAvailabilityService usernameAvailabilityService,
            OAuth2HandoffService oAuth2HandoffService) {
        this(jwtUtils, userRepository, usernameAvailabilityService, oAuth2HandoffService, (PasswordEncoder) null);
    }

    @Autowired
    public OAuth2LoginSuccessHandler(
            JwtUtils jwtUtils,
            UserRepository userRepository,
            UsernameAvailabilityService usernameAvailabilityService,
            OAuth2HandoffService oAuth2HandoffService,
            ObjectProvider<PasswordEncoder> passwordEncoderProvider) {
        this.jwtUtils = jwtUtils;
        this.userRepository = userRepository;
        this.usernameAvailabilityService = usernameAvailabilityService;
        this.oAuth2HandoffService = oAuth2HandoffService;
        this.passwordEncoderProvider = passwordEncoderProvider;
        this.directPasswordEncoder = null;
    }

    public OAuth2LoginSuccessHandler(
            JwtUtils jwtUtils,
            UserRepository userRepository,
            UsernameAvailabilityService usernameAvailabilityService,
            OAuth2HandoffService oAuth2HandoffService,
            PasswordEncoder passwordEncoder) {
        this.jwtUtils = jwtUtils;
        this.userRepository = userRepository;
        this.usernameAvailabilityService = usernameAvailabilityService;
        this.oAuth2HandoffService = oAuth2HandoffService;
        this.passwordEncoderProvider = null;
        this.directPasswordEncoder = passwordEncoder;
    }

    // Resolve validated originating frontend URL first, falling back to host/configured frontend URL
    public static String resolveFrontendBaseUrl(HttpServletRequest request, String configuredFrontendUrl) {
        Object attrOrigin = request.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_FRONTEND_ORIGIN);
        if (attrOrigin instanceof String origin && !origin.isBlank()
                && (origin.startsWith("http://") || origin.startsWith("https://"))) {
            return origin.replaceAll("/+$", "");
        }

        String rawHost = request.getServerName() != null ? request.getServerName().trim().toLowerCase() : "";
        int colonIdx = rawHost.indexOf(':');
        String host = colonIdx >= 0 ? rawHost.substring(0, colonIdx) : rawHost;

        if ("127.0.0.1".equals(host)) {
            return "http://127.0.0.1:5173";
        }
        if ("localhost".equals(host)) {
            return "http://localhost:5173";
        }
        if ("rajnishsystems.in".equals(host) || host.endsWith(".rajnishsystems.in")) {
            return "https://chatbot.rajnishsystems.in";
        }
        String cleaned = (configuredFrontendUrl != null && !configuredFrontendUrl.isBlank())
                ? configuredFrontendUrl.replaceAll("/+$", "")
                : "https://chatbot.rajnishsystems.in";
        return cleaned;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response, Authentication authentication) throws IOException, ServletException {
        String targetBaseUrl = resolveFrontendBaseUrl(request, configuredFrontendUrl);

        try {
            OAuth2User oAuth2User = (OAuth2User) authentication.getPrincipal();

            String email = oAuth2User.getAttribute("email");
            if (email == null || email.isBlank()) {
                String login = oAuth2User.getAttribute("login");
                email = (login != null ? login : "user_" + UUID.randomUUID().toString().substring(0, 6)) + "@google.com";
            }
            final String cleanEmail = email.trim().toLowerCase();
            String googlePicture = oAuth2User.getAttribute("picture");

            User user = userRepository.findByEmail(cleanEmail).orElseGet(() -> {
                User newUser = new User();
                newUser.setEmail(cleanEmail);

                String baseUsername = sanitizeOAuthUsername(cleanEmail);
                String candidateUsername = baseUsername;
                while (userRepository.existsByUsername(candidateUsername)) {
                    candidateUsername = baseUsername + "_" + UUID.randomUUID().toString().substring(0, 4);
                }

                String rawPlaceholder = UUID.randomUUID().toString();
                PasswordEncoder resolvedEncoder = directPasswordEncoder != null
                        ? directPasswordEncoder
                        : (passwordEncoderProvider != null ? passwordEncoderProvider.getIfAvailable() : null);
                newUser.setUsername(candidateUsername);
                newUser.setPassword(resolvedEncoder != null ? resolvedEncoder.encode(rawPlaceholder) : rawPlaceholder);
                newUser.setPasswordSet(false);
                newUser.setGuest(false);
                if (googlePicture != null && !googlePicture.isBlank()) {
                    newUser.setProfilePic(googlePicture);
                }
                User saved = userRepository.save(newUser);
                usernameAvailabilityService.markUsernameTaken(saved.getUsername());
                return saved;
            });

            // Sync Google avatar if missing and ensure OAuth accounts are never marked as guest
            boolean needsSave = false;
            if (user.isGuest()) {
                user.setGuest(false);
                needsSave = true;
            }
            if ((user.getProfilePic() == null || user.getProfilePic().isBlank()) && googlePicture != null && !googlePicture.isBlank()) {
                user.setProfilePic(googlePicture);
                needsSave = true;
            }
            if (needsSave) {
                user = userRepository.save(user);
            }

            boolean cookieVerified = Boolean.TRUE.equals(
                    request.getAttribute(ResilientOAuth2AuthorizationRequestRepository.ATTR_COOKIE_VERIFIED)
            );
            if (cookieVerified || oAuth2HandoffService == null) {
                org.springframework.security.core.userdetails.User userDetails =
                        new AuthenticatedUserDetails(user);

                String token = jwtUtils.generateToken(userDetails);

                String frontendUrl = String.format("%s/?token=%s&username=%s%s",
                        targetBaseUrl,
                        token,
                        URLEncoder.encode(user.getUsername(), StandardCharsets.UTF_8),
                        (!user.isPasswordSet() ? "&new_oauth=true" : ""));

                log.info("OAuth2 login succeeded for user: {}. Redirecting to {}", user.getUsername(), targetBaseUrl);
                getRedirectStrategy().sendRedirect(request, response, frontendUrl);
                return;
            }

            String expectedChallenge = (String) request.getAttribute(
                    ResilientOAuth2AuthorizationRequestRepository.ATTR_CLIENT_CHALLENGE
            );
            String handoffId = oAuth2HandoffService.createHandoff(user, expectedChallenge);
            String handoffUrl = String.format("%s/?oauth_handoff=%s",
                    targetBaseUrl,
                    URLEncoder.encode(handoffId, StandardCharsets.UTF_8));

            log.info("OAuth2 login completed via one-time handoff for user: {}. Redirecting to {}", user.getUsername(), targetBaseUrl);
            getRedirectStrategy().sendRedirect(request, response, handoffUrl);

        } catch (Exception ex) {
            log.error("OAuth2 authentication error: ", ex);
            String friendlyError = "Google sign-in could not be completed. Please try again.";
            getRedirectStrategy().sendRedirect(
                    request,
                    response,
                    targetBaseUrl + "/?error=" + URLEncoder.encode(friendlyError, StandardCharsets.UTF_8)
            );
        }
    }

    private static String sanitizeOAuthUsername(String cleanEmail) {
        String localPart = cleanEmail.contains("@") ? cleanEmail.substring(0, cleanEmail.indexOf('@')) : cleanEmail;
        String baseUsername = localPart.replaceAll("[^a-zA-Z0-9_]", "_").replaceAll("^_+|_+$", "");
        if (baseUsername.isBlank()) {
            baseUsername = "user";
        }
        if (baseUsername.toLowerCase().startsWith("guest_")) {
            baseUsername = "u_" + baseUsername.substring(6);
        }
        if (baseUsername.length() < 2) {
            baseUsername = baseUsername + "_user";
        }
        if (baseUsername.length() > 30) {
            baseUsername = baseUsername.substring(0, 30);
        }
        return baseUsername;
    }
}