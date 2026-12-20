package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.config.AuthenticatedUserDetails;
import com.rajnishsystems.in.chatbot.config.JwtUtils;
import com.rajnishsystems.in.chatbot.dto.*;
import com.rajnishsystems.in.chatbot.model.ChatSession;
import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.ChatMessageRepository;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.OAuth2HandoffService;
import com.rajnishsystems.in.chatbot.service.OtpService;
import com.rajnishsystems.in.chatbot.service.UsernameAvailabilityService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final Pattern SAFE_USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9._ -]{2,40}$");

    private final AuthenticationManager authenticationManager;
    private final UserRepository userRepository;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final OtpService otpService;
    private final UsernameAvailabilityService usernameAvailabilityService;
    private final OAuth2HandoffService oauth2HandoffService;

    @Value("${spring.security.oauth2.client.registration.google.client-id:}")
    private String googleClientId;

    public AuthController(AuthenticationManager authenticationManager,
                          UserRepository userRepository,
                          ChatSessionRepository sessionRepository,
                          ChatMessageRepository messageRepository,
                          PasswordEncoder passwordEncoder,
                          JwtUtils jwtUtils,
                          OtpService otpService) {
        this(authenticationManager, userRepository, sessionRepository, messageRepository, passwordEncoder, jwtUtils,
                otpService, new UsernameAvailabilityService(userRepository, (StringRedisTemplate) null), null);
    }

    public AuthController(AuthenticationManager authenticationManager,
                          UserRepository userRepository,
                          ChatSessionRepository sessionRepository,
                          ChatMessageRepository messageRepository,
                          PasswordEncoder passwordEncoder,
                          JwtUtils jwtUtils,
                          OtpService otpService,
                          UsernameAvailabilityService usernameAvailabilityService) {
        this(authenticationManager, userRepository, sessionRepository, messageRepository, passwordEncoder, jwtUtils,
                otpService, usernameAvailabilityService, null);
    }

    @Autowired
    public AuthController(AuthenticationManager authenticationManager,
                          UserRepository userRepository,
                          ChatSessionRepository sessionRepository,
                          ChatMessageRepository messageRepository,
                          PasswordEncoder passwordEncoder,
                          JwtUtils jwtUtils,
                          OtpService otpService,
                          UsernameAvailabilityService usernameAvailabilityService,
                          OAuth2HandoffService oauth2HandoffService) {
        this.authenticationManager = authenticationManager;
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtils = jwtUtils;
        this.otpService = otpService;
        this.usernameAvailabilityService = usernameAvailabilityService;
        this.oauth2HandoffService = oauth2HandoffService;
    }

    @GetMapping("/oauth2/status")
    public ResponseEntity<Map<String, Object>> oauth2Status(HttpServletRequest request) {
        boolean configured = googleClientId != null && !googleClientId.isBlank() && !googleClientId.contains("your-client-id");
        String rawServerName = request.getServerName() != null ? request.getServerName().trim().toLowerCase() : "localhost";
        boolean trustedHost = "localhost".equals(rawServerName)
                || "127.0.0.1".equals(rawServerName)
                || "rajnishsystems.in".equals(rawServerName)
                || rawServerName.endsWith(".rajnishsystems.in");

        String baseUrl;
        if (trustedHost) {
            int port = request.getServerPort();
            String portSuffix = (port <= 0 || port == 80 || port == 443) ? "" : ":" + port;
            baseUrl = request.getScheme() + "://" + rawServerName + portSuffix;
        } else {
            baseUrl = "https://api.rajnishsystems.in";
        }
        return ResponseEntity.ok(Map.of(
                "googleConfigured", configured,
                "redirectUri", baseUrl + "/login/oauth2/code/google"
        ));
    }

    @PostMapping("/oauth2/exchange")
    public ResponseEntity<Map<String, Object>> exchangeOAuth2Handoff(@RequestBody Map<String, String> payload) {
        if (oauth2HandoffService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "OAuth2 handoff service is unavailable."));
        }
        String handoffId = payload != null ? payload.get("handoffId") : null;
        String clientNonce = payload != null ? payload.get("clientNonce") : null;

        OAuth2HandoffService.ExchangeResult result = oauth2HandoffService.exchange(handoffId, clientNonce);
        return switch (result.status()) {
            case INVALID -> ResponseEntity.badRequest()
                    .body(Map.of("error", "Google sign-in link expired or already used. Please try again."));
            case CONFIRMATION_REQUIRED -> ResponseEntity.ok(Map.of(
                    "status", "CONFIRMATION_REQUIRED",
                    "email", result.email() != null ? result.email() : "",
                    "username", result.username(),
                    "confirmToken", result.confirmToken()
            ));
            case AUTHENTICATED -> issueOAuthHandoffJwt(result.username(), result.newOAuth());
        };
    }

    @PostMapping("/oauth2/confirm")
    public ResponseEntity<Map<String, Object>> confirmOAuth2Handoff(@RequestBody Map<String, String> payload) {
        if (oauth2HandoffService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "OAuth2 handoff service is unavailable."));
        }
        String handoffId = payload != null ? payload.get("handoffId") : null;
        String confirmToken = payload != null ? payload.get("confirmToken") : null;

        OAuth2HandoffService.AuthenticatedHandoff confirmed = oauth2HandoffService.confirm(handoffId, confirmToken).orElse(null);
        if (confirmed == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Google sign-in confirmation expired or invalid. Please try again."));
        }
        return issueOAuthHandoffJwt(confirmed.username(), confirmed.newOAuth());
    }

    private ResponseEntity<Map<String, Object>> issueOAuthHandoffJwt(String username, boolean newOAuth) {
        User user = userRepository.findByUsername(username).orElse(null);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Account no longer exists."));
        }
        if (user.isGuest()) {
            user.setGuest(false);
            user = userRepository.save(user);
        }
        UserDetails userDetails = new AuthenticatedUserDetails(user);
        String token = jwtUtils.generateToken(userDetails);
        return ResponseEntity.ok(Map.of(
                "status", "AUTHENTICATED",
                "token", token,
                "username", user.getUsername(),
                "newOAuth", newOAuth
        ));
    }

    @GetMapping("/check-email")
    public ResponseEntity<Map<String, Boolean>> checkEmail(@RequestParam String email) {
        if (email == null || email.isBlank()) {
            return ResponseEntity.ok(Map.of("exists", false));
        }
        boolean exists = userRepository.existsByEmail(email.trim().toLowerCase());
        return ResponseEntity.ok(Map.of("exists", exists));
    }

    @GetMapping("/check-username")
    public ResponseEntity<Map<String, Boolean>> checkUsername(@RequestParam String username) {
        if (username == null || username.isBlank()) {
            return ResponseEntity.ok(Map.of("exists", false));
        }
        boolean exists = usernameAvailabilityService.isUsernameTaken(username);
        return ResponseEntity.ok(Map.of("exists", exists));
    }

    @PostMapping("/send-otp")
    public ResponseEntity<?> sendOtp(@RequestBody SendOtpRequest request) {
        if (request.email() == null || request.email().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Email is required."));
        }

        String cleanEmail = request.email().trim().toLowerCase();
        if (userRepository.existsByEmail(cleanEmail)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "This email is already registered. Please log in or use Forgot Password."));
        }

        try {
            otpService.sendOtp(cleanEmail);
            return ResponseEntity.ok(Map.of("message", "OTP sent successfully to " + cleanEmail));
        } catch (Exception ex) {
            log.error("Failed to send registration OTP to {}: {}", cleanEmail, ex.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to send verification email. Please check mail credentials."));
        }
    }

    @PostMapping("/verify-otp")
    public ResponseEntity<?> verifyOtpOnly(@RequestBody Map<String, String> payload) {
        String email = payload.get("email");
        String otp = payload.get("otp");

        if (email == null || email.isBlank() || otp == null || otp.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Email and OTP are required."));
        }

        boolean isValid = otpService.verifyOtp(email.trim().toLowerCase(), otp.trim());
        if (!isValid) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Invalid or expired OTP code."));
        }

        return ResponseEntity.ok(Map.of("message", "OTP verified successfully."));
    }

    @PostMapping("/register")
    public ResponseEntity<?> registerDirect(@RequestBody(required = false) RegisterWithOtpRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("error", "Email verification is required. Please register using OTP verification."));
    }

    @PostMapping("/register-with-otp")
    @Transactional
    public ResponseEntity<?> registerWithOtp(@AuthenticationPrincipal UserDetails currentPrincipal,
                                             @RequestBody RegisterWithOtpRequest request) {
        if (request.email() == null || request.email().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Email is required."));
        }
        if (request.username() == null || request.username().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Username is required."));
        }
        if (request.password() == null || request.password().length() < 6) {
            return ResponseEntity.badRequest().body(Map.of("error", "Password must be at least 6 characters."));
        }

        String cleanEmail = request.email().trim().toLowerCase();
        String cleanUsername = request.username().trim().replaceAll("\\s+", " ");
        if (!SAFE_USERNAME_PATTERN.matcher(cleanUsername).matches()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "Username must be 2-40 characters using only letters, numbers, spaces, dots, hyphens, or underscores."
            ));
        }
        if (cleanUsername.toLowerCase().startsWith("guest_")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Usernames cannot start with 'guest_'."));
        }

        if (userRepository.existsByEmail(cleanEmail)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "This email is already registered. Please log in."));
        }
        if (userRepository.existsByUsername(cleanUsername)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "This username is already taken. Please choose another."));
        }

        if (!otpService.verifyOtp(cleanEmail, request.otp())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Invalid or expired OTP code."));
        }

        // Preserve existing guest session history when upgrading from a guest account
        User user = null;
        if (currentPrincipal != null) {
            User activeUser = userRepository.findByUsername(currentPrincipal.getUsername()).orElse(null);
            if (activeUser != null && activeUser.isGuest()) {
                user = activeUser;
            }
        }
        if (user == null) {
            user = new User();
        } else {
            // Revoke previous guest JWT once upgraded to a registered account
            user.incrementTokenVersion();
        }

        String oldUsername = user.getUsername();
        user.setEmail(cleanEmail);
        user.setUsername(cleanUsername);
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setPasswordSet(true);
        user.setGuest(false);
        userRepository.save(user);

        if (oldUsername != null && !oldUsername.equals(cleanUsername)) {
            usernameAvailabilityService.evictUsername(oldUsername);
        }
        usernameAvailabilityService.markUsernameTaken(cleanUsername);

        if (user.getId() != null) {
            List<ChatSession> existingSessions = sessionRepository.findByUserOrderByIdAsc(user);
            for (ChatSession session : existingSessions) {
                session.setUsername(cleanUsername);
            }
            if (!existingSessions.isEmpty()) {
                sessionRepository.saveAll(existingSessions);
            }
        }

        otpService.clearOtp(cleanEmail);

        UserDetails userDetails = new AuthenticatedUserDetails(user);
        String token = jwtUtils.generateToken(userDetails);
        return ResponseEntity.ok(new AuthResponse(token, user.getUsername(), false, false));
    }

    // Passwordless Sign-In via Email OTP (Step 1: Send login code)
    @PostMapping("/login-otp/send")
    public ResponseEntity<?> sendLoginOtp(@RequestBody Map<String, String> payload) {
        String identifier = payload.get("email");
        if (identifier == null || identifier.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Please enter your registered email or username."));
        }

        String cleanInput = identifier.trim();
        User user = userRepository.findByUsernameOrEmail(cleanInput, cleanInput.toLowerCase()).orElse(null);
        if (user == null || user.isGuest() || user.getEmail() == null || user.getEmail().isBlank()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "No registered account found with that email or username."));
        }

        String targetEmail = user.getEmail().trim().toLowerCase();
        boolean callerProvidedEmail = cleanInput.equalsIgnoreCase(targetEmail);
        String displayEmail = callerProvidedEmail ? targetEmail : maskEmail(targetEmail);
        try {
            otpService.sendLoginOtp(targetEmail);
            return ResponseEntity.ok(Map.of(
                    "message", "Sign-in code sent to " + displayEmail,
                    "email", displayEmail
            ));
        } catch (Exception ex) {
            log.error("Failed to send login OTP to {}: {}", targetEmail, ex.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to send sign-in email. Please try again."));
        }
    }

    // Passwordless Sign-In via Email OTP (Step 2: Verify code & issue JWT)
    @PostMapping("/login-otp/verify")
    public ResponseEntity<?> verifyLoginOtp(@RequestBody Map<String, String> payload) {
        String identifier = payload.get("email");
        String otp = payload.get("otp");

        if (identifier == null || identifier.isBlank() || otp == null || otp.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Email and 6-digit OTP code are required."));
        }

        String cleanInput = identifier.trim();
        User user = userRepository.findByUsernameOrEmail(cleanInput, cleanInput.toLowerCase()).orElse(null);
        if (user == null || user.isGuest() || user.getEmail() == null || user.getEmail().isBlank()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "No registered account found with that email or username."));
        }

        String targetEmail = user.getEmail().trim().toLowerCase();
        if (!otpService.verifyOtp(OtpService.OtpPurpose.LOGIN, targetEmail, otp.trim())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Invalid or expired OTP code."));
        }

        otpService.clearOtp(OtpService.OtpPurpose.LOGIN, targetEmail);

        UserDetails userDetails = new AuthenticatedUserDetails(user);
        String token = jwtUtils.generateToken(userDetails);
        return ResponseEntity.ok(new AuthResponse(token, user.getUsername(), !user.isPasswordSet(), false));
    }

    // Send 6-digit password recovery OTP to registered email (supports email or username lookup)
    @PostMapping("/forgot-password/send-otp")
    public ResponseEntity<?> sendForgotPasswordOtp(@RequestBody Map<String, String> payload) {
        String identifier = payload.get("email");
        if (identifier == null || identifier.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Please enter your registered email address."));
        }

        String cleanInput = identifier.trim();
        User user = userRepository.findByUsernameOrEmail(cleanInput, cleanInput.toLowerCase()).orElse(null);

        if (user == null || user.getEmail() == null || user.getEmail().isBlank()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "No registered account found with that email address."));
        }

        String targetEmail = user.getEmail().trim().toLowerCase();
        boolean callerProvidedEmail = cleanInput.equalsIgnoreCase(targetEmail);
        String displayEmail = callerProvidedEmail ? targetEmail : maskEmail(targetEmail);
        try {
            otpService.sendPasswordResetOtp(targetEmail);
            return ResponseEntity.ok(Map.of(
                    "message", "Password reset OTP sent to " + displayEmail,
                    "maskedEmail", displayEmail,
                    "email", callerProvidedEmail ? targetEmail : ""
            ));
        } catch (Exception ex) {
            log.error("Failed to send password reset OTP to {}: {}", targetEmail, ex.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to send password reset email. Please try again."));
        }
    }

    // Verify OTP and update user password in database
    @PostMapping("/reset-password")
    @Transactional
    public ResponseEntity<?> resetPassword(@RequestBody Map<String, String> payload) {
        String identifier = payload.get("email");
        String otp = payload.get("otp");
        String newPassword = payload.get("newPassword");

        if (identifier == null || identifier.isBlank() || otp == null || otp.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Email and 6-digit OTP code are required."));
        }
        if (newPassword == null || newPassword.isBlank() || newPassword.length() < 6) {
            return ResponseEntity.badRequest().body(Map.of("error", "New password must be at least 6 characters long."));
        }

        String cleanInput = identifier.trim();
        User user = userRepository.findByUsernameOrEmail(cleanInput, cleanInput.toLowerCase())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No account found for this email."));

        String targetEmail = user.getEmail().trim().toLowerCase();
        if (!otpService.verifyOtp(OtpService.OtpPurpose.RESET_PASSWORD, targetEmail, otp.trim())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Invalid or expired OTP code. Please check and try again."));
        }

        user.setPassword(passwordEncoder.encode(newPassword));
        user.setPasswordSet(true);
        user.incrementTokenVersion();
        userRepository.save(user);
        otpService.clearOtp(OtpService.OtpPurpose.RESET_PASSWORD, targetEmail);

        return ResponseEntity.ok(Map.of("message", "Password updated successfully. Please sign in with your new password."));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody AuthRequest request) {
        String identifier = request.effectiveUsername();
        if (identifier.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Username or email is required."));
        }
        if (request.password() == null || request.password().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Password is required."));
        }

        User user = userRepository.findByUsernameOrEmail(identifier, identifier.toLowerCase())
                .orElse(null);

        if (user == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "No account found with this username or email. Please register."));
        }

        if (!user.isPasswordSet()) {
            String message = user.isGuest()
                    ? "Guest sessions do not have a password. Please register an account."
                    : "This account uses Google Sign-In and has no password set yet. Please Continue with Google or use Forgot password.";
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", message));
        }

        if (!passwordEncoder.matches(request.password(), user.getPassword())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Incorrect password. Please try again."));
        }

        UserDetails userDetails = new AuthenticatedUserDetails(user);
        String token = jwtUtils.generateToken(userDetails);
        return ResponseEntity.ok(new AuthResponse(token, user.getUsername(), !user.isPasswordSet(), user.isGuest()));
    }

    @PostMapping("/guest")
    public ResponseEntity<AuthResponse> guestLogin(HttpServletRequest request) {
        // Always mint a fresh unpredictable guest identity rather than reusing accounts by unauthenticated headers
        String candidateUsername = "guest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        while (userRepository.findByUsername(candidateUsername).isPresent()) {
            candidateUsername = "guest_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }

        User newGuest = new User();
        newGuest.setUsername(candidateUsername);
        newGuest.setPassword(passwordEncoder.encode(UUID.randomUUID().toString()));
        newGuest.setGuest(true);
        newGuest.setPasswordSet(false);
        User guestUser = userRepository.save(newGuest);
        usernameAvailabilityService.markUsernameTaken(guestUser.getUsername());

        UserDetails userDetails = new AuthenticatedUserDetails(guestUser);

        String token = jwtUtils.generateToken(userDetails);
        return ResponseEntity.ok(new AuthResponse(token, guestUser.getUsername(), false, true));
    }

    private static String maskEmail(String email) {
        int atIdx = email.indexOf('@');
        if (atIdx <= 1) {
            return "***" + (atIdx >= 0 ? email.substring(atIdx) : "");
        }
        String local = email.substring(0, atIdx);
        String domain = email.substring(atIdx);
        int visible = Math.min(2, Math.max(1, local.length() / 3));
        return local.substring(0, visible) + "****" + domain;
    }

    @PostMapping("/set-credentials")
    @Transactional
    public ResponseEntity<AuthResponse> setCredentials(@AuthenticationPrincipal UserDetails userDetails,
                                                       @RequestBody SetCredentialsRequest request) {
        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unauthorized user.");
        }

        User user = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        String cleanUsername = request.username() != null ? request.username().trim().replaceAll("\\s+", " ") : "";
        if (!SAFE_USERNAME_PATTERN.matcher(cleanUsername).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Username must be 2-40 characters using only letters, numbers, spaces, dots, hyphens, or underscores.");
        }
        if (request.password() == null || request.password().isBlank() || request.password().length() < 6) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid password (min 6 characters) is required.");
        }
        if (cleanUsername.toLowerCase().startsWith("guest_")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Usernames cannot start with 'guest_'.");
        }

        if (!user.getUsername().equals(cleanUsername) && userRepository.existsByUsername(cleanUsername)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username is already taken.");
        }

        String oldUsername = user.getUsername();
        user.setUsername(cleanUsername);
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setPasswordSet(true);
        user.incrementTokenVersion();
        userRepository.save(user);

        if (!cleanUsername.equals(oldUsername)) {
            List<ChatSession> existingSessions = sessionRepository.findByUserOrderByIdAsc(user);
            for (ChatSession session : existingSessions) {
                session.setUsername(cleanUsername);
            }
            if (!existingSessions.isEmpty()) {
                sessionRepository.saveAll(existingSessions);
            }
            usernameAvailabilityService.evictUsername(oldUsername);
        }
        usernameAvailabilityService.markUsernameTaken(cleanUsername);

        UserDetails updatedDetails = new AuthenticatedUserDetails(user);
        String newToken = jwtUtils.generateToken(updatedDetails);
        return ResponseEntity.ok(new AuthResponse(newToken, user.getUsername(), false, user.isGuest()));
    }
}