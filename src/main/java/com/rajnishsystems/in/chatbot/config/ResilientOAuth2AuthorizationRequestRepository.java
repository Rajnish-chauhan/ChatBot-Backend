package com.rajnishsystems.in.chatbot.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Persists OAuth2 authorization requests in Redis (with bounded in-memory fallback) keyed by
 * the OAuth2 {@code state} parameter, and binds each flow to an HMAC-signed HttpOnly cookie.
 * Unlike Tomcat's in-memory {@code HttpSession}, this survives DevTools/server restarts and
 * supports concurrent OAuth2 tabs while preserving Login CSRF and single-use replay protection.
 */
@Component
public class ResilientOAuth2AuthorizationRequestRepository
        implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    private static final Logger log = LoggerFactory.getLogger(ResilientOAuth2AuthorizationRequestRepository.class);

    static final String BINDING_COOKIE_NAME = "OAUTH2_AUTH_BINDING";
    public static final String CLIENT_CHALLENGE_PARAM = "cb";
    public static final String FRONTEND_ORIGIN_PARAM = "fe";
    public static final String ATTR_COOKIE_VERIFIED =
            ResilientOAuth2AuthorizationRequestRepository.class.getName() + ".COOKIE_VERIFIED";
    public static final String ATTR_CLIENT_CHALLENGE =
            ResilientOAuth2AuthorizationRequestRepository.class.getName() + ".CLIENT_CHALLENGE";
    public static final String ATTR_FRONTEND_ORIGIN =
            ResilientOAuth2AuthorizationRequestRepository.class.getName() + ".FRONTEND_ORIGIN";

    private static final String REDIS_KEY_PREFIX = "oauth2:auth_request:";
    private static final Duration REQUEST_TTL = Duration.ofMinutes(10);
    private static final int MAX_FALLBACK_ENTRIES = 2048;
    private static final int MAX_STATE_LENGTH = 512;
    private static final Pattern CHALLENGE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{32,128}$");
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final byte[] hmacSecretKey;
    private final Set<String> allowedFrontendOrigins;
    private final ConcurrentHashMap<String, StoredAuthRequest> fallbackStore = new ConcurrentHashMap<>();

    @Autowired
    public ResilientOAuth2AuthorizationRequestRepository(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            @Value("${app.jwt.secret:}") String configuredSecret,
            @Value("${app.frontend.url:http://localhost:5173}") String configuredFrontendUrl,
            @Value("${app.cors.allowed-origins:}") String rawAllowedOrigins) {
        this(
                redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                configuredSecret,
                configuredFrontendUrl,
                rawAllowedOrigins
        );
    }

    public ResilientOAuth2AuthorizationRequestRepository(
            StringRedisTemplate redisTemplate,
            String configuredSecret) {
        this(redisTemplate, configuredSecret, "http://localhost:5173", "");
    }

    public ResilientOAuth2AuthorizationRequestRepository(
            StringRedisTemplate redisTemplate,
            String configuredSecret,
            String configuredFrontendUrl,
            String rawAllowedOrigins) {
        this.redisTemplate = redisTemplate;
        this.hmacSecretKey = deriveSigningKey(configuredSecret);
        this.allowedFrontendOrigins = buildAllowedOrigins(configuredFrontendUrl, rawAllowedOrigins);
    }

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        Assert.notNull(request, "request cannot be null");

        String state = getStateParameter(request);
        if (state == null) {
            return null;
        }

        String rawCookie = findRawCookieValue(request, BINDING_COOKIE_NAME);
        StoredAuthRequest stored = peekStoredRequest(state);
        if (stored == null || isExpired(stored)) {
            return null;
        }
        if (rawCookie != null) {
            String cookieBindingId = verifySignedBinding(rawCookie);
            if (cookieBindingId == null || !constantTimeEquals(stored.bindingId(), cookieBindingId)) {
                return null;
            }
        }

        return toOAuth2AuthorizationRequest(stored);
    }

    @Override
    public void saveAuthorizationRequest(
            OAuth2AuthorizationRequest authorizationRequest,
            HttpServletRequest request,
            HttpServletResponse response) {
        Assert.notNull(request, "request cannot be null");
        Assert.notNull(response, "response cannot be null");

        if (authorizationRequest == null) {
            removeAuthorizationRequest(request, response);
            return;
        }

        String state = authorizationRequest.getState();
        Assert.hasText(state, "authorizationRequest.state cannot be empty");

        // Reuse existing verified browser binding so concurrent OAuth tabs don't clobber each other
        String bindingId = extractVerifiedBindingId(request);
        if (bindingId == null) {
            bindingId = generateBindingId();
        }
        String clientChallenge = sanitizeChallenge(request.getParameter(CLIENT_CHALLENGE_PARAM));
        String frontendOrigin = resolveValidatedFrontendOrigin(request);

        long expiresAtEpochMs = System.currentTimeMillis() + REQUEST_TTL.toMillis();
        StoredAuthRequest record = new StoredAuthRequest(
                bindingId,
                clientChallenge,
                frontendOrigin,
                authorizationRequest.getAuthorizationUri(),
                authorizationRequest.getClientId(),
                authorizationRequest.getRedirectUri(),
                authorizationRequest.getScopes() != null
                        ? new LinkedHashSet<>(authorizationRequest.getScopes())
                        : Set.of(),
                state,
                authorizationRequest.getAdditionalParameters() != null
                        ? new LinkedHashMap<>(authorizationRequest.getAdditionalParameters())
                        : Map.of(),
                authorizationRequest.getAttributes() != null
                        ? new LinkedHashMap<>(authorizationRequest.getAttributes())
                        : Map.of(),
                authorizationRequest.getAuthorizationRequestUri(),
                expiresAtEpochMs
        );

        saveStoredRequest(state, record);
        writeBindingCookie(request, response, bindingId, REQUEST_TTL);
        log.info("OAuth2 authorization saved (host={}, secure={}, hasClientChallenge={}, frontendOrigin={})",
                request.getServerName(), isSecureRequest(request), clientChallenge != null, frontendOrigin);
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(
            HttpServletRequest request,
            HttpServletResponse response) {
        Assert.notNull(request, "request cannot be null");
        Assert.notNull(response, "response cannot be null");

        String state = getStateParameter(request);
        if (state == null) {
            return null;
        }

        String rawCookie = findRawCookieValue(request, BINDING_COOKIE_NAME);
        if (rawCookie != null) {
            String cookieBindingId = verifySignedBinding(rawCookie);
            if (cookieBindingId == null) {
                log.warn("Rejected OAuth2 callback due to invalid or stale {} cookie (host={}).",
                        BINDING_COOKIE_NAME, request.getServerName());
                clearBindingCookie(request, response);
                return null;
            }

            // Verify ownership before deleting so a mismatched browser cannot burn victim state
            StoredAuthRequest preview = peekStoredRequest(state);
            if (preview != null && preview.frontendOrigin() != null && !preview.frontendOrigin().isBlank()) {
                request.setAttribute(ATTR_FRONTEND_ORIGIN, preview.frontendOrigin());
            }
            if (preview == null || isExpired(preview) || !constantTimeEquals(preview.bindingId(), cookieBindingId)) {
                if (preview != null && isExpired(preview)) {
                    consumeStoredRequest(state);
                }
                clearBindingCookie(request, response);
                return null;
            }

            StoredAuthRequest consumed = consumeStoredRequest(state);
            clearBindingCookie(request, response);
            if (consumed == null || isExpired(consumed) || !constantTimeEquals(consumed.bindingId(), cookieBindingId)) {
                return null;
            }

            request.setAttribute(ATTR_COOKIE_VERIFIED, Boolean.TRUE);
            if (consumed.frontendOrigin() != null && !consumed.frontendOrigin().isBlank()) {
                request.setAttribute(ATTR_FRONTEND_ORIGIN, consumed.frontendOrigin());
            }
            return toOAuth2AuthorizationRequest(consumed);
        }

        StoredAuthRequest preview = peekStoredRequest(state);
        if (preview != null && preview.frontendOrigin() != null && !preview.frontendOrigin().isBlank()) {
            request.setAttribute(ATTR_FRONTEND_ORIGIN, preview.frontendOrigin());
        }
        if (preview == null || isExpired(preview)) {
            if (preview != null) {
                consumeStoredRequest(state);
            }
            log.warn("OAuth2 callback arrived without {} cookie and no valid saved state (host={}, receivedCookies={}).",
                    BINDING_COOKIE_NAME, request.getServerName(), summarizeCookieNames(request));
            return null;
        }

        StoredAuthRequest consumed = consumeStoredRequest(state);
        if (consumed == null || isExpired(consumed)) {
            return null;
        }

        request.setAttribute(ATTR_COOKIE_VERIFIED, Boolean.FALSE);
        if (consumed.clientChallenge() != null && !consumed.clientChallenge().isBlank()) {
            request.setAttribute(ATTR_CLIENT_CHALLENGE, consumed.clientChallenge());
        }
        if (consumed.frontendOrigin() != null && !consumed.frontendOrigin().isBlank()) {
            request.setAttribute(ATTR_FRONTEND_ORIGIN, consumed.frontendOrigin());
        }
        log.info("OAuth2 callback arrived without {} cookie (host={}, receivedCookies={}); deferring auth to one-time handoff.",
                BINDING_COOKIE_NAME, request.getServerName(), summarizeCookieNames(request));
        return toOAuth2AuthorizationRequest(consumed);
    }

    private byte[] deriveSigningKey(String configuredSecret) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            if (configuredSecret != null && configuredSecret.trim().length() >= 32) {
                byte[] material = ("oauth2-state-binding:" + configuredSecret.trim())
                        .getBytes(StandardCharsets.UTF_8);
                return sha256.digest(material);
            }
            log.warn("app.jwt.secret is missing or shorter than 32 chars; OAuth2 binding cookie uses an ephemeral key.");
            byte[] randomBytes = new byte[32];
            SECURE_RANDOM.nextBytes(randomBytes);
            return randomBytes;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to initialize OAuth2 binding HMAC key", ex);
        }
    }

    private String generateBindingId() {
        byte[] randomBytes = new byte[24];
        SECURE_RANDOM.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private String findRawCookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private String summarizeCookieNames(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookies.length == 0) {
            return "none";
        }
        StringJoiner joiner = new StringJoiner(",");
        for (Cookie cookie : cookies) {
            joiner.add(cookie.getName());
        }
        return joiner.toString();
    }

    private String sanitizeChallenge(String rawChallenge) {
        if (rawChallenge == null) {
            return null;
        }
        String trimmed = rawChallenge.trim();
        return CHALLENGE_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    private String resolveValidatedFrontendOrigin(HttpServletRequest request) {
        String paramOrigin = sanitizeAllowedOrigin(request.getParameter(FRONTEND_ORIGIN_PARAM));
        if (paramOrigin != null) {
            return paramOrigin;
        }
        String originHeader = sanitizeAllowedOrigin(request.getHeader("Origin"));
        if (originHeader != null) {
            return originHeader;
        }
        return sanitizeAllowedOrigin(request.getHeader("Referer"));
    }

    String sanitizeAllowedOrigin(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(candidate.trim());
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (host.isBlank() || uri.getUserInfo() != null) {
                return null;
            }
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            int port = uri.getPort();
            String normalizedOrigin = scheme + "://" + host + (port > 0 ? ":" + port : "");

            boolean isLocalLoopback = "http".equals(scheme) && ("localhost".equals(host) || "127.0.0.1".equals(host));
            boolean isTrustedDomain = "https".equals(scheme)
                    && ("rajnishsystems.in".equals(host) || host.endsWith(".rajnishsystems.in"));
            if (isLocalLoopback || isTrustedDomain || allowedFrontendOrigins.contains(normalizedOrigin)) {
                return normalizedOrigin;
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        return null;
    }

    private static Set<String> buildAllowedOrigins(String configuredFrontendUrl, String rawAllowedOrigins) {
        Set<String> origins = new HashSet<>();
        addNormalizedOrigin(origins, configuredFrontendUrl);
        if (rawAllowedOrigins != null && !rawAllowedOrigins.isBlank()) {
            Arrays.stream(rawAllowedOrigins.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isBlank())
                    .forEach(s -> addNormalizedOrigin(origins, s));
        }
        return Set.copyOf(origins);
    }

    private static void addNormalizedOrigin(Set<String> target, String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return;
            }
            String normalized = uri.getScheme().toLowerCase(Locale.ROOT)
                    + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                    + (uri.getPort() > 0 ? ":" + uri.getPort() : "");
            target.add(normalized);
        } catch (IllegalArgumentException ignored) {
            // Ignore malformed configured origin entries
        }
    }

    private String extractVerifiedBindingId(HttpServletRequest request) {
        String raw = findRawCookieValue(request, BINDING_COOKIE_NAME);
        return raw != null ? verifySignedBinding(raw) : null;
    }

    private String signBinding(String bindingId) {
        String sig = computeHmacBase64Url(bindingId);
        return bindingId + "." + sig;
    }

    private String verifySignedBinding(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return null;
        }
        int dotIdx = rawValue.indexOf('.');
        if (dotIdx <= 0 || dotIdx == rawValue.length() - 1 || rawValue.indexOf('.', dotIdx + 1) != -1) {
            return null;
        }
        String bindingId = rawValue.substring(0, dotIdx);
        String providedSig = rawValue.substring(dotIdx + 1);
        String expectedSig = computeHmacBase64Url(bindingId);
        return constantTimeEquals(expectedSig, providedSig) ? bindingId : null;
    }

    private String computeHmacBase64Url(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(hmacSecretKey, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC signature", ex);
        }
    }

    private void saveStoredRequest(String state, StoredAuthRequest record) {
        pruneExpiredFallback();
        if (fallbackStore.size() >= MAX_FALLBACK_ENTRIES) {
            Iterator<String> keys = fallbackStore.keySet().iterator();
            if (keys.hasNext()) {
                fallbackStore.remove(keys.next());
            }
        }
        fallbackStore.put(state, record);

        if (redisTemplate == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(record);
            redisTemplate.opsForValue().set(REDIS_KEY_PREFIX + state, json, REQUEST_TTL);
        } catch (Exception ex) {
            log.warn("Failed to persist OAuth2 authorization request in Redis (using in-memory fallback): {}",
                    ex.getMessage());
        }
    }

    private StoredAuthRequest peekStoredRequest(String state) {
        if (redisTemplate != null) {
            try {
                String json = redisTemplate.opsForValue().get(REDIS_KEY_PREFIX + state);
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, StoredAuthRequest.class);
                }
            } catch (Exception ex) {
                log.warn("Failed to read OAuth2 authorization request from Redis (checking fallback): {}",
                        ex.getMessage());
            }
        }
        return fallbackStore.get(state);
    }

    private StoredAuthRequest consumeStoredRequest(String state) {
        StoredAuthRequest fromFallback = fallbackStore.remove(state);
        if (redisTemplate == null) {
            return fromFallback;
        }
        try {
            String json = redisTemplate.opsForValue().getAndDelete(REDIS_KEY_PREFIX + state);
            if (json != null && !json.isBlank()) {
                return objectMapper.readValue(json, StoredAuthRequest.class);
            }
        } catch (Exception ex) {
            log.warn("Failed to consume OAuth2 authorization request from Redis (checking fallback): {}",
                    ex.getMessage());
        }
        return fromFallback;
    }

    private void pruneExpiredFallback() {
        long now = System.currentTimeMillis();
        fallbackStore.entrySet().removeIf(entry -> entry.getValue().expiresAtEpochMs() <= now);
    }

    private boolean isExpired(StoredAuthRequest record) {
        return record.expiresAtEpochMs() <= System.currentTimeMillis();
    }

    private void writeBindingCookie(
            HttpServletRequest request,
            HttpServletResponse response,
            String bindingId,
            Duration maxAge) {
        ResponseCookie cookie = ResponseCookie.from(BINDING_COOKIE_NAME, signBinding(bindingId))
                .httpOnly(true)
                .secure(isSecureRequest(request))
                .path("/")
                .sameSite("Lax")
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearBindingCookie(HttpServletRequest request, HttpServletResponse response) {
        ResponseCookie cookie = ResponseCookie.from(BINDING_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(isSecureRequest(request))
                .path("/")
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private boolean isSecureRequest(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        if (forwardedProto == null || forwardedProto.isBlank()) {
            return false;
        }
        String firstProto = forwardedProto.split(",")[0].trim();
        return "https".equalsIgnoreCase(firstProto);
    }

    private String getStateParameter(HttpServletRequest request) {
        String state = request.getParameter("state");
        if (state == null || state.isBlank() || state.length() > MAX_STATE_LENGTH) {
            return null;
        }
        return state;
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

    private OAuth2AuthorizationRequest toOAuth2AuthorizationRequest(StoredAuthRequest stored) {
        OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(stored.authorizationUri())
                .clientId(stored.clientId())
                .redirectUri(stored.redirectUri())
                .scopes(stored.scopes() != null ? stored.scopes() : Set.of())
                .state(stored.state())
                .additionalParameters(stored.additionalParameters() != null ? stored.additionalParameters() : Map.of())
                .attributes(stored.attributes() != null ? stored.attributes() : Map.of());

        if (stored.authorizationRequestUri() != null && !stored.authorizationRequestUri().isBlank()) {
            builder.authorizationRequestUri(stored.authorizationRequestUri());
        }

        return builder.build();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record StoredAuthRequest(
            String bindingId,
            String clientChallenge,
            String frontendOrigin,
            String authorizationUri,
            String clientId,
            String redirectUri,
            Set<String> scopes,
            String state,
            Map<String, Object> additionalParameters,
            Map<String, Object> attributes,
            String authorizationRequestUri,
            long expiresAtEpochMs
    ) {
    }
}
