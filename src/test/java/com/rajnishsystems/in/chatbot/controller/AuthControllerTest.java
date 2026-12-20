package com.rajnishsystems.in.chatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajnishsystems.in.chatbot.config.JwtUtils;
import com.rajnishsystems.in.chatbot.dto.AuthRequest;
import com.rajnishsystems.in.chatbot.dto.RegisterWithOtpRequest;
import com.rajnishsystems.in.chatbot.dto.SendOtpRequest;
import com.rajnishsystems.in.chatbot.dto.SetCredentialsRequest;
import com.rajnishsystems.in.chatbot.model.ChatSession;
import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.ChatMessageRepository;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import com.rajnishsystems.in.chatbot.service.OtpService;
import com.rajnishsystems.in.chatbot.service.UsernameAvailabilityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AuthControllerTest {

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
    private JwtUtils jwtUtils;

    @Mock
    private OtpService otpService;

    @Mock
    private UsernameAvailabilityService usernameAvailabilityService;

    @BeforeEach
    void setUp() {
        HandlerMethodArgumentResolver nullableAuthPrincipalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType().isAssignableFrom(UserDetails.class);
            }

            @Override
            public Object resolveArgument(MethodParameter parameter,
                                          ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest,
                                          WebDataBinderFactory binderFactory) {
                return null;
            }
        };

        AuthController authController = new AuthController(
                authenticationManager,
                userRepository,
                sessionRepository,
                messageRepository,
                passwordEncoder,
                jwtUtils,
                otpService,
                usernameAvailabilityService
        );
        mockMvc = MockMvcBuilders.standaloneSetup(authController)
                .setCustomArgumentResolvers(nullableAuthPrincipalResolver)
                .build();
    }

    @Test
    @DisplayName("GET /api/auth/check-email - Should return true when email exists")
    void testCheckEmailExists() throws Exception {
        when(userRepository.existsByEmail("test@example.com")).thenReturn(true);

        mockMvc.perform(get("/api/auth/check-email")
                        .param("email", "test@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exists").value(true));
    }

    @Test
    @DisplayName("POST /api/auth/send-otp - Should return 200 when OTP is sent")
    void testSendOtpSuccess() throws Exception {
        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        doNothing().when(otpService).sendOtp("new@example.com");

        SendOtpRequest request = new SendOtpRequest("new@example.com");

        mockMvc.perform(post("/api/auth/send-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("POST /api/auth/register-with-otp - Should successfully register new user")
    void testRegisterWithOtpSuccess() throws Exception {
        RegisterWithOtpRequest request = new RegisterWithOtpRequest(
                "new@example.com", "123456", "newuser", "password123"
        );

        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userRepository.existsByUsername("newuser")).thenReturn(false);
        when(otpService.verifyOtp("new@example.com", "123456")).thenReturn(true);
        when(passwordEncoder.encode(anyString())).thenReturn("encodedPassword");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(jwtUtils.generateToken(any(UserDetails.class))).thenReturn("mock-jwt-token");

        mockMvc.perform(post("/api/auth/register-with-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("mock-jwt-token"))
                .andExpect(jsonPath("$.username").value("newuser"));

        verify(otpService, times(1)).clearOtp("new@example.com");
        verify(usernameAvailabilityService, times(1)).markUsernameTaken("newuser");
    }

    @Test
    @DisplayName("POST /api/auth/register-with-otp - Should return 409 Conflict when username already exists")
    void testRegisterWithOtpUsernameTaken() throws Exception {
        RegisterWithOtpRequest request = new RegisterWithOtpRequest(
                "new@example.com", "123456", "existingUser", "password123"
        );

        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userRepository.existsByUsername("existingUser")).thenReturn(true);

        mockMvc.perform(post("/api/auth/register-with-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict());

        // Verify OTP is NOT cleared so the user can re-try with another username
        verify(otpService, never()).clearOtp(anyString());
    }

    @Test
    @DisplayName("POST /api/auth/login - Should return JWT token on valid credentials")
    void testLoginSuccess() throws Exception {
        AuthRequest request = new AuthRequest("rajnish", "password123");

        User mockUser = new User();
        mockUser.setUsername("rajnish");
        mockUser.setPassword("hashedPassword");
        mockUser.setPasswordSet(true);
        mockUser.setGuest(false);

        when(userRepository.findByUsernameOrEmail("rajnish", "rajnish")).thenReturn(Optional.of(mockUser));
        when(passwordEncoder.matches("password123", "hashedPassword")).thenReturn(true);
        when(jwtUtils.generateToken(any(UserDetails.class))).thenReturn("valid-jwt-token");

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("valid-jwt-token"))
                .andExpect(jsonPath("$.username").value("rajnish"));
    }

    @Test
    @DisplayName("POST /api/auth/login - Should return 401 on bad credentials")
    void testLoginBadCredentials() throws Exception {
        AuthRequest request = new AuthRequest("rajnish", "wrongPassword");

        User mockUser = new User();
        mockUser.setUsername("rajnish");
        mockUser.setPassword("hashedPassword");
        mockUser.setPasswordSet(true);
        mockUser.setGuest(false);

        when(userRepository.findByUsernameOrEmail("rajnish", "rajnish")).thenReturn(Optional.of(mockUser));
        when(passwordEncoder.matches("wrongPassword", "hashedPassword")).thenReturn(false);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("POST /api/auth/guest - Should create and return guest session token")
    void testGuestLogin() throws Exception {
        when(userRepository.findByUsername(anyString())).thenReturn(Optional.empty());
        when(passwordEncoder.encode(anyString())).thenReturn("hashedPassword");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(jwtUtils.generateToken(any(UserDetails.class))).thenReturn("guest-jwt-token");

        mockMvc.perform(post("/api/auth/guest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("guest-jwt-token"))
                .andExpect(jsonPath("$.isGuest").value(true));
    }

    @Test
    @DisplayName("POST /api/auth/login - Should guide Google OAuth user without password set")
    void testLoginOAuthUserWithoutPasswordReturnsHelpfulMessage() throws Exception {
        AuthRequest request = new AuthRequest("google_user@gmail.com", "anypass");

        User oauthUser = new User();
        oauthUser.setUsername("google_user");
        oauthUser.setEmail("google_user@gmail.com");
        oauthUser.setPassword("placeholder");
        oauthUser.setPasswordSet(false);
        oauthUser.setGuest(false);

        when(userRepository.findByUsernameOrEmail("google_user@gmail.com", "google_user@gmail.com"))
                .thenReturn(Optional.of(oauthUser));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Google Sign-In")));
    }

    @Test
    @DisplayName("POST /api/auth/set-credentials - Should update username across existing ChatSessions")
    void testSetCredentialsSyncsSessionUsernames() throws Exception {
        User oauthUser = new User();
        oauthUser.setId(7L);
        oauthUser.setUsername("old_oauth");
        oauthUser.setPassword("placeholder");
        oauthUser.setPasswordSet(false);
        oauthUser.setGuest(false);

        ChatSession session = new ChatSession();
        session.setId(42L);
        session.setUsername("old_oauth");

        UserDetails principal = new org.springframework.security.core.userdetails.User(
                "old_oauth", "placeholder", List.of()
        );
        AuthController controller = new AuthController(
                authenticationManager, userRepository, sessionRepository, messageRepository,
                passwordEncoder, jwtUtils, otpService, usernameAvailabilityService
        );
        MockMvc authedMvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.getParameterType().isAssignableFrom(UserDetails.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                        return principal;
                    }
                })
                .build();

        when(userRepository.findByUsername("old_oauth")).thenReturn(Optional.of(oauthUser));
        when(userRepository.existsByUsername("new_oauth")).thenReturn(false);
        when(passwordEncoder.encode("secret123")).thenReturn("encoded");
        when(sessionRepository.findByUserOrderByIdAsc(oauthUser)).thenReturn(List.of(session));
        when(jwtUtils.generateToken(any(UserDetails.class))).thenReturn("refreshed-jwt");

        authedMvc.perform(post("/api/auth/set-credentials")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SetCredentialsRequest("new_oauth", "secret123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("new_oauth"))
                .andExpect(jsonPath("$.token").value("refreshed-jwt"));

        org.junit.jupiter.api.Assertions.assertEquals("new_oauth", session.getUsername());
        verify(sessionRepository).saveAll(List.of(session));
    }
}
