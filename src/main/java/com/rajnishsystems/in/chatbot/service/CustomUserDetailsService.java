package com.rajnishsystems.in.chatbot.service;

import com.rajnishsystems.in.chatbot.config.AuthenticatedUserDetails;
import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

@Service
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    public CustomUserDetailsService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public UserDetails loadUserByUsername(String identifier) throws UsernameNotFoundException {
        String clean = identifier != null ? identifier.trim() : "";
        // Allows login via either unique username OR verified email
        var user = userRepository.findByUsernameOrEmail(clean, clean.toLowerCase())
                .orElseThrow(() -> new UsernameNotFoundException("User not found with identifier: " + identifier));

        return new AuthenticatedUserDetails(user);
    }
}