/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 校验数据面采集器与插件携带的 {@code X-Collector-Token} 请求头。
 *
 * <p>令牌由 {@code asg.collector-token} 配置（Helm 注入 {@code ASG_COLLECTOR_TOKEN}）。</p>
 */
@Component
public class CollectorTokenVerifier {

    private final String collectorToken;

    public CollectorTokenVerifier(@Value("${asg.collector-token:wnt-asg-collector-2026}") String collectorToken) {
        this.collectorToken = collectorToken;
    }

    public boolean isValid(String token) {
        return StringUtils.isNotBlank(collectorToken) && collectorToken.equals(token);
    }
}
