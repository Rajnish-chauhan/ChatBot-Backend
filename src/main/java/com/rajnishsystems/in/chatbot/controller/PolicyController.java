package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.service.IngestionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
public class PolicyController {

    private static final Logger log = LoggerFactory.getLogger(PolicyController.class);

    private final IngestionService ingestionService;
    private final String adminKey;

    public PolicyController(IngestionService ingestionService) {
        this(ingestionService, "");
    }

    @Autowired
    public PolicyController(
            IngestionService ingestionService,
            @Value("${app.admin.key:}") String adminKey) {
        this.ingestionService = ingestionService;
        this.adminKey = adminKey != null ? adminKey.trim() : "";
    }

    // Trigger privacy policy PDF ingestion only with a configured admin key
    @GetMapping("/api/rag/load-pdf")
    public ResponseEntity<String> forceLoadPdf(
            @RequestHeader(value = "X-Admin-Key", required = false) String providedKey) {
        if (adminKey.isBlank() || providedKey == null || !MessageDigest.isEqual(
                adminKey.getBytes(StandardCharsets.UTF_8),
                providedKey.trim().getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body("Access denied: admin authorization required.");
        }

        try {
            Resource pdfResource = new ClassPathResource("Chatbot_Privacy_Policy.pdf");
            if (!pdfResource.exists()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body("Error: Chatbot_Privacy_Policy.pdf not found in resources folder.");
            }

            ingestionService.ingestDocument(pdfResource);
            return ResponseEntity.ok("Success! PDF reloaded via Tika into Vector DB.");
        } catch (Exception e) {
            log.error("Error ingesting policy PDF: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("Error reading PDF.");
        }
    }
}
