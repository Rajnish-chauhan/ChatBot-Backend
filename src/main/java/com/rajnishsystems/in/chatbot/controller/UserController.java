package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.config.AuthenticatedUserDetails;
import com.rajnishsystems.in.chatbot.config.JwtUtils;
import com.rajnishsystems.in.chatbot.dto.ChangePasswordRequest;
import com.rajnishsystems.in.chatbot.dto.UserProfileResponse;
import com.rajnishsystems.in.chatbot.model.ChatSession;
import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.UsernameAvailabilityService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/users")
public class UserController {

    private static final int MAX_PROFILE_PIC_LENGTH = 3 * 1024 * 1024;
    private static final Pattern SAFE_USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9._ -]{2,40}$");
    private static final Pattern SAFE_RASTER_DATA_URI = Pattern.compile(
            "^data:image/(png|jpeg|jpg|webp|gif);base64,[A-Za-z0-9+/=\\r\\n]+$",
            Pattern.CASE_INSENSITIVE
    );

    private final UserRepository userRepository;
    private final ChatSessionRepository sessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final UsernameAvailabilityService usernameAvailabilityService;

    public UserController(UserRepository userRepository,
                          ChatSessionRepository sessionRepository,
                          PasswordEncoder passwordEncoder,
                          JwtUtils jwtUtils) {
        this(userRepository, sessionRepository, passwordEncoder, jwtUtils,
                new UsernameAvailabilityService(userRepository, (StringRedisTemplate) null));
    }

    @Autowired
    public UserController(UserRepository userRepository,
                          ChatSessionRepository sessionRepository,
                          PasswordEncoder passwordEncoder,
                          JwtUtils jwtUtils,
                          UsernameAvailabilityService usernameAvailabilityService) {
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtUtils = jwtUtils;
        this.usernameAvailabilityService = usernameAvailabilityService;
    }

    // 1. Fetch current logged-in user profile
    @GetMapping("/me")
    public ResponseEntity<UserProfileResponse> getMyProfile(@AuthenticationPrincipal UserDetails userDetails) {
        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        User user = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        return ResponseEntity.ok(toProfileResponse(user, null));
    }

    // 2. Update Profile Picture and/or Custom Username (issuing refreshed JWT if username changes)
    @PutMapping("/profile")
    @Transactional
    public ResponseEntity<UserProfileResponse> updateProfile(
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestBody Map<String, Object> payload) {

        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        User user = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        boolean removePic = Boolean.TRUE.equals(payload.get("removeProfilePic"));
        Object rawPicObj = payload.get("profilePic");
        if (removePic) {
            user.setProfilePic(null);
        } else if (rawPicObj instanceof String newProfilePic) {
            if (newProfilePic.isBlank()) {
                user.setProfilePic(null);
            } else {
                user.setProfilePic(validateProfilePic(newProfilePic));
            }
        }

        String refreshedToken = null;
        String oldUsername = user.getUsername();
        String updatedUsername = null;
        Object rawUsernameObj = payload.get("username");
        if (rawUsernameObj instanceof String newUsername && !newUsername.isBlank()) {
            String cleanUsername = newUsername.trim().replaceAll("\\s+", " ");
            if (!SAFE_USERNAME_PATTERN.matcher(cleanUsername).matches()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Username must be 2-40 characters using only letters, numbers, spaces, dots, hyphens, or underscores.");
            }
            if (!user.isGuest() && cleanUsername.toLowerCase().startsWith("guest_")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Usernames cannot start with 'guest_'.");
            }
            if (!cleanUsername.equals(oldUsername)) {
                if (userRepository.existsByUsername(cleanUsername)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "This username is already taken. Please choose another.");
                }
                user.setUsername(cleanUsername);
                user.incrementTokenVersion();
                updatedUsername = cleanUsername;

                List<ChatSession> userSessions = sessionRepository.findByUserOrderByIdAsc(user);
                for (ChatSession session : userSessions) {
                    session.setUsername(cleanUsername);
                }
                if (!userSessions.isEmpty()) {
                    sessionRepository.saveAll(userSessions);
                }

                UserDetails updatedDetails = new AuthenticatedUserDetails(user);
                refreshedToken = jwtUtils.generateToken(updatedDetails);
            }
        }

        userRepository.save(user);
        if (updatedUsername != null) {
            usernameAvailabilityService.evictUsername(oldUsername);
            usernameAvailabilityService.markUsernameTaken(updatedUsername);
        }

        return ResponseEntity.ok(toProfileResponse(user, refreshedToken));
    }

    private UserProfileResponse toProfileResponse(User user, String token) {
        return new UserProfileResponse(
                user.getId(),
                user.getUsername(),
                user.getEmail(),
                user.isGuest(),
                user.isPasswordSet(),
                user.getProfilePic(),
                user.getTokensUsed(),
                user.getApiCallsCount(),
                token
        );
    }

    // 3. Change or Create Password
    @PostMapping("/change-password")
    @Transactional
    public ResponseEntity<Map<String, String>> changePassword(
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestBody ChangePasswordRequest request) {

        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        User user = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        if (request.newPassword() == null || request.newPassword().isBlank() || request.newPassword().length() < 6) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "New password must be at least 6 characters long.");
        }

        if (user.isPasswordSet()) {
            if (request.oldPassword() == null || request.oldPassword().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Please enter your current password.");
            }
            if (!passwordEncoder.matches(request.oldPassword(), user.getPassword())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Current password is incorrect.");
            }
            if (passwordEncoder.matches(request.newPassword(), user.getPassword())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "New password must be different from your current password.");
            }
        }

        user.setPassword(passwordEncoder.encode(request.newPassword()));
        user.setPasswordSet(true);
        user.incrementTokenVersion();
        userRepository.save(user);

        String refreshedToken = jwtUtils.generateToken(new AuthenticatedUserDetails(user));
        if (refreshedToken != null && !refreshedToken.isBlank()) {
            return ResponseEntity.ok(Map.of(
                    "message", "Password saved successfully.",
                    "token", refreshedToken
            ));
        }
        return ResponseEntity.ok(Map.of("message", "Password saved successfully."));
    }

    // 4. Token & API usage stats for the currently authenticated user only
    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUserUsage(
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestParam(required = false) String username) {

        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }

        User authenticatedUser = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        if (username != null && !username.isBlank() && !username.trim().equals(authenticatedUser.getUsername())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to another user's usage statistics.");
        }

        return ResponseEntity.ok(Map.of(
                "username", authenticatedUser.getUsername(),
                "email", authenticatedUser.getEmail() != null ? authenticatedUser.getEmail() : "N/A",
                "tokensUsed", authenticatedUser.getTokensUsed(),
                "apiCallsCount", authenticatedUser.getApiCallsCount()
        ));
    }

    // 5. Delete account permanently with required password verification
    @DeleteMapping("/me")
    @Transactional
    public ResponseEntity<Void> deleteMyAccount(
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestParam(value = "password", required = false) String passwordParam,
            @RequestBody(required = false) Map<String, String> payload) {

        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required.");
        }
        User user = userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        // Extract password from query param or JSON payload
        String password = (passwordParam != null && !passwordParam.isBlank())
                ? passwordParam
                : (payload != null ? payload.get("password") : null);

        // Enforce password verification for registered users who have a password set
        if (user.isPasswordSet()) {
            if (password == null || password.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Please enter your password to confirm account deletion.");
            }
            if (!passwordEncoder.matches(password, user.getPassword())) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Incorrect password. Account deletion denied.");
            }
        }

        String deletedUsername = user.getUsername();
        sessionRepository.deleteAll(sessionRepository.findByUserOrderByIdAsc(user));
        userRepository.delete(user);
        usernameAvailabilityService.evictUsername(deletedUsername);

        return ResponseEntity.noContent().build();
    }

    private static String validateProfilePic(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_PROFILE_PIC_LENGTH) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Profile image exceeds maximum permitted size.");
        }
        if (SAFE_RASTER_DATA_URI.matcher(trimmed).matches()) {
            return trimmed;
        }
        if (trimmed.length() <= 2048 && !trimmed.chars().anyMatch(Character::isWhitespace)) {
            try {
                URI uri = URI.create(trimmed);
                String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
                if ("https".equals(scheme)
                        && uri.getHost() != null
                        && !uri.getHost().isBlank()
                        && uri.getUserInfo() == null) {
                    return trimmed;
                }
            } catch (IllegalArgumentException ignored) {
                // Fall through to BAD_REQUEST
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Profile picture must be a valid PNG, JPEG, WebP, GIF image or HTTPS URL.");
    }
}