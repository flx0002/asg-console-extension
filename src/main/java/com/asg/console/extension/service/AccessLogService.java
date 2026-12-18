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
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.servlet.http.HttpServletResponse;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话日志查询服务：封装 Loki query_range API，把 LogQL 结果解析成前端可直接渲染的扁平记录。
 * 前端不感知 Loki，只走本服务的 LogQL 封装。
 */
@Slf4j
public class AccessLogService {

    private static final String DEFAULT_LOKI_QUERY_URL =
        "http://higress-console-loki.higress-system.svc:3100/loki/api/v1/query_range";
    private static final String LOKI_QUERY_URL_ENV = "ASG_LOKI_QUERY_URL";

    private static final String STREAM_JOB = "asg-access-log";
    // Loki 默认 max_entries_limit_per_query=5000；超出时 query_range 返回 HTTP 400，必须 <= 5000。
    private static final int DEFAULT_LIMIT = 5000;

    private final String lokiQueryUrl;

    public AccessLogService() {
        String v = System.getenv(LOKI_QUERY_URL_ENV);
        this.lokiQueryUrl = (v == null || v.trim().isEmpty()) ? DEFAULT_LOKI_QUERY_URL : v.trim();
    }

    /**
     * 查询会话日志。
     *
     * @param startMs   起始时间（epoch ms）
     * @param endMs     结束时间（epoch ms）
     * @param requestId 精确匹配
     * @param sourceIp  来源 IP（匹配 downstream_remote_address 前缀，忽略端口）
     * @param authority 路由 host（子串匹配）
     * @param method    HTTP 方法（精确）
     * @param path      路径（子串匹配）
     * @param responseCode 状态码（精确）
     * @param keyword   全文关键字（子串匹配整行）
     */
    public Map<String, Object> query(Long startMs, Long endMs, String requestId, String sourceIp,
            String authority, String method, String path, String responseCode, String keyword) {
        long end = (endMs == null || endMs <= 0) ? System.currentTimeMillis() : endMs;
        long start = (startMs == null || startMs <= 0) ? end - 15 * 60 * 1000L : startMs;

        // LogQL 管道顺序：流选择器 → line filter（|= / |~，前置更快）→ | json → label filter。
        // label filter 依赖 | json 解析出的字段，必须放在 json 之后，否则 Loki 报未知 label。
        StringBuilder logql = new StringBuilder("{job=\"").append(STREAM_JOB).append("\"}");
        if (notBlank(keyword)) {
            // 行过滤放在最前，减少进入 json 解析的日志量。
            logql.append(" |= \"").append(escape(keyword)).append("\"");
        }
        logql.append(" | json");
        if (notBlank(requestId)) {
            logql.append(" | request_id=\"").append(escape(requestId)).append("\"");
        }
        if (notBlank(method)) {
            logql.append(" | method=\"").append(escape(method)).append("\"");
        }
        if (notBlank(responseCode)) {
            logql.append(" | response_code=\"").append(escape(responseCode)).append("\"");
        }
        if (notBlank(sourceIp)) {
            // downstream_remote_address 形如 ip:port，用开头的正则匹配实现"忽略端口"。
            logql.append(" | downstream_remote_address=~\"").append(regexEscape(sourceIp)).append(".*\"");
        }
        if (notBlank(authority)) {
            logql.append(" | authority=~\".*").append(regexEscape(authority)).append(".*\"");
        }
        if (notBlank(path)) {
            logql.append(" | path=~\".*").append(regexEscape(path)).append(".*\"");
        }

        List<Map<String, Object>> records = queryRange(logql.toString(), start, end);

        Map<String, Object> result = new HashMap<>();
        result.put("total", records.size());
        result.put("records", records);
        return result;
    }

