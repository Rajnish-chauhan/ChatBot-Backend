package com.rajnishsystems.in.chatbot.config;

import com.rajnishsystems.in.chatbot.model.User;
import org.springframework.security.core.GrantedAuthority;

import java.util.Collection;
import java.util.Collections;
import java.util.UUID;

/**
 * Spring Security principal carrying the backing user ID and token version so
 * JWT validation rejects revoked tokens or released-username re-registrations.
 */
public class AuthenticatedUserDetails extends org.springframework.security.core.userdetails.User {

    private final Long userId;
    private final long tokenVersion;

    public AuthenticatedUserDetails(User user) {
        this(
                user.getId(),
                user.getUsername(),
                user.getPassword() != null ? user.getPassword() : UUID.randomUUID().toString(),
                user.getTokenVersion(),
                Collections.emptyList()
        );
    }

    public AuthenticatedUserDetails(
            Long userId,
            String username,
            String password,
            long tokenVersion,
            Collection<? extends GrantedAuthority> authorities) {
        super(username, password, authorities != null ? authorities : Collections.emptyList());
        this.userId = userId;
        this.tokenVersion = tokenVersion;
    }

    public Long getUserId() {
        return userId;
    }

    public long getTokenVersion() {
        return tokenVersion;
    }
}
