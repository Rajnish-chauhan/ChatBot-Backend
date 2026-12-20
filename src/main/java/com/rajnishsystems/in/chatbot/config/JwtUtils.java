package com.rajnishsystems.in.chatbot.config;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.SecureRandom;
import java.util.Date;

@Component
public class JwtUtils {

    private static final Logger log = LoggerFactory.getLogger(JwtUtils.class);
    private static final long DEFAULT_EXPIRATION_MS = 86_400_000L; // 24 hours

    private final Key key;
    private final long jwtExpirationMs;

    public JwtUtils() {
        this("", DEFAULT_EXPIRATION_MS);
    }

    @Autowired
    public JwtUtils(
            @Value("${app.jwt.secret:}") String configuredSecret,
            @Value("${app.jwt.expiration-ms:86400000}") long jwtExpirationMs) {
        this.key = buildSigningKey(configuredSecret);
        this.jwtExpirationMs = jwtExpirationMs > 0 ? jwtExpirationMs : DEFAULT_EXPIRATION_MS;
    }

    private Key buildSigningKey(String configuredSecret) {
        if (configuredSecret != null && configuredSecret.trim().length() >= 32) {
            return Keys.hmacShaKeyFor(configuredSecret.trim().getBytes(StandardCharsets.UTF_8));
        }

        if (configuredSecret != null && !configuredSecret.isBlank()) {
            log.warn("app.jwt.secret is shorter than 32 characters; generating an ephemeral 256-bit key instead.");
        } else {
            log.warn("JWT_SECRET is not configured; generating an ephemeral signing key (sessions will reset on restart).");
        }
        byte[] randomKey = new byte[32];
        new SecureRandom().nextBytes(randomKey);
        return Keys.hmacShaKeyFor(randomKey);
    }

    public String generateToken(UserDetails userDetails) {
        JwtBuilder builder = Jwts.builder()
                .setSubject(userDetails.getUsername())
                .setIssuedAt(new Date())
                .setExpiration(new Date((new Date()).getTime() + jwtExpirationMs));
        if (userDetails instanceof AuthenticatedUserDetails authUser) {
            builder.claim("tv", authUser.getTokenVersion());
            if (authUser.getUserId() != null) {
                builder.claim("uid", authUser.getUserId());
            }
        }
        return builder.signWith(key, SignatureAlgorithm.HS256).compact();
    }

    public Claims parseClaims(String authToken) {
        if (authToken == null || authToken.isBlank()) {
            return null;
        }
        try {
            return Jwts.parserBuilder()
                    .setSigningKey(key)
                    .build()
                    .parseClaimsJws(authToken)
                    .getBody();
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }

    public String getUserNameFromJwtToken(String token) {
        return Jwts.parserBuilder()
                .setSigningKey(key)
                .build()
                .parseClaimsJws(token)
                .getBody()
                .getSubject();
    }

    public boolean validateJwtToken(String authToken) {
        return parseClaims(authToken) != null;
    }
}
