/*
 * Copyright (c) 2022-2024 Alibaba Group Holding Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * specific language governing permissions and limitations under the License.
 */
package com.asg.console.extension.service;

import java.io.BufferedReader;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodList;
import lombok.extern.slf4j.Slf4j;

/**
 * Collects audit logs from Higress Gateway pod stdout (ai_log access log format),
 * parses the embedded {@code agent_guard_audit} field, and writes them to Redis
 * via {@link AuditChainService#writeAuditLog}.
 *
 * <p>This service bridges the gap when the Wasm runtime does not support Redis
 * host functions (proxy_redis_init not compiled into Envoy). In that case the
 * ai-agent-guard plugin still writes audit data to Envoy's ai_log (filter state
 * -> access log stdout), and this collector reads those logs and persists them
 * to the Redis audit chain that Console modules read from.</p>
 *
 * <p>Idempotency: a bounded LRU set of seen event_ids is kept in memory to avoid
 * re-writing the same log on every collection cycle.</p>
 */
@Slf4j
public class AuditLogCollectorService {

    private static final String GATEWAY_NAMESPACE = "higress-system";
    private static final String GATEWAY_LABEL_SELECTOR = "app=higress-gateway";
    private static final String GATEWAY_CONTAINER = "higress-gateway";

    /** Number of recent event_ids to remember for dedup. */
    private static final int DEDUP_SET_MAX = 5000;

    private final CoreV1Api coreV1Api;
    private final AuditChainService auditChainService;

    /** Dedup set: event_ids already written in this JVM lifetime. */
    private final Set<String> seenEventIds = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public AuditLogCollectorService(ApiClient apiClient, AuditChainService auditChainService) {
        this.coreV1Api = new CoreV1Api(apiClient);
        this.auditChainService = auditChainService;
    }

    /**
     * Collect audit logs from all gateway pods since the given number of seconds.
     * Returns the number of audit entries successfully written.
     *
     * @param sinceSeconds look back window in seconds (e.g. 120 for last 2 minutes)
     * @return number of audit entries written
     */
    public int collect(int sinceSeconds) {
        int written = 0;
        try {
            V1PodList podList = coreV1Api.listNamespacedPod(GATEWAY_NAMESPACE, null, null, null,
                null, GATEWAY_LABEL_SELECTOR, null, null, null, null, null);
            for (V1Pod pod : podList.getItems()) {
                String podName = pod.getMetadata().getName();
                if (!isRunning(pod)) {
                    continue;
                }
                written += collectFromPod(podName, sinceSeconds);
            }
        } catch (ApiException e) {
            log.error("Failed to list gateway pods: code={} msg={}", e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("Failed to collect audit logs from gateway pods", e);
        }
        if (written > 0) {
            log.info("AuditLogCollector: collected and wrote {} audit entries", written);
        }
        return written;
    }

    private boolean isRunning(V1Pod pod) {
        return pod.getStatus() != null && "Running".equals(pod.getStatus().getPhase());
    }

    private int collectFromPod(String podName, int sinceSeconds) {
        int written = 0;
        try {
            String logText = coreV1Api.readNamespacedPodLog(podName, GATEWAY_NAMESPACE, GATEWAY_CONTAINER,
                Boolean.FALSE, null, null, null, Boolean.FALSE, sinceSeconds, null, Boolean.FALSE);
            if (logText == null || logText.isEmpty()) {
                return 0;
            }
            try (BufferedReader reader = new BufferedReader(
                    new java.io.StringReader(logText))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    try {
                        if (processLogLine(line)) {
                            written++;
                        }
                    } catch (Exception e) {
                        // skip unparseable lines silently
                    }
                }
            }
        } catch (ApiException e) {
            log.warn("Failed to read pod log for {}: code={} msg={}", podName, e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.warn("Failed to read pod log for {}: {}", podName, e.getMessage());
        }
        return written;
    }

    /**
     * Strip the trailing port from a downstream socket address.
     *
     * <p>Envoy renders {@code %DOWNSTREAM_REMOTE_ADDRESS%} as {@code ip:port} (for example
     * {@code 192.168.122.156:39354}), whereas the plugin-side audit record uses the bare
     * address. Both forms must not coexist in the audit store: the source port is chosen
     * per connection, so aggregation by {@code source_ip} would treat one client as many,
     * and {@code BehaviorAnalysisServiceImpl.normalizeIp} discards any value containing
     * both ':' and '.'.
     *
     * <p>Handled forms: {@code 1.2.3.4:80} to {@code 1.2.3.4}; {@code [2001:db8::1]:443}
     * to {@code 2001:db8::1}; bare {@code 2001:db8::1}, {@code unix:///path} and
     * {@code 1.2.3.4} are returned unchanged.
     *
     * @param address raw downstream remote address, may be null
     * @return address without the port, or the input unchanged when it has no port
     */
    static String stripPort(String address) {
        if (address == null) {
            return null;
        }
        String addr = address.trim();
        if (addr.isEmpty()) {
            return addr;
        }
        if (addr.charAt(0) == '[') {
            // "[2001:db8::1]:443" to "2001:db8::1"; keep raw text when unterminated.
            int close = addr.indexOf(']');
            return close > 1 ? addr.substring(1, close) : addr;
        }
        int lastColon = addr.lastIndexOf(':');
        if (lastColon < 0) {
            return addr; // bare IPv4, hostname, or unix:///path
        }
        if (addr.indexOf(':') != lastColon) {
            return addr; // bare IPv6 literal such as 2001:db8::1: nothing to strip
        }
        String host = addr.substring(0, lastColon);
        String port = addr.substring(lastColon + 1);
        if (host.isEmpty() || port.isEmpty()) {
            return addr;
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                return addr; // trailing part is not a port, leave the literal untouched
            }
        }
        return host;
    }

