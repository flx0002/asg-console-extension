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
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.asg.console.extension.service;

import java.io.BufferedReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 会话日志（访问日志）旁路采集器。
 *
 * <p>与 {@link AuditLogCollectorService} 只读同一份 Envoy access log（gateway stdout），
 * 但<b>不做任何安全事件过滤</b>——每一条真实的访问日志行都推给 Loki，作为全量会话留痕。
 * 现有事件链（processLogLine → Redis → MySQL）完全不动，二者互不改写。</p>
 *
 * <p>幂等：日志行时间戳取自 access log 的 {@code start_time}（确定性），换算成纳秒作为
 * Loki 条目时间。Loki 对同一 stream 内"时间戳 + 内容"完全相同的条目自动去重，因此
 * 两个 Console 副本各读一遍同一 gateway stdout 不会产生重复；本地另有一个有界 LRU 集合，
 * 避免同一 JVM 内多轮补采重复推送。</p>
 *
 * <p>采集开关由环境变量 {@code ASG_ACCESS_LOG_ENABLED} 控制（默认 true）；Loki 推流地址由
 * {@code ASG_LOKI_PUSH_URL} 指定，默认走集群内服务 DNS。</p>
 */
@Slf4j
public class AccessLogCollectorService {

    private static final String GATEWAY_NAMESPACE = "higress-system";
    private static final String GATEWAY_LABEL_SELECTOR = "app=higress-gateway";
    private static final String GATEWAY_CONTAINER = "higress-gateway";

    private static final String DEFAULT_LOKI_PUSH_URL =
        "http://higress-console-loki.higress-system.svc:3100/loki/api/v1/push";
    private static final String LOKI_PUSH_URL_ENV = "ASG_LOKI_PUSH_URL";
    private static final String ENABLED_ENV = "ASG_ACCESS_LOG_ENABLED";

    /** Loki stream 标签：保持低基数，检索字段全部放进日志行由 LogQL json 解析。 */
    private static final String STREAM_JOB = "asg-access-log";

    /** 本地去重集合上限（每个 JVM）。 */
    private static final int DEDUP_SET_MAX = 10000;

    private final CoreV1Api coreV1Api;
    private final String lokiPushUrl;
    private final boolean enabled;

    /** 本 JVM 生命周期内已推送的 key：pod + startTime(ns) + requestId。 */
    private final Set<String> seenKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public AccessLogCollectorService(ApiClient apiClient) {
        this.coreV1Api = new CoreV1Api(apiClient);
        this.lokiPushUrl = resolveLokiUrl();
        this.enabled = resolveEnabled();
    }

    private static String resolveLokiUrl() {
        String v = System.getenv(LOKI_PUSH_URL_ENV);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_LOKI_PUSH_URL : v.trim();
    }

    private static boolean resolveEnabled() {
        String v = System.getenv(ENABLED_ENV);
        // 默认开启；显式设为 false 时关闭（便于 Loki 未部署的环境避免推流噪音）。
        return v == null || v.trim().isEmpty() || !"false".equalsIgnoreCase(v.trim());
    }

    /** 供调度器判断是否需要工作。 */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 从所有 gateway pod 采集.access log 并推送到 Loki。
     *
     * @param sinceSeconds 回看窗口（秒）
     * @return 本次推送的日志条数
     */
    public int collect(int sinceSeconds) {
        if (!enabled) {
            return 0;
        }
        int pushed = 0;
        try {
            V1PodList podList = coreV1Api.listNamespacedPod(GATEWAY_NAMESPACE, null, null, null,
                null, GATEWAY_LABEL_SELECTOR, null, null, null, null, null);
            for (V1Pod pod : podList.getItems()) {
                if (!isRunning(pod)) {
                    continue;
                }
                pushed += collectFromPod(pod.getMetadata().getName(), sinceSeconds);
            }
        } catch (ApiException e) {
            log.error("AccessLogCollector: failed to list gateway pods: code={} msg={}", e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("AccessLogCollector: failed to collect access logs", e);
        }
        if (pushed > 0) {
            log.info("AccessLogCollector: pushed {} access log entries to Loki", pushed);
        }
        return pushed;
    }

    private boolean isRunning(V1Pod pod) {
        return pod.getStatus() != null && "Running".equals(pod.getStatus().getPhase());
    }

    /**
     * 读单个 pod 的 stdout，把每一条 access log 行组装成 Loki stream，一次 HTTP 推送。
     * 按 pod 分组标签，白名单脱敏后的字段行作为 value，时间戳取 start_time。
     */
    private int collectFromPod(String podName, int sinceSeconds) {
        int pushed = 0;
        try {
            String logText = coreV1Api.readNamespacedPodLog(podName, GATEWAY_NAMESPACE, GATEWAY_CONTAINER,
                Boolean.FALSE, null, null, null, Boolean.FALSE, sinceSeconds, null, Boolean.FALSE);
            if (logText == null || logText.isEmpty()) {
                return 0;
            }

            // stream key 为 (pod)，value 列表为 [ns时间戳字符串, 日志行原文]；
            // roundKeys 收集本轮去重键，仅在 push 成功后写入 seenKeys，避免推送失败导致日志永久丢失。
            Map<String, List<Object[]>> streamMap = new LinkedHashMap<>();
            List<String> roundKeys = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new java.io.StringReader(logText))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    Object[] entry = toLokiEntry(line, podName);
                    if (entry == null) {
                        continue; // 非 access log 行（普通网关日志）跳过
                    }
                    streamMap.computeIfAbsent(podName, k -> new ArrayList<>()).add(entry);
                    roundKeys.add((String) entry[2]);
                }
            }

