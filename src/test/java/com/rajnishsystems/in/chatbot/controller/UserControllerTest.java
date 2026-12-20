package com.rajnishsystems.in.chatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rajnishsystems.in.chatbot.config.JwtUtils;
import com.rajnishsystems.in.chatbot.model.ChatSession;
import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class UserControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private UserRepository userRepository;

    @Mock
    private ChatSessionRepository sessionRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtUtils jwtUtils;

    private User mockUser;
    private UserDetails mockUserDetails;

    @BeforeEach
    void setUp() {
        mockUser = new User();
        mockUser.setId(1L);
        mockUser.setUsername("rajnish");
        mockUser.setEmail("rajnish@example.com");
        mockUser.setPassword("encoded");
        mockUser.setPasswordSet(true);
        mockUser.setTokensUsed(150L);
        mockUser.setApiCallsCount(4L);

        mockUserDetails = new org.springframework.security.core.userdetails.User(
                "rajnish", "encoded", new ArrayList<>()
        );

        HandlerMethodArgumentResolver authPrincipalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType().isAssignableFrom(UserDetails.class);
            }

            @Override
            public Object resolveArgument(MethodParameter parameter,
                                          ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest,
                                          WebDataBinderFactory binderFactory) {
                return mockUserDetails;
            }
        };

        UserController controller = new UserController(userRepository, sessionRepository, passwordEncoder, jwtUtils);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(authPrincipalResolver)
                .build();
    }

    @Test
    @DisplayName("GET /api/users/me - Should return full profile including usage stats")
    void testGetProfileIncludesUsage() throws Exception {
        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));

        mockMvc.perform(get("/api/users/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("rajnish"))
                .andExpect(jsonPath("$.email").value("rajnish@example.com"))
                .andExpect(jsonPath("$.tokensUsed").value(150))
                .andExpect(jsonPath("$.apiCallsCount").value(4));
    }

    @Test
    @DisplayName("PUT /api/users/profile - Should update username and return refreshed JWT token")
    void testUpdateUsernameRefreshesToken() throws Exception {
        ChatSession session = new ChatSession();
        session.setId(11L);
        session.setUsername("rajnish");

        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));
        when(userRepository.existsByUsername("rajnish_pro")).thenReturn(false);
        when(sessionRepository.findByUserOrderByIdAsc(mockUser)).thenReturn(List.of(session));
        when(jwtUtils.generateToken(any(UserDetails.class))).thenReturn("new-jwt-token");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        mockMvc.perform(put("/api/users/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "rajnish_pro",
                                "removeProfilePic", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("rajnish_pro"))
                .andExpect(jsonPath("$.token").value("new-jwt-token"))
                .andExpect(jsonPath("$.profilePic").doesNotExist());
    }

    @Test
    @DisplayName("POST /api/users/change-password - Should allow first-time password creation without oldPassword")
    void testFirstTimePasswordCreation() throws Exception {
        mockUser.setPasswordSet(false);
        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));
        when(passwordEncoder.encode("secret123")).thenReturn("newEncoded");

        mockMvc.perform(post("/api/users/change-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "oldPassword", "",
                                "newPassword", "secret123"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Password saved successfully."));
    }

    @Test
    @DisplayName("GET /api/users/usage - Should forbid querying another user's usage")
    void testGetUserUsageBlocksOtherUsers() throws Exception {
        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));

        mockMvc.perform(get("/api/users/usage").param("username", "other_user"))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/users/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("rajnish"))
                .andExpect(jsonPath("$.tokensUsed").value(150));
    }

    @Test
    @DisplayName("PUT /api/users/profile - Should reject reserved guest_ username for registered user")
    void testUpdateUsernameRejectsGuestPrefix() throws Exception {
        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));

        mockMvc.perform(put("/api/users/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", "guest_spoof"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("PUT /api/users/profile - Should reject unsafe javascript or SVG profilePic payloads")
    void testUpdateProfileRejectsUnsafeProfilePic() throws Exception {
        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));

        mockMvc.perform(put("/api/users/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("profilePic", "javascript:alert(1)"))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/users/profile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("profilePic", "data:image/svg+xml;base64,PHN2Zz4="))))
                .andExpect(status().isBadRequest());
    }
}