    /** ai_log keys written by security plugins before any downstream filter can aggregate them. */
    private static final String[] RAW_EVENT_KEYS = {
        "prompt_guard_event", "pii_guard_event", "asg_data_masking_event"
    };

    /**
     * Fallback for requests that were locally rejected before ai-agent-guard ran: build
     * a degraded audit entry from the raw per-plugin events already present in ai_log.
     * The access log is the single source of truth and always carries these events,
     * independent of whether the request reached the upstream.
     */
    private boolean processRawSecurityEvents(JSONObject accessLog, JSONObject aiLog) {
        com.alibaba.fastjson.JSONArray events = new com.alibaba.fastjson.JSONArray();
        for (String key : RAW_EVENT_KEYS) {
            Object raw = aiLog.get(key);
            if (raw == null) {
                continue;
            }
            com.alibaba.fastjson.JSONArray arr;
            if (raw instanceof String) {
                try {
                    arr = JSON.parseArray((String) raw);
                } catch (Exception e) {
                    continue;
                }
            } else if (raw instanceof com.alibaba.fastjson.JSONArray) {
                arr = (com.alibaba.fastjson.JSONArray) raw;
            } else {
                continue;
            }
            for (int i = 0; i < arr.size(); i++) {
                events.add(arr.get(i));
            }
        }
        if (events.isEmpty()) {
            return false;
        }

        JSONObject first = events.getJSONObject(0);
        long timestampMs = first.getLongValue("timestamp_ms");
        if (timestampMs == 0) {
            timestampMs = System.currentTimeMillis();
        }
        String requestId = accessLog.getString("request_id");
        if (requestId == null || requestId.isEmpty()) {
            requestId = "noreq_" + timestampMs + "_" + System.identityHashCode(events);
        }
        String eventId = "raw_" + timestampMs + "_" + requestId;

        JSONObject audit = new JSONObject();
        audit.put("event_id", eventId);
        audit.put("request_id", requestId);
        audit.put("timestamp", timestampMs / 1000L);
        audit.put("timestamp_ms", timestampMs);
        // 拦截请求在 filter #4 被 wasm 本地拒绝，ai-agent-guard 未执行，采集器只能走 raw
        // 降级；access log 格式不含 x-agent-session-id，插件已把它写进事件，这里优先采用，
        // 否则同一会话的告警/拦截会落到两个 session_id（G7_tester_01 vs degraded_*）。
        String sessionId = first.getString("session_id");
        if (sessionId == null || sessionId.trim().isEmpty()) {
            sessionId = "degraded_" + Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyyMMdd_HH"));
        }
        audit.put("session_id", sessionId);
        audit.put("mode", "degraded");
        audit.put("events", events);

        // Preserve the record-level disposition: the events page derives "已拦截"
        // from the top-level blocked flag (or the "blocked" record type), so a
        // locally rejected request must carry it explicitly.
        boolean blocked = false;
        boolean highRisk = false;
        for (int i = 0; i < events.size(); i++) {
            JSONObject e = events.getJSONObject(i);
            if (e.getBooleanValue("blocked")) {
                blocked = true;
            }
            String severity = e.getString("severity");
            if ("high".equalsIgnoreCase(severity) || "critical".equalsIgnoreCase(severity)) {
                highRisk = true;
            }
        }
        audit.put("blocked", blocked);
        audit.put("high_risk", highRisk || blocked);
        audit.put("record_types",
            blocked ? new String[]{"degraded", "blocked", "security_event"}
                    : new String[]{"degraded", "security_event"});
        audit.put("identity_trusted", false);
        audit.put("user_id", "untrusted_anonymous");
        audit.put("user_name", "匿名用户");
        audit.put("user_dept", "unknown");
        audit.put("user_role", "guest");
        // Envoy renders %DOWNSTREAM_REMOTE_ADDRESS% as the downstream TCP address,
        // i.e. "ip:port", while the plugin-written agent_guard_audit carries the bare
        // address (X-Forwarded-For / X-Real-IP). Normalize here so both collection
        // paths write the same literal: the source port is per-connection and random,
        // so keeping it would split one client into endless "distinct IPs", and
        // BehaviorAnalysisServiceImpl.normalizeIp rejects "ip:port" outright (drops
        // the value from IP baselines / new-IP detection).
        audit.put("source_ip", stripPort(accessLog.getString("downstream_remote_address")));

        try {
            String responseCode = accessLog.getString("response_code");
            if (responseCode != null && !responseCode.isEmpty()) {
                audit.put("response_status", Integer.parseInt(responseCode.trim()));
            }
        } catch (NumberFormatException ignored) {
            // keep response_status absent when the access log has no numeric code
        }

        if (seenEventIds.contains(eventId)) {
            return false;
        }

        String finalJson = audit.toJSONString();
        auditChainService.writeAuditLog(finalJson, eventId, sessionId, timestampMs,
            "untrusted_anonymous", false, "");

        if (seenEventIds.size() >= DEDUP_SET_MAX) {
            int toRemove = DEDUP_SET_MAX / 2;
            Set<String> snapshot = new HashSet<>(seenEventIds);
            int removed = 0;
            for (String id : snapshot) {
                seenEventIds.remove(id);
                if (++removed >= toRemove) {
                    break;
                }
            }
        }
        seenEventIds.add(eventId);
        return true;
    }