            if (streamMap.isEmpty()) {
                return 0;
            }

            // 组装 Loki push 负载：{ "streams": [ { "stream": {...}, "values": [[ts, line], ...] } ] }
            com.alibaba.fastjson.JSONArray streams = new com.alibaba.fastjson.JSONArray();
            for (Map.Entry<String, List<Object[]>> e : streamMap.entrySet()) {
                JSONObject labels = new JSONObject();
                labels.put("job", STREAM_JOB);
                labels.put("namespace", GATEWAY_NAMESPACE);
                labels.put("pod", e.getKey());
                com.alibaba.fastjson.JSONArray values = new com.alibaba.fastjson.JSONArray();
                for (Object[] v : e.getValue()) {
                    com.alibaba.fastjson.JSONArray pair = new com.alibaba.fastjson.JSONArray();
                    pair.add(v[0]);
                    pair.add(v[1]);
                    values.add(pair);
                }
                JSONObject stream = new JSONObject();
                stream.put("stream", labels);
                stream.put("values", values);
                streams.add(stream);
            }

            JSONObject payload = new JSONObject();
            payload.put("streams", streams);
            boolean ok = pushToLoki(payload.toJSONString());
            if (ok) {
                // 推送成功才记去重键；失败则本轮不记，下一轮补采会重试，不会丢日志。
                for (String key : roundKeys) {
                    evictIfNeeded();
                    seenKeys.add(key);
                }
                pushed = roundKeys.size();
            }
        } catch (ApiException e) {
            log.warn("AccessLogCollector: read pod log failed for {}: code={} msg={}", podName, e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.warn("AccessLogCollector: collect failed for {}: {}", podName, e.getMessage());
        }
        return pushed;
    }

    /**
     * 把一行 stdout 转成 Loki 条目 [nanos, line, dedupKey]。
     * 仅接受能解析为 JSON 且带 request_id 的 access log 行；其余网关日志忽略。
     * 返回 null 表示跳过或非 access log 行；去重键只在这里判断、不在写入，
     * 实际写入由调用方在 push 成功后完成（见 collectFromPod）。
     */
    private Object[] toLokiEntry(String line, String podName) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        JSONObject access;
        try {
            access = JSON.parseObject(line);
        } catch (Exception e) {
            return null;
        }
        String requestId = access.getString("request_id");
        if (requestId == null || requestId.isEmpty()) {
            return null; // 不是 access log 行
        }

        String startTime = access.getString("start_time");
        long nanos;
        try {
            nanos = (startTime == null || startTime.isEmpty())
                ? System.currentTimeMillis() * 1_000_000L
                : Instant.parse(startTime).toEpochMilli() * 1_000_000L;
        } catch (Exception e) {
            nanos = System.currentTimeMillis() * 1_000_000L;
        }

        String key = podName + "|" + nanos + "|" + requestId;
        if (seenKeys.contains(key)) {
            return null; // 本 JVM 已成功推送过
        }

        return new Object[]{String.valueOf(nanos), buildSlimLine(access), key};
    }

    /**
     * 白名单重建写入 Loki 的日志行：只保留会话日志所需字段并脱敏，
     * 丢弃 ai_log（请求正文/命中原文）、请求头、Cookie 等敏感内容，避免长期明文落盘。
     */
    private String buildSlimLine(JSONObject access) {
        JSONObject slim = new JSONObject(true);
        for (String field : AccessLogSanitizer.WHITELIST_FIELDS) {
            String value = access.getString(field);
            if (value == null) {
                continue;
            }
            slim.put(field, AccessLogSanitizer.sanitize(field, value));
        }
        return JSON.toJSONString(slim);
    }

    private void evictIfNeeded() {
        if (seenKeys.size() < DEDUP_SET_MAX) {
            return;
        }
        int toRemove = DEDUP_SET_MAX / 2;
        Set<String> snapshot = new HashSet<>(seenKeys);
        int removed = 0;
        for (String k : snapshot) {
            seenKeys.remove(k);
            if (++removed >= toRemove) {
                break;
            }
        }
    }

    /** 通过 HttpURLConnection 调用 Loki push API（JDK 1.8 兼容，无第三方 HTTP 依赖）。返回是否成功。 */
    private boolean pushToLoki(String body) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(lokiPushUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            String auth = LokiAuthHeader.basicAuth();
            if (auth != null) {
                conn.setRequestProperty("Authorization", auth);
            }
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                log.warn("AccessLogCollector: Loki push returned HTTP {}", code);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("AccessLogCollector: Loki push failed: {}", e.getMessage());
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
