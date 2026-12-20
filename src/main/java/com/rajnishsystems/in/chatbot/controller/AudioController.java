package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.audio.transcription.AudioTranscriptionPrompt;
import org.springframework.ai.audio.transcription.AudioTranscriptionResponse;
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel;
import org.springframework.ai.openai.OpenAiAudioTranscriptionOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/chat")
public class AudioController {

    private static final Logger log = LoggerFactory.getLogger(AudioController.class);
    private static final long MAX_AUDIO_BYTES = 20L * 1024L * 1024L;
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            "flac", "m4a", "mp3", "mp4", "mpeg", "mpga", "oga", "ogg", "wav", "webm"
    );

    private final ObjectProvider<OpenAiAudioTranscriptionModel> transcriptionModelProvider;
    private final UserRepository userRepository;

    public AudioController(ObjectProvider<OpenAiAudioTranscriptionModel> transcriptionModelProvider,
                           UserRepository userRepository) {
        this.transcriptionModelProvider = transcriptionModelProvider;
        this.userRepository = userRepository;
    }

    @PostMapping(value = "/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, String>> transcribeAudio(
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "language", required = false) String language) {
        if (userDetails == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication token required");
        }
        userRepository.findByUsername(userDetails.getUsername())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found"));

        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "No audio data received."));
        }
        if (file.getSize() > MAX_AUDIO_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("message", "Audio recording exceeds the 20 MB limit."));
        }

        OpenAiAudioTranscriptionModel transcriptionModel = transcriptionModelProvider.getIfAvailable();
        if (transcriptionModel == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Audio transcription service is not configured."));
        }

        try {
            byte[] audioBytes = file.getBytes();
            String safeFilename = resolveAudioFilename(file.getOriginalFilename(), file.getContentType());
            String normalizedLang = normalizeVoiceLanguage(language);

            Resource audioResource = new ByteArrayResource(audioBytes) {
                @Override
                public String getFilename() {
                    return safeFilename;
                }
            };

            OpenAiAudioTranscriptionOptions options = buildTranscriptionOptions(normalizedLang);
            AudioTranscriptionResponse response = transcriptionModel.call(
                    new AudioTranscriptionPrompt(audioResource, options)
            );

            String text = extractText(response);

            // Guard against Whisper misclassifying Indian English / Hindi audio as Perso-Arabic Urdu script
            if (!text.isBlank() && containsArabicOrUrduScript(text)) {
                String fallbackLang = ("hi".equals(normalizedLang) || "bho".equals(normalizedLang)) ? normalizedLang : "en";
                log.info("Detected Urdu/Arabic script in Whisper output (mode={}); retrying transcription cleanly with {}", normalizedLang, fallbackLang);
                AudioTranscriptionResponse retryResponse = transcriptionModel.call(
                        new AudioTranscriptionPrompt(audioResource, buildTranscriptionOptions(fallbackLang))
                );
                String retryText = extractText(retryResponse);
                if (!retryText.isBlank() && !containsArabicOrUrduScript(retryText)) {
                    text = retryText;
                }
            }

            return ResponseEntity.ok(Map.of("text", text));
        } catch (Exception ex) {
            log.error("Audio transcription failed: ", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("message", "Failed to transcribe audio. Please try again."));
        }
    }

    private static String extractText(AudioTranscriptionResponse response) {
        return (response != null && response.getResult() != null && response.getResult().getOutput() != null)
                ? response.getResult().getOutput().trim()
                : "";
    }

    static String normalizeVoiceLanguage(String rawLanguage) {
        if (rawLanguage == null || rawLanguage.isBlank()) {
            return "auto";
        }
        String lower = rawLanguage.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("en")) {
            return "en";
        }
        if (lower.startsWith("hi")) {
            return "hi";
        }
        if ("bho".equals(lower) || lower.startsWith("bho")) {
            return "bho";
        }
        return "auto";
    }

    static OpenAiAudioTranscriptionOptions buildTranscriptionOptions(String normalizedLang) {
        OpenAiAudioTranscriptionOptions.Builder builder = OpenAiAudioTranscriptionOptions.builder()
                .model("whisper-1")
                .temperature(0.0f);

        switch (normalizedLang) {
            case "en" -> builder
                    .language("en")
                    .prompt("Transcribe spoken English clearly in standard Latin script. Do not use Urdu or Arabic script.");
            case "hi" -> builder
                    .language("hi")
                    .prompt("नमस्ते, कृपया इस हिंदी बातचीत को शुद्ध देवनागरी लिपि में लिखें। Keep technical English terms accurate. उर्दू या अरबी लिपि का उपयोग न करें।");
            case "bho" -> builder
                    .language("hi")
                    .prompt("रउआ कइसन बानी? का हाल बा? हम ठीक बानी। ई भोजपुरी बातचीत देवनागरी लिपि में लिखल जाव। Do not use Urdu script.");
            default -> builder
                    .prompt("Supported languages: English, Hindi (देवनागरी), Bhojpuri (देवनागरी). Examples: Hello, how are you today? नमस्ते, आप कैसे हैं? का हाल बा, रउआ कइसन बानी? Transcribe English in Latin letters and Hindi or Bhojpuri in Devanagari script. Never use Urdu or Arabic script.");
        }
        return builder.build();
    }

    static boolean containsArabicOrUrduScript(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch >= '\u0600' && ch <= '\u06FF')
                    || (ch >= '\u0750' && ch <= '\u077F')
                    || (ch >= '\u08A0' && ch <= '\u08FF')
                    || (ch >= '\uFB50' && ch <= '\uFDFF')
                    || (ch >= '\uFE70' && ch <= '\uFEFF')) {
                return true;
            }
        }
        return false;
    }

    private String resolveAudioFilename(String originalFilename, String contentType) {
        if (originalFilename != null && !originalFilename.isBlank()) {
            int dotIdx = originalFilename.lastIndexOf('.');
            if (dotIdx >= 0 && dotIdx < originalFilename.length() - 1) {
                String ext = originalFilename.substring(dotIdx + 1).toLowerCase(Locale.ROOT);
                if (SUPPORTED_EXTENSIONS.contains(ext)) {
                    return "voice." + ext;
                }
            }
        }
        if (contentType != null && !contentType.isBlank()) {
            String baseMime = contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
            if (baseMime.contains("ogg")) return "voice.ogg";
            if (baseMime.contains("mp4") || baseMime.contains("m4a")) return "voice.mp4";
            if (baseMime.contains("wav")) return "voice.wav";
            if (baseMime.contains("mpeg") || baseMime.contains("mp3")) return "voice.mp3";
            if (baseMime.contains("flac")) return "voice.flac";
        }
        return "voice.webm";
    }
}
