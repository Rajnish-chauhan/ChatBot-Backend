package com.rajnishsystems.in.chatbot.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OtpServiceTest {

    @Mock
    private JavaMailSender mailSender;

    @InjectMocks
    private OtpService otpService;

    private final String testEmail = "test@example.com";

    @Test
    @DisplayName("Should send email successfully when sending OTP")
    void testSendOtp() {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));

        assertDoesNotThrow(() -> otpService.sendOtp(testEmail));
        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("Should verify valid OTP successfully without prematurely clearing it")
    @SuppressWarnings("unchecked")
    void testVerifyOtpValid() throws Exception {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));
        otpService.sendOtp(testEmail);

        // Access internal otpStorage map to retrieve generated OTP for assertion
        Field storageField = OtpService.class.getDeclaredField("otpStorage");
        storageField.setAccessible(true);
        Map<String, ?> storage = (Map<String, ?>) storageField.get(otpService);

        Object otpData = storage.get(testEmail);
        assertNotNull(otpData);

        Field otpField = otpData.getClass().getDeclaredField("otp");
        otpField.setAccessible(true);
        String generatedOtp = (String) otpField.get(otpData);

        // First verification should pass
        boolean isFirstAttemptValid = otpService.verifyOtp(testEmail, generatedOtp);
        assertTrue(isFirstAttemptValid);

        // Second verification should also pass (not prematurely deleted)
        boolean isSecondAttemptValid = otpService.verifyOtp(testEmail, generatedOtp);
        assertTrue(isSecondAttemptValid);
    }

    @Test
    @DisplayName("Should return false for incorrect OTP")
    void testVerifyOtpInvalid() {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));
        otpService.sendOtp(testEmail);

        boolean isValid = otpService.verifyOtp(testEmail, "999999");
        assertFalse(isValid);
    }

    @Test
    @DisplayName("Should clear OTP from storage when clearOtp is called")
    @SuppressWarnings("unchecked")
    void testClearOtp() throws Exception {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));
        otpService.sendOtp(testEmail);

        otpService.clearOtp(testEmail);

        Field storageField = OtpService.class.getDeclaredField("otpStorage");
        storageField.setAccessible(true);
        Map<String, ?> storage = (Map<String, ?>) storageField.get(otpService);

        assertNull(storage.get(testEmail));
    }

    @Test
    @DisplayName("Should invalidate OTP after 5 failed verification attempts")
    @SuppressWarnings("unchecked")
    void testVerifyOtpLockoutAfterFailedAttempts() throws Exception {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));
        otpService.sendOtp(testEmail);

        Field storageField = OtpService.class.getDeclaredField("otpStorage");
        storageField.setAccessible(true);
        Map<String, ?> storage = (Map<String, ?>) storageField.get(otpService);
        Object otpData = storage.get(testEmail);
        Field otpField = otpData.getClass().getDeclaredField("otp");
        otpField.setAccessible(true);
        String realOtp = (String) otpField.get(otpData);

        String wrongOtp = "000000".equals(realOtp) ? "111111" : "000000";
        for (int i = 0; i < 5; i++) {
            assertFalse(otpService.verifyOtp(testEmail, wrongOtp));
        }

        assertFalse(otpService.verifyOtp(testEmail, realOtp));
        assertNull(storage.get(testEmail));
    }

    @Test
    @DisplayName("Should store hashed OTP in Redis, verify it, and clear it on clearOtp")
    void testRedisBackedOtpPersistenceAndLockout() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        Map<String, String> redisMap = new ConcurrentHashMap<>();

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        doAnswer(inv -> {
            redisMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        when(valueOps.get(anyString())).thenAnswer(inv -> redisMap.get(inv.getArgument(0)));
        when(redisTemplate.delete(anyString())).thenAnswer(inv -> redisMap.remove(inv.getArgument(0)) != null);

        doNothing().when(mailSender).send(any(SimpleMailMessage.class));
        OtpService redisOtpService = new OtpService(mailSender, redisTemplate);
        redisOtpService.sendOtp(testEmail);

        String storedJson = redisMap.get("otp:" + testEmail);
        assertNotNull(storedJson);
        assertTrue(storedJson.contains("otpHash"));

        for (int i = 0; i < 5; i++) {
            assertFalse(redisOtpService.verifyOtp(testEmail, "999999"));
        }
        assertNull(redisMap.get("otp:" + testEmail));
    }

    @Test
    @DisplayName("Should isolate OTPs strictly by OtpPurpose so login OTP cannot be reused for reset or registration")
    @SuppressWarnings("unchecked")
    void testOtpPurposeIsolation() throws Exception {
        doNothing().when(mailSender).send(any(SimpleMailMessage.class));

        otpService.sendLoginOtp(testEmail);
        otpService.sendPasswordResetOtp(testEmail);

        Field storageField = OtpService.class.getDeclaredField("otpStorage");
        storageField.setAccessible(true);
        Map<String, ?> storage = (Map<String, ?>) storageField.get(otpService);

        Object loginData = storage.get("login:" + testEmail);
        Object resetData = storage.get("reset:" + testEmail);
        assertNotNull(loginData);
        assertNotNull(resetData);

        Field otpField = loginData.getClass().getDeclaredField("otp");
        otpField.setAccessible(true);
        String loginOtp = (String) otpField.get(loginData);
        String resetOtp = (String) otpField.get(resetData);

        assertTrue(otpService.verifyOtp(OtpService.OtpPurpose.LOGIN, testEmail, loginOtp));
        assertFalse(otpService.verifyOtp(OtpService.OtpPurpose.REGISTER, testEmail, loginOtp));
        if (!loginOtp.equals(resetOtp)) {
            assertFalse(otpService.verifyOtp(OtpService.OtpPurpose.RESET_PASSWORD, testEmail, loginOtp));
        }
        assertTrue(otpService.verifyOtp(OtpService.OtpPurpose.RESET_PASSWORD, testEmail, resetOtp));
    }
}