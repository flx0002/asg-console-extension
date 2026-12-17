/*
 * Copyright (c) 2022-2024 Alibaba Group Holding Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF
 * ANY KIND, either express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package com.asg.console.extension.service;

/**
 * 会话日志字段净化工具：采集入库前（AccessLogCollectorService）与查询输出前（AccessLogService）共用。
 *
 * <p>入库前用白名单重建日志行，避免 Envoy access log 中的 {@code ai_log}（请求正文、命中原文）、
 * 请求头、Cookie 等敏感内容落入 Loki；查询输出前再次净化，兜底处理历史已入库的旧数据。
 * 同时消除 path 携带查询串、客户端可控字段超长/夹带控制字符、CSV 公式注入等风险。</p>
 */
final class AccessLogSanitizer {

    static final int MAX_PATH_LEN = 1024;
    static final int MAX_UA_LEN = 512;
    static final int MAX_XFF_LEN = 512;
    static final int MAX_ADDRESS_LEN = 64;
    static final int MAX_SHORT_LEN = 32;
    static final int MAX_FIELD_LEN = 256;

    /** 入库白名单：会话日志仅保留这些字段，其余（ai_log、请求头、响应体等）一律丢弃。 */
    static final String[] WHITELIST_FIELDS = {
        "request_id", "start_time", "method", "protocol", "path", "authority",
        "downstream_remote_address", "response_code", "response_code_details",
        "duration", "upstream_cluster", "upstream_host", "user_agent",
        "x_forwarded_for", "route_name"
    };

    private AccessLogSanitizer() {
    }

    /** 按字段语义净化：去控制字符、去查询串/片段、按长度截断。 */
    static String sanitize(String field, String value) {
        if (value == null) {
            return null;
        }
        if ("path".equals(field)) {
            return sanitizePath(value);
        }
        if ("user_agent".equals(field)) {
            return truncate(stripControl(value), MAX_UA_LEN);
        }
        if ("x_forwarded_for".equals(field)) {
            return truncate(stripControl(value), MAX_XFF_LEN);
        }
        if ("downstream_remote_address".equals(field)) {
            return truncate(stripControl(value), MAX_ADDRESS_LEN);
        }
        if ("response_code".equals(field) || "method".equals(field)) {
            return truncate(stripControl(value), MAX_SHORT_LEN);
        }
        return truncate(stripControl(value), MAX_FIELD_LEN);
    }

    /** 去掉查询串与片段（?token=... / #...），避免令牌、邮箱等写进会话日志。 */
    static String sanitizePath(String path) {
        String p = stripControl(path);
        if (p == null) {
            return null;
        }
        int q = p.indexOf('?');
        if (q >= 0) {
            p = p.substring(0, q);
        }
        int h = p.indexOf('#');
        if (h >= 0) {
            p = p.substring(0, h);
        }
        return truncate(p, MAX_PATH_LEN);
    }

    /** 去掉 C0 控制字符与 DEL，防止回车换行等污染日志与导出。 */
    static String stripControl(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                if (sb == null) {
                    sb = new StringBuilder(s.substring(0, i));
                }
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? s : sb.toString();
    }

    /** 截断到 max 个 char，避免从代理对中间切断产生孤立代理项。 */
    static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    /** CSV 单元格转义：抑制 Excel 公式注入（= + - @ 开头前置单引号），并处理引号/换行。 */
    static String csvCell(String s) {
        String v = s == null ? "" : s;
        if (!v.isEmpty()) {
            char first = v.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@'
                || first == '\t' || first == '\r') {
                v = "'" + v;
            }
        }
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }
}
