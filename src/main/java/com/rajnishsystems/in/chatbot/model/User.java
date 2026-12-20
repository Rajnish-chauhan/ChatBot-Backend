package com.rajnishsystems.in.chatbot.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false)
    private String username;

    @Column(unique = true)
    private String email;

    @Column(nullable = false)
    @JsonIgnore
    private String password;

    @Column(nullable = false)
    private boolean passwordSet = false;

    @Column(nullable = false)
    private boolean isGuest = false;

    @Column(columnDefinition = "TEXT")
    private String profilePic;

    // Permanent database-level default 0 (never throws null constraint errors)
    @Column(name = "tokens_used", columnDefinition = "bigint default 0")
    private Long tokensUsed = 0L;

    // Permanent database-level default 0 (never throws null constraint errors)
    @Column(name = "api_calls_count", columnDefinition = "bigint default 0")
    private Long apiCallsCount = 0L;

    @Column(name = "token_version", columnDefinition = "bigint default 0")
    private Long tokenVersion = 0L;

    @OneToMany(mappedBy = "user", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<ChatSession> sessions = new ArrayList<>();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public boolean isPasswordSet() { return passwordSet; }
    public void setPasswordSet(boolean passwordSet) { this.passwordSet = passwordSet; }

    public boolean isGuest() { return isGuest; }
    public void setGuest(boolean guest) { isGuest = guest; }

    public String getProfilePic() { return profilePic; }
    public void setProfilePic(String profilePic) { this.profilePic = profilePic; }

    // Safe getters: Always guarantees a numeric value, never null
    public Long getTokensUsed() {
        return tokensUsed != null ? tokensUsed : 0L;
    }

    public void setTokensUsed(Long tokensUsed) {
        this.tokensUsed = tokensUsed;
    }

    public Long getApiCallsCount() {
        return apiCallsCount != null ? apiCallsCount : 0L;
    }

    public void setApiCallsCount(Long apiCallsCount) {
        this.apiCallsCount = apiCallsCount;
    }

    public Long getTokenVersion() {
        return tokenVersion != null ? tokenVersion : 0L;
    }

    public void setTokenVersion(Long tokenVersion) {
        this.tokenVersion = tokenVersion != null ? tokenVersion : 0L;
    }

    public void incrementTokenVersion() {
        this.tokenVersion = getTokenVersion() + 1L;
    }

    public List<ChatSession> getSessions() { return sessions; }
    public void setSessions(List<ChatSession> sessions) { this.sessions = sessions; }
}