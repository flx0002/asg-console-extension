/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.higress.sdk.service.WasmPluginInstanceService;
import com.alibaba.higress.sdk.service.ai.AiRouteService;
import com.alibaba.higress.sdk.service.consumer.ConsumerService;
import com.alibaba.higress.sdk.service.kubernetes.KubernetesClientService;
import com.asg.console.extension.repository.AiShadowAuthorizedDomainRepository;
import com.asg.console.extension.repository.AiShadowDetectEventRepository;

import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.models.V1ConfigMap;
import io.kubernetes.client.openapi.models.V1ObjectMeta;

/**
 * AiRoute 鉴权快照同步（syncAuthSnapshot）单元测试。
 *
 * <p>覆盖：快照字段写入规则（enabled 恒 true、消费者过滤哨兵/匿名占位并去重、其余字段原样保留）、
 * ConfigMap 缺失/结构异常时跳过且不写坏、409 冲突重读重试、非法 resourceName 不触发读写。
 * 入口方法（授权/模式/对账）的接线由 8.33 集成验收覆盖（方案 §七），此处只锁定核心写入规则。
 */
class AiShadowSnapshotSyncTest {

    private static final String ROUTE_RESOURCE = "ai-route-ai-router.internal";
    private static final String CM_NAME = "ai-route-ai-router";

    private KubernetesClientService kubernetesClientService;
    private AiShadowServiceImpl service;

    @BeforeEach
    void setUp() {
        kubernetesClientService = mock(KubernetesClientService.class);
        service = new AiShadowServiceImpl(mock(WasmPluginInstanceService.class),
            mock(ConsumerService.class), mock(AiRouteService.class), "http://localhost:9090/prometheus",
            mock(AuditChainService.class), mock(AiShadowDnsPolicyService.class),
            mock(AiShadowDetectEventRepository.class), mock(AiShadowAuthorizedDomainRepository.class),
            kubernetesClientService);
    }

    private V1ConfigMap configMapWith(String dataJson) {
        Map<String, String> data = new HashMap<>();
        if (dataJson != null) {
            data.put("data", dataJson);
        }
        return new V1ConfigMap().metadata(new V1ObjectMeta().name(CM_NAME)).data(data);
    }

    private String routeDefinitionJson() {
        JSONObject route = new JSONObject();
        route.put("name", "ai-router");
        route.put("domains", Collections.emptyList());
        JSONObject pathPredicate = new JSONObject();
        pathPredicate.put("matchType", "PRE");
        pathPredicate.put("matchValue", "/v1");
        route.put("pathPredicate", pathPredicate);
        JSONObject authConfig = new JSONObject();
        authConfig.put("enabled", false);
        authConfig.put("allowedCredentialTypes", null);
        authConfig.put("allowedConsumers", Collections.emptyList());
        route.put("authConfig", authConfig);
        return route.toJSONString();
    }

    @Test
    void writesEnabledAndFilteredConsumersWhileKeepingOtherFields() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(routeDefinitionJson()));

        service.syncAuthSnapshot(ROUTE_RESOURCE,
            Arrays.asList("test_dd", "__asg_default_deny__", "none", "test_dd", "张三"), true);

        ArgumentCaptor<V1ConfigMap> captor = ArgumentCaptor.forClass(V1ConfigMap.class);
        verify(kubernetesClientService, times(1)).replaceConfigMap(captor.capture());
        JSONObject route = JSON.parseObject(captor.getValue().getData().get("data"));
        JSONObject authConfig = route.getJSONObject("authConfig");
        assertEquals(true, authConfig.getBoolean("enabled"));
        List<Object> consumers = new ArrayList<>(authConfig.getJSONArray("allowedConsumers"));
        assertEquals(Arrays.asList("test_dd", "张三"), consumers);
        // 其余字段原样保留
        assertEquals("ai-router", route.getString("name"));
        assertEquals("/v1", route.getJSONObject("pathPredicate").getString("matchValue"));
    }

    @Test
    void skipsWhenConfigMapMissing() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(null);

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), true);

        verify(kubernetesClientService, never()).replaceConfigMap(any());
    }

    @Test
    void skipsWhenDataKeyMissing() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(null));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), true);

        verify(kubernetesClientService, never()).replaceConfigMap(any());
    }

    @Test
    void skipsWhenJsonInvalid() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith("not-a-json"));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), true);

        verify(kubernetesClientService, never()).replaceConfigMap(any());
    }

    @Test
    void retriesOnConflictThenSucceeds() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(routeDefinitionJson()));
        when(kubernetesClientService.replaceConfigMap(any()))
            .thenThrow(new ApiException(409, "Conflict"))
            .thenReturn(configMapWith(routeDefinitionJson()));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), true);

        // 409 后重读并重试，最终成功 -> 共 2 次写入尝试、2 次读取
        verify(kubernetesClientService, times(2)).replaceConfigMap(any());
        verify(kubernetesClientService, times(2)).readConfigMap(CM_NAME);
    }

    @Test
    void givesUpAfterMaxRetriesOnPersistentConflict() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(routeDefinitionJson()));
        when(kubernetesClientService.replaceConfigMap(any())).thenThrow(new ApiException(409, "Conflict"));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), true);

        verify(kubernetesClientService, times(3)).replaceConfigMap(any());
    }

    @Test
    void ignoresNonAiRouteResourceName() throws Exception {
        service.syncAuthSnapshot("some-other-resource", Collections.singletonList("test_dd"), true);

        verify(kubernetesClientService, never()).readConfigMap(anyString());
        verify(kubernetesClientService, never()).replaceConfigMap(any());
    }

    @Test
    void writesEmptyConsumerListForDefaultDeny() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(routeDefinitionJson()));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.emptyList(), true);

        ArgumentCaptor<V1ConfigMap> captor = ArgumentCaptor.forClass(V1ConfigMap.class);
        verify(kubernetesClientService).replaceConfigMap(captor.capture());
        JSONObject authConfig = JSON.parseObject(captor.getValue().getData().get("data"))
            .getJSONObject("authConfig");
        assertTrue(authConfig.getBoolean("enabled"));
        assertNotNull(authConfig.getJSONArray("allowedConsumers"));
        assertTrue(authConfig.getJSONArray("allowedConsumers").isEmpty());
    }

    @Test
    void writesDisabledStateWhenInstanceDisabled() throws Exception {
        when(kubernetesClientService.readConfigMap(CM_NAME)).thenReturn(configMapWith(routeDefinitionJson()));

        service.syncAuthSnapshot(ROUTE_RESOURCE, Collections.singletonList("test_dd"), false);

        ArgumentCaptor<V1ConfigMap> captor = ArgumentCaptor.forClass(V1ConfigMap.class);
        verify(kubernetesClientService).replaceConfigMap(captor.capture());
        JSONObject authConfig = JSON.parseObject(captor.getValue().getData().get("data"))
            .getJSONObject("authConfig");
        // 禁用实例上的授权是预配名单：快照必须跟随 false，不得写成"开"
        assertEquals(false, authConfig.getBoolean("enabled"));
        assertEquals("test_dd", authConfig.getJSONArray("allowedConsumers").getString(0));
    }
}