    /** 调用 Loki query_range，解析为扁平记录（按时间倒序），并按 (ts,request_id) 去重。 */
    private List<Map<String, Object>> queryRange(String logql, long startMs, long endMs) {
        List<Map<String, Object>> records = new ArrayList<>();
        HttpURLConnection conn = null;
        try {
            long startNs = Math.max(0L, startMs) * 1_000_000L;
            long endNs = endMs * 1_000_000L;
            String url = lokiQueryUrl
                + "?query=" + URLEncoder.encode(logql, "UTF-8")
                + "&start=" + startNs
                + "&end=" + endNs
                + "&limit=" + DEFAULT_LIMIT
                + "&direction=backward";
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            String auth = LokiAuthHeader.basicAuth();
            if (auth != null) {
                conn.setRequestProperty("Authorization", auth);
            }
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject resp = JSON.parseObject(sb.toString());
            JSONObject data = resp.getJSONObject("data");
            if (data == null) {
                return records;
            }
            JSONArray results = data.getJSONArray("result");
            if (results == null) {
                return records;
            }
            Set<String> dedup = new HashSet<>();
            List<Map<String, Object>> parsed = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                JSONObject streamResult = results.getJSONObject(i);
                JSONArray values = streamResult.getJSONArray("values");
                if (values == null) {
                    continue;
                }
                for (int j = 0; j < values.size(); j++) {
                    JSONArray pair = values.getJSONArray(j);
                    if (pair == null || pair.size() < 2) {
                        continue;
                    }
                    String tsNs = pair.getString(0);
                    String line = pair.getString(1);
                    JSONObject access;
                    try {
                        access = JSON.parseObject(line);
                    } catch (Exception e) {
                        continue;
                    }
                    String requestId = access.getString("request_id");
                    String key = tsNs + "|" + requestId;
                    if (dedup.contains(key)) {
                        continue;
                    }
                    dedup.add(key);
                    Map<String, Object> rec = flatten(access, tsNs);
                    parsed.add(rec);
                }
            }
            parsed.sort(Comparator.<Map<String, Object>>comparingLong(
                m -> ((Number) m.get("timestamp_ms")).longValue()).reversed());
            records.addAll(parsed);
        } catch (Exception e) {
            log.warn("AccessLogService: Loki query failed: {}", e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return records;
    }

    /** 把 access log JSON 拍平成前端字段，补上 source_ip（去端口）与 duration_ms。 */
    private Map<String, Object> flatten(JSONObject access, String tsNs) {
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("request_id", AccessLogSanitizer.sanitize("request_id", access.getString("request_id")));
        long tsMs = tsNs == null ? 0L : Long.parseLong(tsNs) / 1_000_000L;
        rec.put("timestamp_ms", tsMs);
        String downstream = AccessLogSanitizer.sanitize("downstream_remote_address",
            access.getString("downstream_remote_address"));
        rec.put("source_ip", stripPort(downstream));
        rec.put("downstream_remote_address", downstream);
        rec.put("authority", AccessLogSanitizer.sanitize("authority", access.getString("authority")));
        rec.put("path", AccessLogSanitizer.sanitize("path", access.getString("path")));
        rec.put("method", AccessLogSanitizer.sanitize("method", access.getString("method")));
        rec.put("protocol", AccessLogSanitizer.sanitize("protocol", access.getString("protocol")));
        String code = AccessLogSanitizer.sanitize("response_code", access.getString("response_code"));
        rec.put("response_code", code);
        rec.put("response_code_details",
            AccessLogSanitizer.sanitize("response_code_details", access.getString("response_code_details")));
        String duration = access.getString("duration");
        try {
            // Envoy access log 的 duration 本身就是毫秒（如 540 表示 540ms），无需再换算。
            rec.put("duration_ms", duration == null ? 0L : Long.parseLong(duration));
        } catch (NumberFormatException e) {
            rec.put("duration_ms", 0L);
        }
        rec.put("upstream_cluster", AccessLogSanitizer.sanitize("upstream_cluster", access.getString("upstream_cluster")));
        rec.put("upstream_host", AccessLogSanitizer.sanitize("upstream_host", access.getString("upstream_host")));
        rec.put("user_agent", AccessLogSanitizer.sanitize("user_agent", access.getString("user_agent")));
        rec.put("x_forwarded_for", AccessLogSanitizer.sanitize("x_forwarded_for", access.getString("x_forwarded_for")));
        rec.put("start_time", AccessLogSanitizer.sanitize("start_time", access.getString("start_time")));
        rec.put("route_name", AccessLogSanitizer.sanitize("route_name", access.getString("route_name")));
        return rec;
    }

    /** 导出会话日志为 JSON 或 CSV。 */
    public void export(Long startMs, Long endMs, String requestId, String sourceIp,
            String authority, String method, String path, String responseCode, String keyword,
            String format, HttpServletResponse response) {
        Map<String, Object> data = query(startMs, endMs, requestId, sourceIp, authority,
            method, path, responseCode, keyword);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> records = (List<Map<String, Object>>) data.get("records");
        log.info("AccessLogService: export session logs format={} records={}", format, records.size());
        try {
            if ("csv".equalsIgnoreCase(format)) {
                response.setContentType("text/csv;charset=UTF-8");
                response.setHeader("Content-Disposition", "attachment; filename=access-logs.csv");
                response.getWriter().write(toCsv(records));
            } else {
                response.setContentType("application/json;charset=UTF-8");
                response.setHeader("Content-Disposition", "attachment; filename=access-logs.json");
                response.getWriter().write(JSON.toJSONString(data));
            }
        } catch (Exception e) {
            log.warn("AccessLogService: export failed: {}", e.getMessage());
        }
    }

    private String toCsv(List<Map<String, Object>> records) {
        String[] cols = {"timestamp_ms", "source_ip", "method", "authority", "path",
            "response_code", "duration_ms", "request_id", "user_agent"};
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", cols)).append("\n");
        for (Map<String, Object> rec : records) {
            for (int i = 0; i < cols.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                Object v = rec.get(cols[i]);
                sb.append(AccessLogSanitizer.csvCell(v == null ? "" : String.valueOf(v)));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String regexEscape(String s) {
        // 先转义正则元字符，再把反斜杠为 LogQL 双引号字符串再转义一次（如 \. -> \\.），
        // 否则 Loki 报 400 invalid escape sequence；最后转义引号避免截断字符串字面量。
        String r = s.replaceAll("([\\\\^$.*+?()\\[\\]{}|])", "\\\\$1")
            .replace("\\", "\\\\");
        return r.replace("\"", "\\\"");
    }

    static String stripPort(String address) {
        if (address == null) {
            return null;
        }
        String addr = address.trim();
        if (addr.isEmpty()) {
            return addr;
        }
        if (addr.charAt(0) == '[') {
            int close = addr.indexOf(']');
            return close > 1 ? addr.substring(1, close) : addr;
        }
        int lastColon = addr.lastIndexOf(':');
        if (lastColon < 0 || addr.indexOf(':') != lastColon) {
            return addr;
        }
        String host = addr.substring(0, lastColon);
        String port = addr.substring(lastColon + 1);
        if (host.isEmpty() || port.isEmpty()) {
            return addr;
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                return addr;
            }
        }
        return host;
    }
}
