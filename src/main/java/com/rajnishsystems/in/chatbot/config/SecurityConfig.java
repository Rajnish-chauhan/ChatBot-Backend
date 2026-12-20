package com.rajnishsystems.in.chatbot.config;

import com.rajnishsystems.in.chatbot.repository.UserRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenValidator;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;
    private final JwtAuthenticationEntryPoint authenticationEntryPoint;
    private final RateLimitFilter rateLimitFilter;

    @Value("${app.frontend.url:http://localhost:5173}")
    private String frontendBaseUrl;

    @Value("${app.cors.allowed-origins:http://localhost:5173,https://chatbot.rajnishsystems.in}")
    private String rawAllowedOrigins;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                          OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler,
                          JwtAuthenticationEntryPoint authenticationEntryPoint,
                          RateLimitFilter rateLimitFilter,
                          UserRepository userRepository) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.oAuth2LoginSuccessHandler = oAuth2LoginSuccessHandler;
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.rateLimitFilter = rateLimitFilter != null ? rateLimitFilter : new RateLimitFilter(userRepository);
    }

    @Bean
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            ResilientOAuth2AuthorizationRequestRepository oauth2AuthorizationRequestRepository) throws Exception {
        http
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(authenticationEntryPoint)
                )
                .headers(headers -> headers
                        .referrerPolicy(referrer -> referrer
                                .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)
                        )
                        .permissionsPolicyHeader(permissions -> permissions
                                .policy("camera=(), geolocation=(), microphone=(self)")
                        )
                )
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .csrf(AbstractHttpConfigurer::disable)
                .securityContext(sc -> sc.securityContextRepository(new NullSecurityContextRepository()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/api/auth/set-credentials").authenticated()
                        .requestMatchers(
                                "/api/auth/**",
                                "/oauth2/**",
                                "/login/**",
                                "/error",
                                "/privacy-policy"
                        ).permitAll()
                        .anyRequest().authenticated()
                )
                .oauth2Login(oauth2 -> oauth2
                        .authorizationEndpoint(authorization -> authorization
                                .authorizationRequestRepository(oauth2AuthorizationRequestRepository)
                        )
                        .authorizedClientRepository(statelessAuthorizedClientRepository())
                        .successHandler(oAuth2LoginSuccessHandler)
                        .failureHandler((request, response, exception) -> {
                            String friendlyMsg = resolveFriendlyOAuthError(exception);
                            log.error("Google OAuth2 login failed: {}", exception.getMessage(), exception);
                            String targetBase = OAuth2LoginSuccessHandler.resolveFrontendBaseUrl(request, frontendBaseUrl);
                            response.sendRedirect(targetBase + "/?error=" + URLEncoder.encode(friendlyMsg, StandardCharsets.UTF_8));
                        })
                );

        http.addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        http.addFilterAfter(rateLimitFilter, JwtAuthenticationFilter.class);

        return http.build();
    }

    private static String resolveFriendlyOAuthError(Throwable exception) {
        StringBuilder diagnostic = new StringBuilder();
        Throwable cursor = exception;
        int depth = 0;
        while (cursor != null && depth < 6) {
            if (cursor instanceof OAuth2AuthenticationException oauthEx) {
                OAuth2Error err = oauthEx.getError();
                if (err != null) {
                    if (err.getErrorCode() != null) {
                        diagnostic.append(' ').append(err.getErrorCode());
                    }
                    if (err.getDescription() != null) {
                        diagnostic.append(' ').append(err.getDescription());
                    }
                }
            }
            if (cursor.getMessage() != null) {
                diagnostic.append(' ').append(cursor.getMessage());
            }
            cursor = cursor.getCause();
            depth++;
        }

        String lower = diagnostic.toString().toLowerCase();
        if (lower.contains("authorization_request_not_found")) {
            return "Your Google sign-in session expired or cookies were blocked. Please try Continue with Google again.";
        }
        if (lower.contains("access_denied")) {
            return "Google sign-in was cancelled.";
        }
        if (lower.contains("invalid_token") || lower.contains("invalid_id_token")
                || lower.contains("jwt expired") || lower.contains("jwt used before")) {
            return "Google authentication could not be verified. Please try again.";
        }
        if (lower.contains("invalid_client") || lower.contains("unauthorized_client")) {
            return "Google OAuth2 client configuration error. Please check client credentials.";
        }
        if (lower.contains("redirect_uri_mismatch")) {
            return "Google OAuth2 redirect URI mismatch. Please verify authorized redirect URIs.";
        }
        if (lower.contains("invalid_grant")) {
            return "Google authorization expired before completion. Please try signing in again.";
        }
        if (lower.contains("timed out") || lower.contains("timeout")
                || lower.contains("unknownhost") || lower.contains("connection refused")
                || lower.contains("i/o error")) {
            return "Could not reach Google authentication servers. Please check your connection and try again.";
        }
        return "Google sign-in could not be completed. Please try again.";
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration authenticationConfiguration) throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    // Allow reasonable clock skew for Google OIDC ID token validation
    @Bean
    public JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory() {
        OidcIdTokenDecoderFactory factory = new OidcIdTokenDecoderFactory();
        factory.setJwtValidatorFactory(clientRegistration -> {
            OidcIdTokenValidator validator = new OidcIdTokenValidator(clientRegistration);
            validator.setClockSkew(Duration.ofSeconds(120));
            return validator;
        });
        return factory;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();

        // Restrict credentialed CORS origins to explicit domains and local dev hosts
        List<String> originPatterns = new ArrayList<>(List.of(
                "http://localhost:*",
                "http://127.0.0.1:*",
                "https://chatbot.rajnishsystems.in",
                "https://*.rajnishsystems.in",
                "https://rajnishsystems.in"
        ));

        if (rawAllowedOrigins != null && !rawAllowedOrigins.isBlank()) {
            originPatterns.addAll(Arrays.stream(rawAllowedOrigins.split(",")).map(String::trim).filter(s -> !s.isBlank()).toList());
        }

        config.setAllowedOriginPatterns(originPatterns);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "X-Device-Id", "X-Admin-Key", "Origin", "X-Requested-With"));
        config.setExposedHeaders(List.of("X-Rate-Limit-Remaining", "X-Rate-Limit-Retry-After-Seconds"));
        config.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    // Prevent Spring Boot from registering security filters twice outside the SecurityFilterChain
    private static OAuth2AuthorizedClientRepository statelessAuthorizedClientRepository() {
        return new OAuth2AuthorizedClientRepository() {
            @Override
            public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
                    String clientRegistrationId,
                    org.springframework.security.core.Authentication principal,
                    jakarta.servlet.http.HttpServletRequest request) {
                return null;
            }

            @Override
            public void saveAuthorizedClient(
                    OAuth2AuthorizedClient authorizedClient,
                    org.springframework.security.core.Authentication principal,
                    jakarta.servlet.http.HttpServletRequest request,
                    jakarta.servlet.http.HttpServletResponse response) {
                // Intentionally no-op: auth issues stateless JWT / one-time handoff without HTTP session state
            }

            @Override
            public void removeAuthorizedClient(
                    String clientRegistrationId,
                    org.springframework.security.core.Authentication principal,
                    jakarta.servlet.http.HttpServletRequest request,
                    jakarta.servlet.http.HttpServletResponse response) {
                // Intentionally no-op
            }
        };
    }

    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(JwtAuthenticationFilter filter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter filter) {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Ensures requests targeting production *.rajnishsystems.in hosts always expose scheme=https
     * (even when TLS terminates at Cloudflare/Nginx over HTTP :80), keeping OAuth2 redirect_uri
     * consistent across local HTTP (http://localhost:8080) and prod HTTPS (https://api.rajnishsystems.in).
     */
    @Bean
    public FilterRegistrationBean<org.springframework.web.filter.OncePerRequestFilter> prodHttpsSchemeFilterRegistration() {
        FilterRegistrationBean<org.springframework.web.filter.OncePerRequestFilter> registration =
                new FilterRegistrationBean<>(createProdHttpsSchemeFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }

    public static org.springframework.web.filter.OncePerRequestFilter createProdHttpsSchemeFilter() {
        return new org.springframework.web.filter.OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request,
                    HttpServletResponse response,
                    FilterChain filterChain) throws ServletException, IOException {
                String serverName = request.getServerName() != null
                        ? request.getServerName().trim().toLowerCase(Locale.ROOT)
                        : "";
                boolean isProdDomain = "rajnishsystems.in".equals(serverName)
                        || serverName.endsWith(".rajnishsystems.in");

                if (isProdDomain && (!"https".equalsIgnoreCase(request.getScheme()) || !request.isSecure())) {
                    HttpServletRequest wrapped = new HttpServletRequestWrapper(request) {
                        @Override
                        public String getScheme() {
                            return "https";
                        }

                        @Override
                        public boolean isSecure() {
                            return true;
                        }

                        @Override
                        public int getServerPort() {
                            int port = super.getServerPort();
                            return (port <= 0 || port == 80 || port == 8080) ? 443 : port;
                        }

                        @Override
                        public StringBuffer getRequestURL() {
                            int port = getServerPort();
                            StringBuffer url = new StringBuffer("https://").append(getServerName());
                            if (port != 443) {
                                url.append(':').append(port);
                            }
                            url.append(getRequestURI());
                            return url;
                        }
                    };
                    filterChain.doFilter(wrapped, response);
                    return;
                }

                filterChain.doFilter(request, response);
            }
        };
    }
}