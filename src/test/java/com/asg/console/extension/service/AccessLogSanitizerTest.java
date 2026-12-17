/*
 * Copyright (c) 2026 WntASG Team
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 会话日志字段净化自测（不依赖 Spring/Loki）：覆盖查询串剥离、控制字符清理、
 * 超长截断与 CSV 公式注入防护。
 */
class AccessLogSanitizerTest {

    @Test
    void pathDropsQueryAndFragment() {
        assertEquals("/v1/chat/completions",
            AccessLogSanitizer.sanitizePath("/v1/chat/completions?token=SECRET&email=a@b.com"));
        assertEquals("/probe", AccessLogSanitizer.sanitizePath("/probe#section"));
        assertEquals("/plain", AccessLogSanitizer.sanitizePath("/plain"));
        assertNull(AccessLogSanitizer.sanitizePath(null));
    }

    @Test
    void controlCharsAreStripped() {
        assertEquals("Mozilla/5.0", AccessLogSanitizer.sanitize("user_agent", "Mozilla/5.0\r\n"));
        assertEquals("ab", AccessLogSanitizer.sanitize("user_agent", "a\r\nb"));
        assertEquals("1.2.3.4", AccessLogSanitizer.sanitize("x_forwarded_for", "1.2.3.4\u0000"));
    }

    @Test
    void oversizedFieldsAreTruncated() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            sb.append('a');
        }
        String ua = AccessLogSanitizer.sanitize("user_agent", sb.toString());
        assertEquals(AccessLogSanitizer.MAX_UA_LEN, ua.length());
        String path = AccessLogSanitizer.sanitize("path", "/" + sb);
        assertEquals(AccessLogSanitizer.MAX_PATH_LEN, path.length());
    }

    @Test
    void truncateDoesNotSplitSurrogatePair() {
        String s = "ab\uD83D\uDE00cd"; // 最后一个 BMP 字符后跟 emoji 代理对
        String cut = AccessLogSanitizer.truncate(s, 3);
        assertEquals("ab", cut);
    }

    @Test
    void csvCellNeutralizesFormulaInjection() {
        assertEquals("'=cmd|' /C calc'!A0", AccessLogSanitizer.csvCell("=cmd|' /C calc'!A0"));
        assertEquals("'+1+1", AccessLogSanitizer.csvCell("+1+1"));
        assertEquals("'-1", AccessLogSanitizer.csvCell("-1"));
        assertEquals("'@SUM(A1)", AccessLogSanitizer.csvCell("@SUM(A1)"));
        assertEquals("\"a,b\"", AccessLogSanitizer.csvCell("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", AccessLogSanitizer.csvCell("say \"hi\""));
        assertEquals("normal", AccessLogSanitizer.csvCell("normal"));
        assertFalse(AccessLogSanitizer.csvCell("=1").startsWith("="));
    }

    @Test
    void whitelistCoversAllFlattenFieldsExceptSourceIp() {
        java.util.Set<String> wl = new java.util.HashSet<>(
            java.util.Arrays.asList(AccessLogSanitizer.WHITELIST_FIELDS));
        assertTrue(wl.contains("request_id"));
        assertTrue(wl.contains("path"));
        assertTrue(wl.contains("duration"));
        assertFalse(wl.contains("ai_log"));
        assertFalse(wl.contains("request_headers"));
    }
}
