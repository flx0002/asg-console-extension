/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import com.asg.console.extension.util.AdminOperatorResolver;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Requires a console session for the ASG extension APIs ({@code /v1/**}) and restricts
 * {@code /system/config} to the keys a signed-out browser needs.
 *
 * <p>The base console guards its own controllers with an AOP aspect ({@code ApiStandardizationAspect}),
 * which does not apply to this module's controllers, so {@code /v1/**} was reachable without any
 * authentication.</p>
 *
 * <p>{@code /system/config} is {@code @AllowAnonymous} in the base console and returns user-config
 * values. It cannot simply be rejected: the login page reads {@code system.initialized} to decide
 * whether to redirect to {@code /init}, and it also renders {@code login.prompt}. Unauthenticated
 * callers therefore receive only those pre-login keys; authenticated callers get the full map
 * through the normal controller. If the config service cannot be reached, the request is passed
 * through unchanged rather than risking a broken login page.</p>
 *
 * <p>Machine callers are kept working:</p>
 * <ul>
 *   <li>{@code POST /v1/ai-shadow/detect-events} and {@code GET /v1/ai-shadow/dns-policy} verify
 *       {@code X-Collector-Token} inside the controller, so they are exempt here.</li>
 *   <li>{@code GET /v1/ai-shadow/detect-mode} 由旁路采集器无会话轮询；
 *       携带的 {@code X-Collector-Token} 与配置的 collector token 一致时放行。</li>
 *   <li>{@code /v1/config-version/backup/export} accepts {@code Authorization: Bearer <token>} when
 *       {@code asg.console.export-token} is configured (used by the offline upgrade script).</li>
 * </ul>
 */
@Component
public class SessionAuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(SessionAuthInterceptor.class);

    private static final String LOGIN_REQUIRED_BODY = "{\"success\":false,\"message\":\"Login required.\"}";

    /** Endpoints that authenticate themselves with the collector token. */
    private static final Set<String> TOKEN_PROTECTED_ENDPOINTS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList("POST /v1/ai-shadow/detect-events",
            "GET /v1/ai-shadow/dns-policy",
            // The bypass collector polls this every 30s without any credential (policy.go),
            // so a session requirement here would silently stop capture.
            "GET /v1/ai-shadow/capture/config")));

    /** 旁路采集器每 30 秒无会话轮询一次该接口（policy.go fetchMode）。 */
    private static final String DETECT_MODE_ENDPOINT = "GET /v1/ai-shadow/detect-mode";

    private static final String CONFIG_ENDPOINT = "/system/config";
    private static final String EXPORT_ENDPOINT = "/v1/config-version/backup/export";

    private static final String CONFIG_SERVICE_CLASS = "com.alibaba.higress.console.service.ConfigService";
    /** Boolean key the login page reads to decide between the login form and {@code /init}. */
    private static final String INITIALIZED_KEY = "system.initialized";
    /** String keys read before a session exists: login page prompt and the post-login landing target. */
    private static final String[] PRE_LOGIN_STRING_KEYS = {"login.prompt", "index.redirect-target"};

    private static final String BEARER_PREFIX = "Bearer ";

    private final ApplicationContext applicationContext;
    private final CollectorTokenVerifier collectorTokenVerifier;

    @Value("${asg.console.export-token:}")
    private String exportToken;

    public SessionAuthInterceptor(ApplicationContext applicationContext,
        CollectorTokenVerifier collectorTokenVerifier) {
        this.applicationContext = applicationContext;
        this.collectorTokenVerifier = collectorTokenVerifier;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
        throws IOException {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }

        String path = pathOf(request);
        if (TOKEN_PROTECTED_ENDPOINTS.contains(request.getMethod() + " " + path)) {
            return true;
        }
        if (AdminOperatorResolver.isAuthenticated(request)) {
            return true;
        }
        if (DETECT_MODE_ENDPOINT.equals(request.getMethod() + " " + path)
            && collectorTokenVerifier.isValid(request.getHeader("X-Collector-Token"))) {
            return true;
        }
        if (EXPORT_ENDPOINT.equals(path) && bearerMatches(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            return true;
        }
        if (CONFIG_ENDPOINT.equals(path) && HttpMethod.GET.matches(request.getMethod())) {
            // Sanitized answer keeps the login page working; on failure fall through instead of breaking it.
            return !writePreLoginConfig(response);
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, LOGIN_REQUIRED_BODY);
        return false;
    }

    /** Request path without the context path, so the matchers stay independent of the deployment root. */
    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (uri == null) {
            return "";
        }
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private boolean bearerMatches(String authorizationHeader) {
        if (exportToken == null || exportToken.isEmpty()
            || authorizationHeader == null || !authorizationHeader.startsWith(BEARER_PREFIX)) {
            return false;
        }
        byte[] expected = exportToken.getBytes(StandardCharsets.UTF_8);
        byte[] provided = authorizationHeader.substring(BEARER_PREFIX.length()).trim()
            .getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, provided);
    }

    /**
     * Writes the anonymous subset of {@code /system/config}.
     *
     * @return {@code true} when the response was written; {@code false} when the config service is
     *     unavailable, in which case the caller must let the request through.
     */
    private boolean writePreLoginConfig(HttpServletResponse response) throws IOException {
        Object configService = configServiceBean();
        if (configService == null) {
            log.warn("ConfigService unavailable; /system/config is passed through unauthenticated");
            return false;
        }
        try {
            Class<?> serviceClass = configService.getClass();
            Method getBoolean = serviceClass.getMethod("getBoolean", String.class);
            Method getString = serviceClass.getMethod("getString", String.class);

            StringBuilder json = new StringBuilder("{\"success\":true,\"message\":null,\"data\":{");
            json.append('"').append(INITIALIZED_KEY).append("\":")
                .append(Boolean.TRUE.equals(getBoolean.invoke(configService, INITIALIZED_KEY)));
            for (String key : PRE_LOGIN_STRING_KEYS) {
                Object value = getString.invoke(configService, key);
                json.append(",\"").append(key).append("\":\"")
                    .append(escapeJson(value == null ? "" : value.toString())).append('"');
            }
            json.append("}}");
            writeJson(response, HttpServletResponse.SC_OK, json.toString());
            return true;
        } catch (Exception e) {
            log.warn("Failed to build the pre-login config subset; passing /system/config through", e);
            return false;
        }
    }

    private Object configServiceBean() {
        try {
            return applicationContext.getBean(Class.forName(CONFIG_SERVICE_CLASS));
        } catch (Exception e) {
            log.debug("ConfigService bean not available", e);
            return null;
        }
    }

    private static void writeJson(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(body);
    }

    private static String escapeJson(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }
}
