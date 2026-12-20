package com.rajnishsystems.in.chatbot.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "chat_messages")
public class ChatMessage {

    private static final ObjectMapper ATTACHMENT_MAPPER = new ObjectMapper();

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "username")
    private String username;

    @Column(nullable = false)
    private String sender;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String text;

    @Column(name = "tokens_used", columnDefinition = "bigint default 0")
    private Long tokensUsed = 0L;

    @Column(name = "created_at")
    private String createdAt = Instant.now().toString();

    @Column(name = "attachments_json", columnDefinition = "TEXT")
    @JsonIgnore
    private String attachmentsJson;

    @Transient
    private List<Map<String, String>> attachments;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "session_id", nullable = false)
    @JsonIgnore
    private ChatSession session;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getSender() {
        return sender;
    }

    public void setSender(String sender) {
        this.sender = sender;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public Long getTokensUsed() {
        return tokensUsed != null ? tokensUsed : 0L;
    }

    public void setTokensUsed(Long tokensUsed) {
        this.tokensUsed = tokensUsed;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public ChatSession getSession() {
        return session;
    }

    public void setSession(ChatSession session) {
        this.session = session;
    }

    @JsonProperty("attachments")
    public List<Map<String, String>> getAttachments() {
        if (this.attachments != null) {
            return this.attachments;
        }
        if (this.attachmentsJson == null || this.attachmentsJson.isBlank()) {
            return Collections.emptyList();
        }
        try {
            this.attachments = ATTACHMENT_MAPPER.readValue(
                    this.attachmentsJson,
                    new TypeReference<List<Map<String, String>>>() {}
            );
            return this.attachments;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    @JsonProperty("attachments")
    public void setAttachments(List<Map<String, String>> attachments) {
        this.attachments = attachments;
        if (attachments == null || attachments.isEmpty()) {
            this.attachmentsJson = null;
            return;
        }
        try {
            this.attachmentsJson = ATTACHMENT_MAPPER.writeValueAsString(attachments);
        } catch (Exception e) {
            this.attachmentsJson = null;
        }
    }
}