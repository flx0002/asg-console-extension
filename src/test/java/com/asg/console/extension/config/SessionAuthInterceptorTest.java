/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SessionAuthInterceptorTest {

    private static final String TOKEN = "collector-token-test";
    private static final String LOGIN_REQUIRED_BODY = "{\"success\":false,\"message\":\"Login required.\"}";

    private final SessionAuthInterceptor interceptor =
        new SessionAuthInterceptor(mock(ApplicationContext.class), new CollectorTokenVerifier(TOKEN));

    @Test
    void detectModeWithValidCollectorTokenPasses() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/detect-mode");
        request.addHeader("X-Collector-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
        assertEquals(200, response.getStatus());
    }

    @Test
    void detectModeWithoutCredentialsIsRejectedWithOriginalBody() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/detect-mode");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
        assertEquals(LOGIN_REQUIRED_BODY, response.getContentAsString());
    }

    @Test
    void detectModeWithWrongTokenIsRejected() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/detect-mode");
        request.addHeader("X-Collector-Token", "wrong");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
    }

    @Test
    void detectModePutWithValidTokenStillRequiresLogin() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/v1/ai-shadow/detect-mode");
        request.addHeader("X-Collector-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
    }

    @Test
    void otherPathsWithValidTokenStillRequireLogin() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/events");
        request.addHeader("X-Collector-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
    }

    @Test
    void trailingSlashVariantIsNotWhitelisted() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/detect-mode/");
        request.addHeader("X-Collector-Token", TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(401, response.getStatus());
    }

    @Test
    void tokenProtectedEndpointsStillPassWithoutSession() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/ai-shadow/dns-policy");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, response, new Object()));
    }
}
