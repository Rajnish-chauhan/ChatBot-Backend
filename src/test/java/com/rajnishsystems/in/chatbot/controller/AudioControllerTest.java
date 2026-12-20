package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.model.User;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.audio.transcription.AudioTranscription;
import org.springframework.ai.audio.transcription.AudioTranscriptionPrompt;
import org.springframework.ai.audio.transcription.AudioTranscriptionResponse;
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.ArrayList;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AudioControllerTest {

    private MockMvc mockMvc;

    @Mock
    private ObjectProvider<OpenAiAudioTranscriptionModel> transcriptionModelProvider;

    @Mock
    private OpenAiAudioTranscriptionModel transcriptionModel;

    @Mock
    private UserRepository userRepository;

    private User mockUser;
    private UserDetails mockUserDetails;

    @BeforeEach
    void setUp() {
        mockUser = new User();
        mockUser.setId(1L);
        mockUser.setUsername("rajnish");

        mockUserDetails = new org.springframework.security.core.userdetails.User(
                "rajnish", "password", new ArrayList<>()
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

        AudioController audioController = new AudioController(transcriptionModelProvider, userRepository);
        mockMvc = MockMvcBuilders.standaloneSetup(audioController)
                .setCustomArgumentResolvers(authPrincipalResolver)
                .build();
    }

    @Test
    @DisplayName("POST /api/chat/transcribe - Should transcribe uploaded audio")
    void testTranscribeAudioSuccess() throws Exception {
        MockMultipartFile audioFile = new MockMultipartFile(
                "file", "voice.webm", "audio/webm", new byte[]{1, 2, 3, 4}
        );

        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));
        when(transcriptionModelProvider.getIfAvailable()).thenReturn(transcriptionModel);
        when(transcriptionModel.call(any(AudioTranscriptionPrompt.class)))
                .thenReturn(new AudioTranscriptionResponse(new AudioTranscription("hello world")));

        mockMvc.perform(multipart("/api/chat/transcribe").file(audioFile))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("hello world"));
    }

    @Test
    @DisplayName("POST /api/chat/transcribe - Should reject empty audio file")
    void testTranscribeEmptyAudioReturnsBadRequest() throws Exception {
        MockMultipartFile emptyFile = new MockMultipartFile(
                "file", "voice.webm", "audio/webm", new byte[0]
        );

        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));

        mockMvc.perform(multipart("/api/chat/transcribe").file(emptyFile))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("No audio data received."));
    }

    @Test
    @DisplayName("POST /api/chat/transcribe - Should retry in English when auto-detect emits Urdu/Arabic script")
    void testTranscribeRetriesWhenUrduScriptDetected() throws Exception {
        MockMultipartFile audioFile = new MockMultipartFile(
                "file", "voice.webm", "audio/webm", new byte[]{1, 2, 3, 4}
        );

        when(userRepository.findByUsername("rajnish")).thenReturn(Optional.of(mockUser));
        when(transcriptionModelProvider.getIfAvailable()).thenReturn(transcriptionModel);
        when(transcriptionModel.call(any(AudioTranscriptionPrompt.class)))
                .thenReturn(new AudioTranscriptionResponse(new AudioTranscription("ہیلو ہاؤ آر یو")))
                .thenReturn(new AudioTranscriptionResponse(new AudioTranscription("Hello, how are you?")));

        mockMvc.perform(multipart("/api/chat/transcribe").file(audioFile).param("language", "auto"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Hello, how are you?"));

        org.mockito.Mockito.verify(transcriptionModel, org.mockito.Mockito.times(2))
                .call(any(AudioTranscriptionPrompt.class));
    }

    @Test
    @DisplayName("AudioController configures distinct options for English, Hindi, Bhojpuri, and Auto")
    void testLanguageOptionBuilders() {
        var enOpts = AudioController.buildTranscriptionOptions("en");
        org.junit.jupiter.api.Assertions.assertEquals("en", enOpts.getLanguage());

        var hiOpts = AudioController.buildTranscriptionOptions("hi");
        org.junit.jupiter.api.Assertions.assertEquals("hi", hiOpts.getLanguage());

        var bhoOpts = AudioController.buildTranscriptionOptions("bho");
        org.junit.jupiter.api.Assertions.assertEquals("hi", bhoOpts.getLanguage());
        org.junit.jupiter.api.Assertions.assertTrue(bhoOpts.getPrompt().contains("भोजपुरी"));

        var autoOpts = AudioController.buildTranscriptionOptions("auto");
        org.junit.jupiter.api.Assertions.assertNull(autoOpts.getLanguage());
        org.junit.jupiter.api.Assertions.assertTrue(AudioController.containsArabicOrUrduScript("سلام"));
        org.junit.jupiter.api.Assertions.assertFalse(AudioController.containsArabicOrUrduScript("नमस्ते"));
    }
}
