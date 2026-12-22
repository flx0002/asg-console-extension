/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CollectorTokenVerifierTest {

    @Test
    void acceptsExactToken() {
        CollectorTokenVerifier verifier = new CollectorTokenVerifier("secret-token");
        assertTrue(verifier.isValid("secret-token"));
    }

    @Test
    void rejectsWrongBlankOrNullToken() {
        CollectorTokenVerifier verifier = new CollectorTokenVerifier("secret-token");
        assertFalse(verifier.isValid("other"));
        assertFalse(verifier.isValid(""));
        assertFalse(verifier.isValid(null));
    }

    @Test
    void rejectsEverythingWhenConfiguredTokenIsBlank() {
        CollectorTokenVerifier verifier = new CollectorTokenVerifier("  ");
        assertFalse(verifier.isValid("  "));
        assertFalse(verifier.isValid("secret-token"));
    }
}
