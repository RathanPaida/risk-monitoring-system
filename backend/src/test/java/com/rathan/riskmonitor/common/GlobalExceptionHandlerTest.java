package com.rathan.riskmonitor.common;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalExceptionHandlerTest {

    private GlobalExceptionHandler handler;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
        request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/api/test");
    }

    @Test
    void testHandleNotFound() {
        ResponseEntity<ErrorResponse> response = handler.handleNotFound(new ResourceNotFoundException("Not found"), request);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("Not found", response.getBody().getMessage());
    }

    @Test
    void testHandleConflict() {
        ResponseEntity<ErrorResponse> response = handler.handleConflict(new ConflictException("Conflict"), request);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("Conflict", response.getBody().getMessage());
    }

    @Test
    void testHandleBadRequest() {
        ResponseEntity<ErrorResponse> response = handler.handleBadRequest(new BadRequestException("Bad request"), request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("Bad request", response.getBody().getMessage());
    }

    @Test
    void testHandleAccessDenied() {
        ResponseEntity<ErrorResponse> response = handler.handleAccessDenied(new AccessDeniedException("Forbidden"), request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void testHandleAuthenticationException() {
        ResponseEntity<ErrorResponse> response = handler.handleAuthenticationException(new BadCredentialsException("Bad creds"), request);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    void testHandleGenericException() {
        ResponseEntity<ErrorResponse> response = handler.handleGenericException(
                new RuntimeException("connection to 10.0.3.7:5432 refused"), request);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        // Internal details stay in the logs; the client gets a request id to quote instead
        assertTrue(response.getBody().getMessage().startsWith("An unexpected server error occurred"));
        assertFalse(response.getBody().getMessage().contains("10.0.3.7"));
        assertNotNull(response.getBody().getRequestId());
    }

    @Test
    void testClientErrorsMapToFourHundreds() throws Exception {
        assertEquals(HttpStatus.BAD_REQUEST, handler.handleUnreadableBody(
                new HttpMessageNotReadableException("bad json", new MockHttpInputMessage(new byte[0])), request).getStatusCode());

        MethodArgumentTypeMismatchException mismatch = mock(MethodArgumentTypeMismatchException.class);
        when(mismatch.getName()).thenReturn("status");
        ResponseEntity<ErrorResponse> typeResponse = handler.handleTypeMismatch(mismatch, request);
        assertEquals(HttpStatus.BAD_REQUEST, typeResponse.getStatusCode());
        assertEquals("Invalid value for parameter 'status'", typeResponse.getBody().getMessage());

        assertEquals(HttpStatus.BAD_REQUEST, handler.handleMissingParameter(
                new MissingServletRequestParameterException("alertId", "Long"), request).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, handler.handleNoResource(
                new NoResourceFoundException(HttpMethod.GET, "/nope"), request).getStatusCode());
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, handler.handleMethodNotAllowed(
                new HttpRequestMethodNotSupportedException("DELETE"), request).getStatusCode());
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, handler.handleMediaType(
                new HttpMediaTypeNotSupportedException("text/plain"), request).getStatusCode());

        ResponseEntity<ErrorResponse> conflict = handler.handleDataIntegrity(
                new DataIntegrityViolationException("fk", new RuntimeException("violates foreign key constraint")), request);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertFalse(conflict.getBody().getMessage().contains("foreign key"));
    }

    @Test
    void testHandleValidationErrors() {
        MethodArgumentNotValidException ex = mock(MethodArgumentNotValidException.class);
        BindingResult bindingResult = mock(BindingResult.class);
        when(ex.getBindingResult()).thenReturn(bindingResult);
        when(bindingResult.getFieldErrors()).thenReturn(List.of(new FieldError("obj", "amount", "must not be null")));

        ResponseEntity<ErrorResponse> response = handler.handleValidationErrors(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody().getDetails());
        assertEquals(1, response.getBody().getDetails().size());
    }
}
