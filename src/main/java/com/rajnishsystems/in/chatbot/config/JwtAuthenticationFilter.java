package com.rajnishsystems.in.chatbot.config;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private final JwtUtils jwtUtils;
    private final UserDetailsService userDetailsService;

    // Add @Lazy here to break the circular dependency
    public JwtAuthenticationFilter(JwtUtils jwtUtils, @Lazy UserDetailsService userDetailsService) {
        this.jwtUtils = jwtUtils;
        this.userDetailsService = userDetailsService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        String headerAuth = request.getHeader("Authorization");

        if (headerAuth != null && headerAuth.startsWith("Bearer ")) {
            String jwt = headerAuth.substring(7).trim();

            try {
                Claims claims = jwtUtils.parseClaims(jwt);
                if (claims != null) {
                    String username = claims.getSubject();
                    if (username != null && !username.isBlank()) {
                        UserDetails userDetails = userDetailsService.loadUserByUsername(username);
                        if (isTokenAuthorizedForUser(claims, userDetails)) {
                            UsernamePasswordAuthenticationToken authentication =
                                    new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
                            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                            SecurityContextHolder.getContext().setAuthentication(authentication);
                        } else {
                            log.debug("Rejected revoked or mismatched JWT for user: {}", username);
                            SecurityContextHolder.clearContext();
                        }
                    }
                }
            } catch (UsernameNotFoundException | JwtException | IllegalArgumentException ex) {
                log.debug("Ignoring stale or invalid JWT credentials: {}", ex.getMessage());
                SecurityContextHolder.clearContext();
            }
        }

        filterChain.doFilter(request, response);
    }

    private static boolean isTokenAuthorizedForUser(Claims claims, UserDetails userDetails) {
        if (!(userDetails instanceof AuthenticatedUserDetails authUser)) {
            return true;
        }
        Number uidClaim = claims.get("uid", Number.class);
        if (uidClaim != null && authUser.getUserId() != null && uidClaim.longValue() != authUser.getUserId()) {
            return false;
        }
        Number tvClaim = claims.get("tv", Number.class);
        return tvClaim != null && tvClaim.longValue() == authUser.getTokenVersion();
    }
}
