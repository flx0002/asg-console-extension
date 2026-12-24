/*
 * Copyright (c) 2026 WntASG Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package com.asg.console.extension.kb;

import java.util.Locale;

import javax.servlet.http.HttpServletRequest;

import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 按当前请求的 Accept-Language 选择对外文案，兼容无请求上下文（后台/单测）时默认中文。 */
public final class I18nMessage {

    private I18nMessage() {
    }

    public static boolean isEnglish() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes)) {
            return false;
        }
        HttpServletRequest req = ((ServletRequestAttributes) attrs).getRequest();
        String lang = req.getHeader("Accept-Language");
        return lang != null && lang.toLowerCase(Locale.ROOT).startsWith("en");
    }

    public static String zh(String zh, String en) {
        return isEnglish() ? en : zh;
    }

    /** 在线更新错误文案中的资源标签：中文「词库」对应英文 "Compliance Lexicon"。 */
    public static String label(String label) {
        return isEnglish() && "词库".equals(label) ? "Compliance Lexicon" : label;
    }
}
