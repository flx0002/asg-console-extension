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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;

class LokiAuthHeaderTest {

    @Test
    void returnsNullWhenCredentialsMissing() {
        assertNull(LokiAuthHeader.basicAuth(null, null));
        assertNull(LokiAuthHeader.basicAuth("", "pass"));
        assertNull(LokiAuthHeader.basicAuth("user", ""));
        assertNull(LokiAuthHeader.basicAuth("   ", "pass"));
    }

    @Test
    void encodesUserAndPassword() {
        String header = LokiAuthHeader.basicAuth("asg", "s3cret");
        String expected = "Basic " + Base64.getEncoder().encodeToString(
            "asg:s3cret".getBytes(StandardCharsets.UTF_8));
        assertEquals(expected, header);
    }

    @Test
    void trimsUserButKeepsPasswordVerbatim() {
        String header = LokiAuthHeader.basicAuth("  asg  ", "p:a:ss");
        String expected = "Basic " + Base64.getEncoder().encodeToString(
            "asg:p:a:ss".getBytes(StandardCharsets.UTF_8));
        assertEquals(expected, header);
    }
}