    /**
     * Fallback for requests short-circuited by request-block in the header phase (URL / Header
     * matches): ai-agent-guard never ran, so ai_log is "-" and neither agent_guard_audit nor any
     * raw per-plugin event exists. Envoy still emits response_code_details with the plugin's
     * {@code request-block.*blocked} marker -- an objective field independent of any filter
     * execution. Derive one "interception happened" fact event from it.
     *
     * <p>Only the objective fact is recorded (who / when / what / result). Hit keywords and rule
     * names are intentionally absent: request-block rejects before the body is read, so those
     * values are unknowable. The detail panel hides those fields for this source.
     *
     * <p>Called only when both the agent_guard_audit path and the raw-event fallback produced
     * nothing, so a single request can never be written twice by two paths. The event_id is
     * derived deterministically from request_id, which is unique per request, so repeated
     * collection cycles are idempotent (also guarded by seenEventIds + sink eventId dedup).
     */
    private boolean processRequestBlockFallback(JSONObject accessLog) {
        String details = accessLog.getString("response_code_details");
        if (details == null) {
            return false;
        }
        // Tight marker: only the two exact request-block rejection details. A loose
        // contains("request-block") && contains("blocked") could misreport another filter
        // whose detail happens to mention the plugin; prefix match covers all url match
        // modes (keyword / exact / regexp) while staying specific to request-block.
        boolean rbRejection = details.contains("request-block.url_blocked.")
            || details.contains("request-block.body_blocked");
        if (!rbRejection) {
            return false;
        }

        String requestId = accessLog.getString("request_id");
        if (requestId == null || requestId.isEmpty()) {
            return false;
        }
        String eventId = "rb_" + requestId;
        if (seenEventIds.contains(eventId)) {
            return false;
        }

        long timestampMs = System.currentTimeMillis();
        String startTime = accessLog.getString("start_time");
        if (startTime != null && !startTime.isEmpty()) {
            try {
                timestampMs = Instant.parse(startTime).toEpochMilli();
            } catch (Exception ignored) {
                // keep wall-clock time when the access log timestamp is not ISO-8601
            }
        }

        // Preserve session continuity when the access log carries an agent session id.
        String sessionId = accessLog.getString("x-agent-session-id");
        if (sessionId == null || sessionId.trim().isEmpty()) {
            sessionId = "degraded_" + Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyyMMdd_HH"));
        }

        JSONObject event = new JSONObject();
        event.put("type", "keyword_block");
        event.put("severity", "high");
        event.put("source", "request-block");
        event.put("score", 90);
        event.put("detail", "请求内容命中拦截策略，请求被屏蔽");
        event.put("detail_code", "request_block.content_blocked");
        event.put("direction", "request");
        event.put("rule_name", "keyword-filter");
        event.put("rule_group", "request-block");
        event.put("match_method", "contains");
        event.put("blocked", true);
        event.put("timestamp_ms", timestampMs);
        com.alibaba.fastjson.JSONArray events = new com.alibaba.fastjson.JSONArray();
        events.add(event);

        JSONObject audit = new JSONObject();
        audit.put("event_id", eventId);
        audit.put("request_id", requestId);
        audit.put("timestamp", timestampMs / 1000L);
        audit.put("timestamp_ms", timestampMs);
        audit.put("session_id", sessionId);
        audit.put("mode", "degraded");
        audit.put("events", events);
        audit.put("blocked", true);
        audit.put("high_risk", true);
        audit.put("record_types", new String[]{"degraded", "blocked", "security_event"});
        audit.put("identity_trusted", false);
        audit.put("user_id", "untrusted_anonymous");
        audit.put("user_name", "匿名用户");
        audit.put("user_dept", "unknown");
        audit.put("user_role", "guest");
        audit.put("source_ip", stripPort(accessLog.getString("downstream_remote_address")));
        String userAgent = accessLog.getString("user_agent");
        if (userAgent != null && !userAgent.isEmpty()) {
            audit.put("user_agent", userAgent);
        }
        try {
            String responseCode = accessLog.getString("response_code");
            if (responseCode != null && !responseCode.isEmpty()) {
                audit.put("response_status", Integer.parseInt(responseCode.trim()));
            }
        } catch (NumberFormatException ignored) {
            // keep response_status absent when the access log has no numeric code
        }

        String finalJson = audit.toJSONString();
        auditChainService.writeAuditLog(finalJson, eventId, sessionId, timestampMs,
            "untrusted_anonymous", false, "");

        if (seenEventIds.size() >= DEDUP_SET_MAX) {
            int toRemove = DEDUP_SET_MAX / 2;
            Set<String> snapshot = new HashSet<>(seenEventIds);
            int removed = 0;
            for (String id : snapshot) {
                seenEventIds.remove(id);
                if (++removed >= toRemove) {
                    break;
                }
            }
        }
        seenEventIds.add(eventId);
        return true;
    }

