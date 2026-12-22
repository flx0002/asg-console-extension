/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import java.util.Collections;
import java.util.UUID;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import com.alibaba.fastjson.JSONObject;
import com.asg.console.extension.service.AuditChainService;
import com.asg.console.extension.util.AdminOperatorResolver;

/**
 * Fallback audit for every console write operation and export action.
 *
 * <p>Registering one interceptor instead of editing each controller keeps new endpoints covered
 * automatically. Endpoints that already write a richer, business-specific audit entry
 * (AiShadowServiceImpl / AiShadowCaptureConfigServiceImpl) call {@link #markWritten()} so this
 * interceptor skips them and the same operation is not recorded twice.</p>
 *
 * <p>Request bodies are intentionally not captured: reading the stream here would require a
 * wrapping filter. The audited tuple is method + path + status + client ip + operator, and
 * business parameters stay in the existing fine-grained entries.</p>
 */
public class AdminOperationAuditInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AdminOperationAuditInterceptor.class);
    private static final String WRITTEN_ATTR = "asg.adminAuditWritten";
    private static final String OPERATOR_ATTR = "asg.adminAuditOperator";
    private static final String ADMIN_SESSION = "admin_ops";
    private static final String RECORD_TYPE = "admin_operation";
    private static final String OPERATOR_CONSOLE = "console";
    /** High-frequency data-plane batch upload; auditing it would flood the table. */
    private static final String DATA_PLANE_REPORT_PATH = "/v1/ai-shadow/detect-events";
    /** Detail prepared by ConfigBackupService for config-version operations. */
    private static final String CONFIG_BACKUP_DETAIL_ATTR = "asg.configBackupDetail";
    /** True while snapshot restore / backup import replays controller methods. */
    private static final ThreadLocal<Boolean> RESTORING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final AuditChainService auditChainService;

    public AdminOperationAuditInterceptor(AuditChainService auditChainService) {
        this.auditChainService = auditChainService;
    }

    /** Mark the current request as already audited. No-op outside a web request (scheduled jobs). */
    public static void markWritten() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.setAttribute(WRITTEN_ATTR, Boolean.TRUE, RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** Mark the current thread as replaying a backup restore; business audits are suppressed. */
    public static void beginRestore() {
        RESTORING.set(Boolean.TRUE);
    }

    public static void endRestore() {
        RESTORING.remove();
    }

    public static boolean isRestoring() {
        return Boolean.TRUE.equals(RESTORING.get());
    }

    /** Attach a user-readable detail for the current config-version request. */
    public static void setConfigBackupDetail(String detail) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null && detail != null) {
            attrs.setAttribute(CONFIG_BACKUP_DETAIL_ATTR, detail, RequestAttributes.SCOPE_REQUEST);
        }
    }

    /**
     * Cache the operator identity while the security context is still live. The container
     * clears it before {@code afterCompletion} on some auth setups, so resolve once here.
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getRequestURI();
        // Data-plane batch upload is high-frequency and never audited; skip the identity lookup.
        if (path != null && path.startsWith(DATA_PLANE_REPORT_PATH)) {
            return true;
        }
        request.setAttribute(OPERATOR_ATTR, resolveOperator(request));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
        Object handler, Exception ex) {
        if (!(handler instanceof HandlerMethod) || isWritten(request)) {
            return;
        }
        String method = request.getMethod();
        String path = request.getRequestURI();
        boolean write = "POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method);
        boolean export = "GET".equals(method) && path.contains("/export");
        if ((!write && !export) || !path.startsWith("/v1/") || path.startsWith(DATA_PLANE_REPORT_PATH)) {
            return;
        }
        try {
            long timestampMs = System.currentTimeMillis();
            String eventId = timestampMs + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            String operator = operatorOf(request);
            JSONObject entry = new JSONObject();
            entry.put("event_id", eventId);
            entry.put("timestamp_ms", timestampMs);
            entry.put("session_id", ADMIN_SESSION);
            entry.put("record_types", Collections.singletonList(RECORD_TYPE));
            entry.put("blocked", false);
            entry.put("identity_trusted", true);
            entry.put("user_id", operator);
            entry.put("user_name", operator);
            entry.put("action", method + " " + path);
            entry.put("source", "admin_http");
            entry.put("http_method", method);
            entry.put("http_path", path);
            entry.put("http_status", response.getStatus());
            // Only a compact front-end summary is captured for plugin config saves.
            // The request body itself is still never read (no wrapping filter).
            String auditSummary = request.getHeader("X-Asg-Audit-Summary");
            String detail = null;
            Object prepared = request.getAttribute(CONFIG_BACKUP_DETAIL_ATTR);
            if (prepared instanceof String && !((String) prepared).isEmpty()) {
                detail = (String) prepared;
            }
            if ((detail == null || detail.isEmpty()) && auditSummary != null && !auditSummary.isEmpty()) {
                try {
                    detail = java.net.URLDecoder.decode(auditSummary, "UTF-8");
                } catch (Exception e) {
                    log.debug("Failed to decode audit summary header", e);
                }
            }
            if (detail == null || detail.isEmpty()) {
                // No front-end summary (other pages / new endpoints): derive one from
                // METHOD + path so every web operation gets a change summary.
                detail = deriveFallbackDetail(method, path);
            }
            if (detail != null && !detail.isEmpty()) {
                entry.put("detail", detail.length() > 200 ? detail.substring(0, 200) : detail);
            }
            // Trust X-Real-IP only when the socket peer is a trusted edge proxy (see
            // AdminOperatorResolver.resolveClientIp); the edge overwrites it with
            // $remote_addr so caller-supplied values cannot spoof. Keep raw XFF for forensics.
            entry.put("client_ip", AdminOperatorResolver.resolveClientIp(request));
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isEmpty()) {
                entry.put("forwarded_for", forwarded);
            }
            if (request.getQueryString() != null) {
                entry.put("query_string", request.getQueryString());
            }
            if (ex != null) {
                entry.put("error", ex.getClass().getSimpleName());
            }
            auditChainService.writeAuditLog(entry.toJSONString(), eventId, ADMIN_SESSION,
                timestampMs, operator, true, null);
        } catch (Exception e) {
            // Auditing must never break the business request (same contract as writeAdminAudit).
            log.error("Failed to write fallback admin audit for {} {}", method, path, e);
        }
    }

    private static String operatorOf(HttpServletRequest request) {
        Object cached = request.getAttribute(OPERATOR_ATTR);
        if (cached instanceof String && !((String) cached).isEmpty()) {
            return (String) cached;
        }
        return AdminOperatorResolver.resolve(request);
    }

    /** Plugin instance name -> user-facing label (same wording as the console menu). */
    private static String pluginLabel(String pluginName) {
        if (pluginName == null) {
            return "";
        }
        switch (pluginName) {
            case "ai-prompt-guard":
                return "提示注入防护";
            case "ai-pii-guard":
                return "个人信息保护";
            case "asg-data-masking":
                return "数据脱敏防护";
            case "waf":
                return "WAF";
            case "ai-waf":
                return "WAF防护";
            case "ai-security-guard":
                return "合规防护";
            case "request-block":
                return "请求拦截";
            case "ai-agent-guard":
                return "AI智能体防护";
            default:
                return pluginName;
        }
    }

    /**
     * Best-effort user-readable change summary derived from METHOD + path, used when the
     * front-end did not send X-Asg-Audit-Summary. Covers every /v1/ write (and audited
     * export) so the detail column is never empty for console operations.
     */
    private static String deriveFallbackDetail(String method, String path) {
        if (path == null) {
            return null;
        }
        if (path.contains("/export") && !path.startsWith("/v1/config-version/")) {
            return "导出审计数据";
        }
        String[] segments = path.split("/");
        // /v1/global/plugin-instances/{plugin}
        if (segments.length >= 5 && "global".equals(segments[2]) && "plugin-instances".equals(segments[3])) {
            String label = pluginLabel(segments[4]);
            return "DELETE".equals(method) ? "删除防护插件实例" + label : "保存" + label + "防护配置";
        }
        // /v1/routes/{route}/plugin-instances/{plugin}
        if (segments.length >= 6 && "routes".equals(segments[2]) && "plugin-instances".equals(segments[4])) {
            String route = segments[3];
            String label = pluginLabel(segments[5]);
            return "DELETE".equals(method) ? "从路由 " + route + " 移除" + label : "在路由 " + route + " 上保存" + label + "配置";
        }
        // /v1/wasm-plugins/{name}/route-scopes
        if (segments.length >= 5 && "wasm-plugins".equals(segments[2]) && "route-scopes".equals(segments[4])) {
            return "DELETE".equals(method) ? "移除防护插件作用路由" : "保存防护插件作用路由";
        }
        // /v1/compliance-kb/*
        if (segments.length >= 4 && "compliance-kb".equals(segments[2])) {
            String op = segments[3];
            if ("rollback".equals(op) && segments.length >= 5) {
                return "回滚合规词库至版本 " + segments[4];
            }
            if ("import".equals(op)) {
                return "离线导入合规词库";
            }
            if ("online-update".equals(op)) {
                return "在线更新合规词库";
            }
            if ("sync-gateway".equals(op)) {
                return "同步合规词库到网关";
            }
            return "维护合规词库";
        }
        // /v1/config-version/*
        if (segments.length >= 4 && "config-version".equals(segments[2])) {
            if (path.contains("/backup/export")) {
                return "导出整机配置备份";
            }
            if (path.contains("/backup/import")) {
                return "导入整机配置备份";
            }
            if (path.contains("/restore")) {
                return "恢复整机配置快照";
            }
            return "创建整机配置快照";
        }
        // /v1/ai-shadow/*  (business self-report normally covers these; keep a fallback)
        if (segments.length >= 4 && "ai-shadow".equals(segments[2])) {
            String op = segments[3];
            if ("enabled".equals(op)) {
                return "切换影子AI 总开关";
            }
            if ("mode".equals(op)) {
                return "切换管控模式";
            }
            if ("dns-policy".equals(op)) {
                return "更新授权域名策略";
            }
            if ("capture-config".equals(op)) {
                return "更新采集配置";
            }
            return "调整影子AI 配置";
        }
        // /v1/audit-chain/logs/session/{id}
        if (segments.length >= 6 && "audit-chain".equals(segments[2]) && "logs".equals(segments[3])) {
            return "删除审计记录";
        }
        String verb;
        if ("DELETE".equals(method)) {
            verb = "删除";
        } else if ("POST".equals(method)) {
            verb = "创建";
        } else {
            verb = "更新";
        }
        return verb + "配置";
    }

    private static boolean isWritten(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(WRITTEN_ATTR));
    }

    /**
     * Operator identity via {@link AdminOperatorResolver}: session cookie (front-end login),
     * Basic auth (curl / API), then {@code console} as last resort.
     */
    private static String resolveOperator(HttpServletRequest request) {
        return AdminOperatorResolver.resolve(request);
    }

}
