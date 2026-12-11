/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.config;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Hides the upstream built-in definitions of plugins that ASG replaces with its own builds.
 *
 * <p>The console plugin market merges built-in definitions with custom CRs, so a replaced plugin appears twice.
 * Only the list endpoint is filtered; the built-in definitions themselves stay untouched so existing references and
 * version lookups keep working. Reflection is used deliberately: the console DTOs live in the upstream console module,
 * which the extension does not compile against.
 */
@ControllerAdvice
public class BuiltinPluginListAdvice implements ResponseBodyAdvice<Object> {

    private static final Logger log = LoggerFactory.getLogger(BuiltinPluginListAdvice.class);

    private static final String LIST_CONTROLLER = "com.alibaba.higress.console.controller.WasmPluginsController";
    private static final String LIST_METHOD = "list";

    // Only hide built-ins that collide with an ASG plugin of the same name (ai-pii-guard).
    // The data-masking plugin is named asg-data-masking, so the built-in ai-data-masking
    // is a distinct entry and stays visible in the plugin market.
    private static final Set<String> HIDDEN_BUILTIN_PLUGINS =
        new HashSet<>(Arrays.asList("ai-pii-guard"));

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        Method method = returnType.getMethod();
        return method != null && LIST_METHOD.equals(method.getName())
            && LIST_CONTROLLER.equals(method.getDeclaringClass().getName());
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
        Class<? extends HttpMessageConverter<?>> selectedConverterType, ServerHttpRequest request,
        ServerHttpResponse response) {
        if (body == null) {
            return body;
        }
        try {
            Method getData = body.getClass().getMethod("getData");
            Object rawData = getData.invoke(body);
            if (!(rawData instanceof List)) {
                return body;
            }
            List<?> plugins = (List<?>) rawData;
            List<Object> visible = new ArrayList<Object>(plugins.size());
            int removed = 0;
            for (Object plugin : plugins) {
                if (isHiddenBuiltin(plugin)) {
                    removed++;
                } else {
                    visible.add(plugin);
                }
            }
            if (removed == 0) {
                return body;
            }
            // Response<T>.data erases to Object, so the setter is setData(Object), not setData(List).
            // Find the setter by name and invoke it with the filtered list regardless of erasure.
            findSetter(body.getClass(), "setData").invoke(body, visible);
            Method getTotal = findMethod(body.getClass(), "getTotal");
            Method setTotal = findMethod(body.getClass(), "setTotal", Integer.class);
            if (getTotal != null && setTotal != null) {
                Object total = getTotal.invoke(body);
                if (total instanceof Integer) {
                    setTotal.invoke(body, ((Integer) total) - removed);
                }
            }
        } catch (ReflectiveOperationException e) {
            log.warn("Failed to filter built-in plugin list; leaving response unchanged", e);
        }
        return body;
    }

    private static boolean isHiddenBuiltin(Object plugin) throws ReflectiveOperationException {
        if (plugin == null) {
            return false;
        }
        Method getBuiltIn = findMethod(plugin.getClass(), "getBuiltIn");
        Method getName = findMethod(plugin.getClass(), "getName");
        if (getBuiltIn == null || getName == null) {
            return false;
        }
        Object name = getName.invoke(plugin);
        return Boolean.TRUE.equals(getBuiltIn.invoke(plugin))
            && name != null && HIDDEN_BUILTIN_PLUGINS.contains(name.toString());
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        try {
            return type.getMethod(name, parameterTypes);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /** Find a single-arg public setter by name, ignoring generic type erasure of its parameter. */
    private static Method findSetter(Class<?> type, String name) throws NoSuchMethodException {
        for (Method method : type.getMethods()) {
            if (name.equals(method.getName()) && method.getParameterCount() == 1) {
                return method;
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }
}
