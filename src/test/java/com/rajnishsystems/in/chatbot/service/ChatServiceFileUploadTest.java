package com.rajnishsystems.in.chatbot.service;

import com.rajnishsystems.in.chatbot.model.ChatMessage;
import com.rajnishsystems.in.chatbot.model.ChatSession;
import com.rajnishsystems.in.chatbot.repository.ChatMessageRepository;
import com.rajnishsystems.in.chatbot.repository.ChatSessionRepository;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatServiceFileUploadTest {

    @Mock
    private ChatClient.Builder chatClientBuilder;

    @Mock
    private ChatClient chatClient;

    @Mock
    private ChatClient.ChatClientRequestSpec requestSpec;

    @Mock
    private ChatClient.StreamResponseSpec streamResponseSpec;

    @Mock
    private VectorStore vectorStore;

    @Mock
    private ChatSessionRepository sessionRepository;

    @Mock
    private ChatMessageRepository messageRepository;

    @Mock
    private UserRepository userRepository;

    private ChatService chatService;

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        chatService = new ChatService(
                chatClientBuilder,
                vectorStore,
                sessionRepository,
                messageRepository,
                userRepository,
                ""
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("3 attached files under context cap should stream response and persist attachment metadata cleanly")
    void testThreeFilesDoNotDoubleCountAndPersistAttachments() {
        ChatSession session = new ChatSession();
        session.setId(10L);
        session.setTitle("New Chat");
        session.setUsername("rajnish");

        when(sessionRepository.findById(10L)).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(ChatSession.class))).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepository.findBySessionIdOrderByIdAsc(10L)).thenReturn(List.of());
        when(messageRepository.save(any(ChatMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.messages(anyList())).thenReturn(requestSpec);
        when(requestSpec.user(any(java.util.function.Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);
        when(streamResponseSpec.content()).thenReturn(Flux.just("1. **First file:** Summary."));

        // ~900 tokens each (~2,700 total) - previously double-counted above 5,000 and rejected without reply
        String mediumBody = "Java Spring Boot notes. ".repeat(150);
        List<MultipartFile> files = List.of(
                new MockMultipartFile("files", "notes1.txt", "text/plain", mediumBody.getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("files", "notes2.txt", "text/plain", mediumBody.getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("files", "notes3.txt", "text/plain", mediumBody.getBytes(StandardCharsets.UTF_8))
        );

        List<String> chunks = chatService.processAndStreamMessage(10L, "what is this", files, "rajnish")
                .collectList()
                .block();

        assertNotNull(chunks);
        assertEquals(List.of("1. **First file:** Summary."), chunks);

        ArgumentCaptor<ChatMessage> msgCaptor = ArgumentCaptor.forClass(ChatMessage.class);
        verify(messageRepository, atLeastOnce()).save(msgCaptor.capture());

        ChatMessage savedUserMsg = msgCaptor.getAllValues().stream()
                .filter(m -> "USER".equals(m.getSender()))
                .findFirst()
                .orElseThrow();

        assertEquals("what is this", savedUserMsg.getText());
        assertFalse(savedUserMsg.getText().contains("[Attached"));
        assertEquals(3, savedUserMsg.getAttachments().size());
        assertEquals("notes1.txt", savedUserMsg.getAttachments().get(0).get("name"));
        assertEquals("notes2.txt", savedUserMsg.getAttachments().get(1).get("name"));
        assertEquals("notes3.txt", savedUserMsg.getAttachments().get(2).get("name"));
        verify(requestSpec).user(any(java.util.function.Consumer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Should strip path traversal and braces from uploaded filenames")
    void testSanitizesUntrustedAttachmentFilenames() {
        ChatSession session = new ChatSession();
        session.setId(11L);
        session.setTitle("New Chat");
        session.setUsername("rajnish");

        when(sessionRepository.findById(11L)).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(ChatSession.class))).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepository.findBySessionIdOrderByIdAsc(11L)).thenReturn(List.of());
        when(messageRepository.save(any(ChatMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.messages(anyList())).thenReturn(requestSpec);
        when(requestSpec.user(any(java.util.function.Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamResponseSpec);
        when(streamResponseSpec.content()).thenReturn(Flux.just("Checked."));

        List<MultipartFile> files = List.of(
                new MockMultipartFile("files", "../../etc/{passwd}.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8))
        );

        chatService.processAndStreamMessage(11L, "check", files, "rajnish").collectList().block();

        ArgumentCaptor<ChatMessage> msgCaptor = ArgumentCaptor.forClass(ChatMessage.class);
        verify(messageRepository, atLeastOnce()).save(msgCaptor.capture());

        ChatMessage savedUserMsg = msgCaptor.getAllValues().stream()
                .filter(m -> "USER".equals(m.getSender()))
                .findFirst()
                .orElseThrow();

        assertEquals("passwd.txt", savedUserMsg.getAttachments().get(0).get("name"));
    }

    @Test
    @DisplayName("Prompt template enforces Hindi, Bhojpuri, and English language matching without {query} in system prompt")
    void testPromptTemplateLanguageRulesAndSeparation() throws Exception {
        String templateText = new org.springframework.core.io.ClassPathResource("prompts/promptTemplate.st")
                .getContentAsString(StandardCharsets.UTF_8);

        assertTrue(templateText.contains("Default Language is English"));
        assertTrue(templateText.contains("Hindi"));
        assertTrue(templateText.contains("Bhojpuri"));
        assertTrue(templateText.contains("English"));
        assertTrue(templateText.contains("{context}"));
        assertFalse(templateText.contains("{query}"), "User query must stay in user role, not system prompt");
    }
}
