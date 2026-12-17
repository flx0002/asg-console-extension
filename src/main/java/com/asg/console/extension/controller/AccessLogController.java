/*
 * Copyright (c) 2022-2024 Alibaba Group Holding Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.asg.console.extension.controller;

import java.io.IOException;
import java.util.Map;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletResponse;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.asg.console.extension.controller.dto.Response;
import com.asg.console.extension.controller.util.ControllerUtil;
import com.asg.console.extension.service.AccessLogService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * 会话日志（全量访问留痕）查询与导出接口。
 *
 * <p>数据来源为旁路采集器写入 Loki 的全量 access log，与安全事件页（MySQL agent_audit_log）
 * 完全隔离。二者通过 request_id 关联。</p>
 */
@RestController("AccessLogController")
@RequestMapping("/v1/access-logs")
@Tag(name = "Access Log APIs")
public class AccessLogController {

    private AccessLogService accessLogService;

    @Resource
    public void setAccessLogService(AccessLogService accessLogService) {
        this.accessLogService = accessLogService;
    }

    @GetMapping
    @Operation(summary = "Query full access/session logs from Loki")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "Success")})
    public ResponseEntity<Response<Map<String, Object>>> queryAccessLogs(
        @RequestParam(value = "startMs", required = false) Long startMs,
        @RequestParam(value = "endMs", required = false) Long endMs,
        @RequestParam(value = "requestId", required = false) String requestId,
        @RequestParam(value = "sourceIp", required = false) String sourceIp,
        @RequestParam(value = "authority", required = false) String authority,
        @RequestParam(value = "method", required = false) String method,
        @RequestParam(value = "path", required = false) String path,
        @RequestParam(value = "responseCode", required = false) String responseCode,
        @RequestParam(value = "keyword", required = false) String keyword) {
        return ControllerUtil.buildResponseEntity(accessLogService.query(
            startMs, endMs, requestId, sourceIp, authority, method, path, responseCode, keyword));
    }

    @GetMapping("/export")
    @Operation(summary = "Export access/session logs as JSON or CSV")
    public void exportAccessLogs(
        @RequestParam(value = "startMs", required = false) Long startMs,
        @RequestParam(value = "endMs", required = false) Long endMs,
        @RequestParam(value = "requestId", required = false) String requestId,
        @RequestParam(value = "sourceIp", required = false) String sourceIp,
        @RequestParam(value = "authority", required = false) String authority,
        @RequestParam(value = "method", required = false) String method,
        @RequestParam(value = "path", required = false) String path,
        @RequestParam(value = "responseCode", required = false) String responseCode,
        @RequestParam(value = "keyword", required = false) String keyword,
        @RequestParam(value = "format", defaultValue = "json") String format,
        HttpServletResponse response) throws IOException {
        if (!"csv".equalsIgnoreCase(format) && !"json".equalsIgnoreCase(format)) {
            format = "json";
        }
        accessLogService.export(startMs, endMs, requestId, sourceIp, authority, method, path,
            responseCode, keyword, format, response);
    }
}
