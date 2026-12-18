package com.xiangli.modules.ai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiErrorCodesTest {

    @Test
    void maps_deepseek_http_status_to_layered_codes() {
        assertEquals("HTTP_400", AiErrorCodes.codeForStatus(400));
        assertEquals("HTTP_401", AiErrorCodes.codeForStatus(401));
        assertEquals("HTTP_402", AiErrorCodes.codeForStatus(402));
        assertEquals("HTTP_422", AiErrorCodes.codeForStatus(422));
        assertEquals("HTTP_429", AiErrorCodes.codeForStatus(429));
        assertEquals("HTTP_5XX", AiErrorCodes.codeForStatus(500));
        assertEquals("HTTP_5XX", AiErrorCodes.codeForStatus(503));
        assertEquals("HTTP_5XX", AiErrorCodes.codeForStatus(504));
    }

    @Test
    void retryable_and_configuration_layers() {
        assertFalse(AiErrorCodes.isRetryable("HTTP_400"));
        assertFalse(AiErrorCodes.isRetryable("HTTP_401"));
        assertFalse(AiErrorCodes.isRetryable("HTTP_402"));
        assertFalse(AiErrorCodes.isRetryable("HTTP_422"));
        assertTrue(AiErrorCodes.isRetryable("HTTP_429"));
        assertTrue(AiErrorCodes.isRetryable("HTTP_5XX"));
        assertTrue(AiErrorCodes.isRetryable("HTTP_408"));
        assertTrue(AiErrorCodes.isConfigurationOrRequest("HTTP_422"));
        assertFalse(AiErrorCodes.isConfigurationOrRequest("HTTP_429"));
    }

    @Test
    void extracts_status_from_exception_chain() {
        ResponseStatusException exception = new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "limited");
        assertEquals(429, AiErrorCodes.statusOf(exception));
        assertEquals(503, AiErrorCodes.statusOf(new RuntimeException(new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE))));
    }

    @Test
    void extracts_status_from_spring_ai_retry_wrappers_and_timeouts() {
        assertEquals(401, AiErrorCodes.statusOf(new NonTransientAiException("HTTP 401 - Authentication Fails")));
        assertEquals(503, AiErrorCodes.statusOf(new TransientAiException("HTTP 503 - Server Overloaded")));
        assertEquals(422, AiErrorCodes.statusOf(new RuntimeException(
                new NonTransientAiException("HTTP 422 - Invalid Parameters"))));
        assertEquals(408, AiErrorCodes.statusOf(new ResourceAccessException("I/O error")));
    }
}
