package com.rajnishsystems.in.chatbot.config;

import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.RateLimitingService;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private static final long GUEST_CHAT_DAILY_LIMIT = 10;
    private static final long USER_CHAT_DAILY_LIMIT = 50;
    private static final long GUEST_AUDIO_DAILY_LIMIT = 15;
    private static final long USER_AUDIO_DAILY_LIMIT = 50;
    private static final long OTP_SEND_WINDOW_LIMIT = 5;
    private static final long AUTH_ATTEMPT_WINDOW_LIMIT = 15;
    private static final long GUEST_CREATE_WINDOW_LIMIT = 20;
    private static final long AVAILABILITY_CHECK_WINDOW_LIMIT = 60;

    private static final Set<String> OTP_SEND_PATHS = Set.of(
            "/api/auth/send-otp",
            "/api/auth/login-otp/send",
            "/api/auth/forgot-password/send-otp"
    );

    private static final Set<String> AUTH_ATTEMPT_PATHS = Set.of(
            "/api/auth/login",
            "/api/auth/login-otp/verify",
            "/api/auth/verify-otp",
            "/api/auth/reset-password",
            "/api/auth/register-with-otp",
            "/api/auth/set-credentials",
            "/api/auth/oauth2/exchange",
            "/api/auth/oauth2/confirm",
            "/api/users/change-password"
    );

    private final UserRepository userRepository;
    private final RateLimitingService rateLimitingService;
    private final boolean trustProxyHeaders;

    public RateLimitFilter(UserRepository userRepository) {
        this(userRepository, new RateLimitingService(), false);
    }

    @Autowired
    public RateLimitFilter(
            UserRepository userRepository,
            RateLimitingService rateLimitingService,
            @Value("${app.rate-limit.trust-proxy-headers:false}") boolean trustProxyHeaders) {
        this.userRepository = userRepository;
        this.rateLimitingService = rateLimitingService != null ? rateLimitingService : new RateLimitingService();
        this.trustProxyHeaders = trustProxyHeaders;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = canonicalizeRequestPath(request);

        if (isChatStreamEndpoint(path)) {
            handleAuthenticatedFeatureLimit(request, response, filterChain, "chat", GUEST_CHAT_DAILY_LIMIT, USER_CHAT_DAILY_LIMIT, true);
            return;
        }

        if ("/api/chat/transcribe".equals(path)) {
            handleAuthenticatedFeatureLimit(request, response, filterChain, "audio", GUEST_AUDIO_DAILY_LIMIT, USER_AUDIO_DAILY_LIMIT, false);
            return;
        }

        if (OTP_SEND_PATHS.contains(path)) {
            handleAuthIpLimit(request, response, filterChain, "auth:otp-send:", OTP_SEND_WINDOW_LIMIT, Duration.ofMinutes(15),
                    "Too many OTP requests. Please wait a few minutes before requesting another code.");
            return;
        }

        if (AUTH_ATTEMPT_PATHS.contains(path)
                || ("DELETE".equalsIgnoreCase(request.getMethod()) && "/api/users/me".equals(path))) {
            handleAuthIpLimit(request, response, filterChain, "auth:attempt:", AUTH_ATTEMPT_WINDOW_LIMIT, Duration.ofMinutes(15),
                    "Too many authentication attempts. Please wait a few minutes and try again.");
            return;
        }

        if ("/api/auth/guest".equals(path)) {
            handleAuthIpLimit(request, response, filterChain, "auth:guest:", GUEST_CREATE_WINDOW_LIMIT, Duration.ofMinutes(15),
                    "Too many guest session requests. Please try again shortly.");
            return;
        }

        if ("/api/auth/check-username".equals(path) || "/api/auth/check-email".equals(path)) {
            handleAuthIpLimit(request, response, filterChain, "auth:check:", AVAILABILITY_CHECK_WINDOW_LIMIT, Duration.ofMinutes(1),
                    "Too many availability checks. Please slow down.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean isChatStreamEndpoint(String path) {
        return path != null && path.startsWith("/api/chat/") && path.endsWith("/stream");
    }

    static String canonicalizeRequestPath(HttpServletRequest request) {
        String rawUri = request.getRequestURI();
        if (rawUri == null || rawUri.isBlank()) {
            rawUri = request.getServletPath();
        }
        if (rawUri == null || rawUri.isBlank()) {
            return "/";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isBlank() && rawUri.startsWith(contextPath)) {
            rawUri = rawUri.substring(contextPath.length());
        }
        int queryIdx = rawUri.indexOf('?');
        if (queryIdx >= 0) {
            rawUri = rawUri.substring(0, queryIdx);
        }

        // Decode percent sequences twice to catch single/double-encoded slashes or letters, then strip matrix params
        String decoded = decodePercentEncoded(decodePercentEncoded(rawUri)).replace('\\', '/');
        String[] segments = decoded.split("/", -1);
        Deque<String> resolved = new ArrayDeque<>();
        for (String segment : segments) {
            int semiIdx = segment.indexOf(';');
            String clean = semiIdx >= 0 ? segment.substring(0, semiIdx) : segment;
            if (clean.isEmpty() || ".".equals(clean)) {
                continue;
            }
            if ("..".equals(clean)) {
                if (!resolved.isEmpty()) {
                    resolved.removeLast();
                }
                continue;
            }
            resolved.addLast(clean);
        }
        if (resolved.isEmpty()) {
            return "/";
        }
        StringBuilder sb = new StringBuilder();
        for (String seg : resolved) {
            sb.append('/').append(seg);
        }
        return sb.toString();
    }

    private static String decodePercentEncoded(String input) {
        if (input == null || input.indexOf('%') < 0) {
            return input == null ? "" : input;
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < input.length()) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bytes.write(utf8, 0, utf8.length);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private void handleAuthenticatedFeatureLimit(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            String featurePrefix,
            long guestCapacity,
            long userCapacity,
            boolean isChatStream) throws ServletException, IOException {

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            filterChain.doFilter(request, response);
            return;
        }

        String username = auth.getName();
        User user = userRepository.findByUsername(username).orElse(null);
        boolean isGuest = (user != null) && user.isGuest();

        // Bind guest quotas to the validated client IP so clearing browser storage cannot bypass limits
        String clientIp = extractClientIp(request);
        String rateLimitKey = isGuest
                ? featurePrefix + ":guest:" + clientIp
                : featurePrefix + ":user:" + username;
        long capacity = isGuest ? guestCapacity : userCapacity;

        ConsumptionProbe probe = rateLimitingService.tryConsume(rateLimitKey, capacity, Duration.ofDays(1));
        if (probe.isConsumed()) {
            response.addHeader("X-Rate-Limit-Remaining", String.valueOf(probe.getRemainingTokens()));
            filterChain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = Math.max(1L, probe.getNanosToWaitForRefill() / 1_000_000_000L);
        log.warn("Rate limit exhausted for key: {} (isGuest: {})", rateLimitKey, isGuest);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType("application/json");
        response.addHeader("X-Rate-Limit-Remaining", "0");
        response.addHeader("X-Rate-Limit-Retry-After-Seconds", String.valueOf(retryAfterSeconds));

        String jsonResponse;
        if (isChatStream) {
            jsonResponse = isGuest
                    ? "{\"error\": \"LIMIT_REACHED\", \"isGuest\": true, \"message\": \"Daily limit reached. Please create a free account or sign in to continue chatting.\"}"
                    : "{\"error\": \"LIMIT_REACHED\", \"isGuest\": false, \"message\": \"Daily limit reached. Your quota will reset after 24 hours. Please try again tomorrow.\"}";
        } else {
            jsonResponse = isGuest
                    ? "{\"error\": \"LIMIT_REACHED\", \"isGuest\": true, \"message\": \"Daily voice limit reached. Sign in to continue using voice input.\"}"
                    : "{\"error\": \"LIMIT_REACHED\", \"isGuest\": false, \"message\": \"Daily voice limit reached. Please try again after 24 hours.\"}";
        }

        response.getWriter().write(jsonResponse);
    }

    private void handleAuthIpLimit(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            String keyPrefix,
            long capacity,
            Duration window,
            String message) throws ServletException, IOException {

        String clientIp = extractClientIp(request);
        String key = keyPrefix + clientIp;
        ConsumptionProbe probe = rateLimitingService.tryConsume(key, capacity, window);

        if (probe.isConsumed()) {
            response.addHeader("X-Rate-Limit-Remaining", String.valueOf(probe.getRemainingTokens()));
            filterChain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = Math.max(1L, probe.getNanosToWaitForRefill() / 1_000_000_000L);
        log.warn("Auth rate limit exceeded for key: {}", key);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType("application/json");
        response.addHeader("X-Rate-Limit-Remaining", "0");
        response.addHeader("X-Rate-Limit-Retry-After-Seconds", String.valueOf(retryAfterSeconds));
        response.getWriter().write("{\"error\": \"RATE_LIMIT_EXCEEDED\", \"message\": \"" + message + "\"}");
    }

    // Only accept proxy forwarding headers when the socket connection comes from a local/private reverse proxy
    private String extractClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (trustProxyHeaders || isTrustedProxyAddress(remoteAddr)) {
            String forwarded = firstValidIp(
                    request.getHeader("CF-Connecting-IP"),
                    firstCsvEntry(request.getHeader("X-Forwarded-For")),
                    request.getHeader("X-Real-IP")
            );
            if (forwarded != null) {
                return forwarded;
            }
        }
        return (remoteAddr != null && !remoteAddr.isBlank()) ? remoteAddr.trim() : "127.0.0.1";
    }

    private String firstCsvEntry(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        return header.split(",")[0].trim();
    }

    private String firstValidIp(String... candidates) {
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank() || "unknown".equalsIgnoreCase(candidate.trim())) {
                continue;
            }
            String trimmed = candidate.trim();
            if (trimmed.length() <= 64 && isValidIpLiteral(trimmed)) {
                return trimmed;
            }
        }
        return null;
    }

    private boolean isValidIpLiteral(String candidate) {
        if (!candidate.matches("[0-9a-fA-F:.]+")) {
            return false;
        }
        try {
            InetAddress.getByName(candidate);
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private boolean isTrustedProxyAddress(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(remoteAddr.trim());
            return addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
