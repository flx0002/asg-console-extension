/*
 * Copyright (c) 2022-2024 Alibaba Group Holding Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.asg.console.extension.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/**
 * Verifies that collector-side source_ip normalization matches the plugin-side
 * wire format, i.e. a bare address with no trailing port.
 */
class SourceIpNormalizationTest {

    @Test
    void stripsPortFromIpv4SocketAddress() {
        assertEquals("192.168.122.156", AuditLogCollectorService.stripPort("192.168.122.156:39354"));
        assertEquals("192.168.8.34", AuditLogCollectorService.stripPort("192.168.8.34:51493"));
    }

    @Test
    void stripsPortFromBracketedIpv6() {
        assertEquals("2001:db8::1", AuditLogCollectorService.stripPort("[2001:db8::1]:443"));
        assertEquals("::1", AuditLogCollectorService.stripPort("[::1]:8443"));
    }

    @Test
    void keepsBareAddressesUntouched() {
        assertEquals("192.168.122.156", AuditLogCollectorService.stripPort("192.168.122.156"));
        assertEquals("2001:db8::1", AuditLogCollectorService.stripPort("2001:db8::1"));
        assertEquals("::1", AuditLogCollectorService.stripPort("::1"));
        assertEquals("unix:///var/run/envoy.sock", AuditLogCollectorService.stripPort("unix:///var/run/envoy.sock"));
    }

    @Test
    void stripsPortFromHostname() {
        assertEquals("localhost", AuditLogCollectorService.stripPort("localhost:8080"));
    }

    @Test
    void keepsMalformedValuesAsIs() {
        assertEquals(":8080", AuditLogCollectorService.stripPort(":8080"));
        assertEquals("1.2.3.4:", AuditLogCollectorService.stripPort("1.2.3.4:"));
        assertEquals("[2001:db8::1", AuditLogCollectorService.stripPort("[2001:db8::1"));
    }

    @Test
    void handlesNullAndBlank() {
        assertNull(AuditLogCollectorService.stripPort(null));
        assertEquals("", AuditLogCollectorService.stripPort("   "));
    }

    @Test
    void trimsSurroundingWhitespace() {
        assertEquals("192.168.1.1", AuditLogCollectorService.stripPort(" 192.168.1.1:80 "));
    }
}
