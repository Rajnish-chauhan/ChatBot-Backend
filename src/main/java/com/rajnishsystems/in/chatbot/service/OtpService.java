package com.rajnishsystems.in.chatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class OtpService {

    private static final Logger log = LoggerFactory.getLogger(OtpService.class);
    private static final long OTP_VALIDITY_SECONDS = 600; // 10 minutes
    private static final int MAX_VERIFY_ATTEMPTS = 5;
    private static final String REDIS_KEY_PREFIX = "otp:";

    public enum OtpPurpose {
        REGISTER(""),
        LOGIN("login:"),
        RESET_PASSWORD("reset:");

        private final String keyPrefix;

        OtpPurpose(String keyPrefix) {
            this.keyPrefix = keyPrefix;
        }

        String storageKey(String cleanEmail) {
            return keyPrefix.isEmpty() ? cleanEmail : keyPrefix + cleanEmail;
        }

        String redisKey(String cleanEmail) {
            return REDIS_KEY_PREFIX + storageKey(cleanEmail);
        }
    }

    private final JavaMailSender mailSender;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, OtpData> otpStorage = new ConcurrentHashMap<>();
    private final SecureRandom secureRandom = new SecureRandom();

    private record OtpData(String otp, Instant expiresAt, int failedAttempts) {}
    private record RedisOtpRecord(String otpHash, long expiresAtEpochMs, int failedAttempts) {}

    public OtpService(JavaMailSender mailSender) {
        this(mailSender, (StringRedisTemplate) null);
    }

    @Autowired
    public OtpService(JavaMailSender mailSender, ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(mailSender, redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null);
    }

    public OtpService(JavaMailSender mailSender, StringRedisTemplate redisTemplate) {
        this.mailSender = mailSender;
        this.redisTemplate = redisTemplate;
    }

    public void sendOtp(String email) {
        sendOtpEmail(
                OtpPurpose.REGISTER,
                email,
                "Your ChatBot Verification Code",
                "Welcome to ChatBot!\n\nYour 6-digit verification OTP code is: %s\n\nThis code is valid for 10 minutes. Please do not share this code with anyone."
        );
    }

    public void sendPasswordResetOtp(String email) {
        sendOtpEmail(
                OtpPurpose.RESET_PASSWORD,
                email,
                "ChatBot Password Reset Code",
                "Hello,\n\nWe received a request to reset your ChatBot account password.\nYour 6-digit password reset OTP code is: %s\n\nThis code expires in 10 minutes. If you did not request a password reset, you can safely ignore this email."
        );
    }

    public void sendLoginOtp(String email) {
        sendOtpEmail(
                OtpPurpose.LOGIN,
                email,
                "Your ChatBot Sign-In Code",
                "Hello,\n\nUse the following 6-digit verification code to sign in to your ChatBot account:\n\n%s\n\nThis code expires in 10 minutes. If you did not request this sign-in code, you can safely ignore this email."
        );
    }

    private void sendOtpEmail(OtpPurpose purpose, String email, String subject, String bodyTemplate) {
        if (email == null || email.isBlank() || email.contains("\r") || email.contains("\n")) {
            throw new IllegalArgumentException("Invalid email address.");
        }

        Instant now = Instant.now();
        otpStorage.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));

        String cleanEmail = email.toLowerCase().trim();
        String storageKey = purpose.storageKey(cleanEmail);
        String otp = String.format("%06d", secureRandom.nextInt(1_000_000));
        Instant expiresAt = now.plusSeconds(OTP_VALIDITY_SECONDS);
        otpStorage.put(storageKey, new OtpData(otp, expiresAt, 0));
        saveRedisOtp(purpose, cleanEmail, new RedisOtpRecord(hashOtp(purpose, cleanEmail, otp), expiresAt.toEpochMilli(), 0), Duration.ofSeconds(OTP_VALIDITY_SECONDS));

        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setTo(cleanEmail);
            message.setSubject(subject);
            message.setText(String.format(bodyTemplate, otp));
            mailSender.send(message);
            log.info("OTP email sent successfully to: {} (purpose={})", cleanEmail, purpose);
        } catch (Exception e) {
            clearOtp(purpose, cleanEmail);
            log.error("Failed to send OTP email to {}: {}", cleanEmail, e.getMessage());
            throw new RuntimeException("Could not send verification email. Please verify mail configuration.");
        }
    }

    public boolean verifyOtp(String email, String inputOtp) {
        return verifyOtp(OtpPurpose.REGISTER, email, inputOtp);
    }

    public boolean verifyOtp(OtpPurpose purpose, String email, String inputOtp) {
        if (purpose == null || email == null || inputOtp == null || email.isBlank() || inputOtp.isBlank()) {
            return false;
        }

        String cleanEmail = email.toLowerCase().trim();
        String storageKey = purpose.storageKey(cleanEmail);
        String cleanOtp = inputOtp.trim();

        RedisOtpRecord redisRecord = readRedisOtp(purpose, cleanEmail);
        if (redisRecord != null) {
            long nowMs = System.currentTimeMillis();
            if (nowMs > redisRecord.expiresAtEpochMs() || redisRecord.failedAttempts() >= MAX_VERIFY_ATTEMPTS) {
                clearOtp(purpose, cleanEmail);
                return false;
            }
            byte[] expectedHash = redisRecord.otpHash().getBytes(StandardCharsets.UTF_8);
            byte[] providedHash = hashOtp(purpose, cleanEmail, cleanOtp).getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expectedHash, providedHash)) {
                return true;
            }
            int nextAttempts = redisRecord.failedAttempts() + 1;
            if (nextAttempts >= MAX_VERIFY_ATTEMPTS) {
                clearOtp(purpose, cleanEmail);
                log.warn("OTP invalidated after {} failed verification attempts for: {} (purpose={})", nextAttempts, cleanEmail, purpose);
            } else {
                long remainingMs = Math.max(1000L, redisRecord.expiresAtEpochMs() - nowMs);
                saveRedisOtp(purpose, cleanEmail, new RedisOtpRecord(redisRecord.otpHash(), redisRecord.expiresAtEpochMs(), nextAttempts), Duration.ofMillis(remainingMs));
                OtpData local = otpStorage.get(storageKey);
                if (local != null) {
                    otpStorage.put(storageKey, new OtpData(local.otp(), local.expiresAt(), nextAttempts));
                }
            }
            return false;
        }

        OtpData data = otpStorage.get(storageKey);
        if (data == null) {
            return false;
        }

        if (Instant.now().isAfter(data.expiresAt())) {
            otpStorage.remove(storageKey);
            return false;
        }

        if (data.failedAttempts() >= MAX_VERIFY_ATTEMPTS) {
            otpStorage.remove(storageKey);
            return false;
        }

        byte[] expectedBytes = data.otp().getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = cleanOtp.getBytes(StandardCharsets.UTF_8);
        if (MessageDigest.isEqual(expectedBytes, providedBytes)) {
            return true;
        }

        int nextAttempts = data.failedAttempts() + 1;
        if (nextAttempts >= MAX_VERIFY_ATTEMPTS) {
            otpStorage.remove(storageKey);
            log.warn("OTP invalidated after {} failed verification attempts for: {} (purpose={})", nextAttempts, cleanEmail, purpose);
        } else {
            otpStorage.put(storageKey, new OtpData(data.otp(), data.expiresAt(), nextAttempts));
        }
        return false;
    }

    public void clearOtp(String email) {
        clearOtp(OtpPurpose.REGISTER, email);
    }

    public void clearOtp(OtpPurpose purpose, String email) {
        if (purpose == null || email == null) {
            return;
        }
        String cleanEmail = email.toLowerCase().trim();
        otpStorage.remove(purpose.storageKey(cleanEmail));
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(purpose.redisKey(cleanEmail));
            } catch (Exception ex) {
                log.warn("Failed to delete OTP key from Redis for {}: {}", cleanEmail, ex.getMessage());
            }
        }
    }

    private void saveRedisOtp(OtpPurpose purpose, String cleanEmail, RedisOtpRecord record, Duration ttl) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    purpose.redisKey(cleanEmail),
                    objectMapper.writeValueAsString(record),
                    ttl
            );
        } catch (Exception ex) {
            log.warn("Failed to store OTP in Redis (using in-memory fallback): {}", ex.getMessage());
        }
    }

    private RedisOtpRecord readRedisOtp(OtpPurpose purpose, String cleanEmail) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get(purpose.redisKey(cleanEmail));
            if (json != null && !json.isBlank()) {
                return objectMapper.readValue(json, RedisOtpRecord.class);
            }
        } catch (Exception ex) {
            log.warn("Failed to read OTP from Redis (using in-memory fallback): {}", ex.getMessage());
        }
        return null;
    }

    private static String hashOtp(OtpPurpose purpose, String cleanEmail, String otp) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest((purpose.name() + ":" + cleanEmail + ":" + otp).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hashed);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