    /**
     * Parse a single gateway access log line, extract agent_guard_audit, write to Redis.
     *
     * @return true if an audit entry was written, false otherwise
     */
    private boolean processLogLine(String line) {
        if (line == null || line.isEmpty()) {
            return false;
        }

        JSONObject accessLog;
        try {
            accessLog = JSON.parseObject(line);
        } catch (Exception e) {
            return false;
        }

        String aiLogStr = accessLog.getString("ai_log");
        if (aiLogStr == null || aiLogStr.isEmpty() || "-".equals(aiLogStr)) {
            // ai_log is absent/"-" when a plugin short-circuited before any audit writer ran.
            // Fall back to the objective response_code_details marker (request-block).
            return processRequestBlockFallback(accessLog);
        }

        JSONObject aiLog;
        try {
            aiLog = JSON.parseObject(aiLogStr);
        } catch (Exception e) {
            return processRequestBlockFallback(accessLog);
        }

        String auditJsonStr = aiLog.getString("agent_guard_audit");
        if (auditJsonStr == null || auditJsonStr.isEmpty()) {
            // No agent_guard_audit means ai-agent-guard never ran on the response path
            // (e.g. an upstream plugin locally rejected the request). The security
            // plugins still emitted their raw events to ai_log; synthesize an audit
            // record from those so interception stays observable regardless of the
            // filter chain position.
            if (processRawSecurityEvents(accessLog, aiLog)) {
                return true;
            }
            // request-block writes no raw event key; only response_code_details carries its
            // interception marker. Reached only when no raw event produced an audit entry,
            // so it cannot duplicate the raw-event or agent_guard_audit paths.
            return processRequestBlockFallback(accessLog);
        }

        JSONObject audit;
        try {
            audit = JSON.parseObject(auditJsonStr);
        } catch (Exception e) {
            return false;
        }

        // Same normalization as the fallback path: the plugin derives source_ip from the
        // caller-controlled X-Forwarded-For first hop, so "ip:port" can reach us from
        // either path. One wire format keeps IP aggregation and baselines intact.
        if (audit.get("source_ip") != null) {
            audit.put("source_ip", stripPort(audit.getString("source_ip")));
        }

        String eventId = audit.getString("event_id");
        if (eventId == null || eventId.isEmpty()) {
            return false;
        }

        // Dedup: skip if already written
        if (seenEventIds.contains(eventId)) {
            return false;
        }

        long timestampMs = audit.getLongValue("timestamp_ms");
        if (timestampMs == 0) {
            timestampMs = audit.getLongValue("timestamp") * 1000L;
        }
        if (timestampMs == 0) {
            timestampMs = System.currentTimeMillis();
        }

        // Determine sessionId: use session_id if present, else generate degraded virtual session
        String sessionId = audit.getString("session_id");
        if (sessionId == null || sessionId.isEmpty()) {
            sessionId = "degraded_" + Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyyMMdd_HH"));
            audit.put("session_id", sessionId);
        }

        // 安全事件只来自 ai-prompt-guard 经 ai_log 写入的真实命中，并由 ai-agent-guard
        // 落到 agent_guard_audit.events；此处不再从 403 反推，否则影子AI / key-auth /
        // 上游的 403 都会被硬编码误报成提示注入。blocked 同样信任审计记录自带的值。
        // response_status 是客观事实，仍与网关 access log 对齐（不做处置推断）。
        String responseCodeStr = accessLog.getString("response_code");
        int responseCode = 0;
        try {
            if (responseCodeStr != null) {
                responseCode = Integer.parseInt(responseCodeStr.trim());
            }
        } catch (NumberFormatException e) {
            // leave as 0
        }
        if (responseCode == 403) {
            audit.put("response_status", 403);
        }

        String userId = audit.getString("user_id");
        boolean identityTrusted = audit.getBooleanValue("identity_trusted");
        String agentId = audit.getString("agent_id");

        // Re-serialize to ensure session_id is populated
        String finalJson = audit.toJSONString();

        auditChainService.writeAuditLog(finalJson, eventId, sessionId, timestampMs,
            userId, identityTrusted, agentId);

        // Track for dedup (bounded)
        if (seenEventIds.size() >= DEDUP_SET_MAX) {
            // Simple eviction: clear half the set when full
            int toRemove = DEDUP_SET_MAX / 2;
            Set<String> snapshot = new HashSet<>(seenEventIds);
            int removed = 0;
            for (String id : snapshot) {
                seenEventIds.remove(id);
                if (++removed >= toRemove) {
                    break;
                }
            }
        }
        seenEventIds.add(eventId);

        return true;
    }

}
