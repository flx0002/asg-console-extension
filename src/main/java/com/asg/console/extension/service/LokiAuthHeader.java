package com.asg.console.extension.service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 为 Loki 访问生成 HTTP Basic Auth 头。
 *
 * <p>用户名/密码分别来自环境变量 {@code ASG_LOKI_USER} / {@code ASG_LOKI_PASSWORD}。
 * 任一为空时返回 {@code null}，调用方不设置 Authorization 头——兼容未开启鉴权的 Loki，
 * 也便于回退。租户头 X-Scope-OrgID 由前置鉴权代理固定注入，不在此处设置。</p>
 */
public final class LokiAuthHeader {

    public static final String USER_ENV = "ASG_LOKI_USER";
    public static final String PASS_ENV = "ASG_LOKI_PASSWORD";

    private LokiAuthHeader() {
    }

    /** 从环境变量读取凭据；任一为空返回 null。 */
    public static String basicAuth() {
        return basicAuth(System.getenv(USER_ENV), System.getenv(PASS_ENV));
    }

    /** 配置了用户名与密码时返回 {@code Basic <base64>}，否则返回 null。 */
    public static String basicAuth(String user, String pass) {
        if (user == null || user.trim().isEmpty() || pass == null || pass.isEmpty()) {
            return null;
        }
        String token = Base64.getEncoder().encodeToString(
            (user.trim() + ":" + pass).getBytes(StandardCharsets.UTF_8));
        return "Basic " + token;
    }
}
