package com.rajnishsystems.in.chatbot.controller;

import com.rajnishsystems.in.chatbot.service.IngestionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class PolicyControllerTest {

    @Mock
    private IngestionService ingestionService;

    @Test
    @DisplayName("GET /api/rag/load-pdf - Should deny access when admin key is missing or not configured")
    void testLoadPdfDeniedWithoutAdminKey() throws Exception {
        PolicyController unconfiguredController = new PolicyController(ingestionService, "");
        MockMvc unconfiguredMvc = MockMvcBuilders.standaloneSetup(unconfiguredController).build();

        unconfiguredMvc.perform(get("/api/rag/load-pdf"))
                .andExpect(status().isForbidden());

        PolicyController configuredController = new PolicyController(ingestionService, "secret-admin-key");
        MockMvc configuredMvc = MockMvcBuilders.standaloneSetup(configuredController).build();

        configuredMvc.perform(get("/api/rag/load-pdf").header("X-Admin-Key", "wrong-key"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(ingestionService);
    }
}
