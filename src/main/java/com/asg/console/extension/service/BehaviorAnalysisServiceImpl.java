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
package com.asg.console.extension.service;

import com.asg.console.extension.util.RedisClients;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import lombok.extern.slf4j.Slf4j;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.ScanParams;
import redis.clients.jedis.ScanResult;
import redis.clients.jedis.Transaction;
import redis.clients.jedis.Tuple;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.SetParams;

/**
 * 行为分析服务实现（方案 5.3 / 5.4）
 *
 * 画像与基线采用增量时间窗口 + Lua 原子合并，禁止全量 SCAN 审计日志。
 * 数值字段下推 Lua 原子合并（解决并发 Lost Update），JSON 频次字段 Java 端合并（容忍最终一致）。
 */
@Slf4j
public class BehaviorAnalysisServiceImpl implements BehaviorAnalysisService {

    // ===== Redis Key 前缀 =====
    private static final String CONFIG_KEY = "agent_behavior:config";
    private static final String PROFILE_USER_PREFIX = "agent_behavior:profile:user:";
    private static final String PROFILE_AGENT_PREFIX = "agent_behavior:profile:agent:";
    private static final String BASELINE_PREFIX = "agent_behavior:baseline:";
    private static final String KNOWN_IPS_PREFIX = "agent_behavior:knownips:";
    // knownips 存量首刷分页参数: 每页 1000, 上限 50000(逆序=保新弃旧), 消除一次性全窗口大 pipeline
    private static final int KNOWN_IPS_SEED_PAGE = 1000;
    private static final int KNOWN_IPS_SEED_MAX = 50000;
    private static final String AUDIT_USER_INDEX_PREFIX = "agent_audit:user:";
    private static final String AUDIT_AGENT_INDEX_PREFIX = "agent_audit:agent:";
    private static final String AUDIT_LOG_PREFIX = "agent_audit_log:";
    private static final String UNTRUSTED_BUCKET_KEY = "agent_audit:user:untrusted_anonymous";
    private static final String ALERT_KEY_PREFIX = "agent_behavior:alert:";
    private static final String ALERTS_ZSET_KEY = "agent_behavior:alerts:zset";
    private static final String ALERTS_USER_ZSET_PREFIX = "agent_behavior:alerts:user:";
    private static final String ALERTS_AGENT_ZSET_PREFIX = "agent_behavior:alerts:agent:";
    private static final String ALERTS_STATUS_ZSET_PREFIX = "agent_behavior:alerts:status:";
    // risk_type/risk_level 无独立 ZSET 索引, 只能扫描索引后过滤; 单次查询最多扫描以下条数, 规避大索引拖慢接口
    private static final int ALERT_FILTER_SCAN_BATCH = 500;
    private static final int ALERT_FILTER_SCAN_MAX = 5000;
    // 处置: note 服务端上限(前端 500 字仅约束界面), 黑名单 TTL 区间与前端输入框一致
    private static final int DISPOSITION_NOTE_MAX = 500;
    private static final int BLACKLIST_TTL_MIN = 60;
    private static final int BLACKLIST_TTL_MAX = 365 * 86400;
    private static final String DISPOSITION_SEEN_USER_PREFIX = "agent_behavior:disposition_seen:user:";
    private static final String DISPOSITION_SEEN_AGENT_PREFIX = "agent_behavior:disposition_seen:agent:";
    private static final String DEDUP_KEY_PREFIX = "agent_behavior:dedup:";
    private static final String BLACKLIST_USER_PREFIX = "agent_behavior:blacklist:user:";
    private static final String BLACKLIST_AGENT_PREFIX = "agent_behavior:blacklist:agent:";
    private static final String WHITELIST_USER_PREFIX = "agent_behavior:whitelist:user:";
    private static final String WHITELIST_AGENT_PREFIX = "agent_behavior:whitelist:agent:";
    private static final String RULE_CHANGES_ZSET_KEY = "agent_behavior:rule_changes:zset";
    private static final String CALLERS_WINDOW_PREFIX = "agent_behavior:callers:";
    private static final String PROFILE_PROCESSED_USER_PREFIX = "agent_behavior:profile:processed:user:";
    private static final String PROFILE_PROCESSED_AGENT_PREFIX = "agent_behavior:profile:processed:agent:";
    private static final String SESSION_META_PREFIX = "agent_session:";
    private static final String SESSION_META_SUFFIX = ":meta";
    private static final int DEFAULT_BLACKLIST_TTL = 7 * 86400;
    private static final int WHITELIST_DEFAULT_TTL = 7 * 86400;
    private static final int RULE_CHANGES_TTL = 90 * 86400;
    private static final int DEDUP_DEFAULT_TTL = 300;
    // 会话滑动续期：最后一次命中后 30min 无活动才算会话结束。
    // alert_dedup_mode=fixed 可一键回退到固定窗口行为（无需改代码/重启）。
    private static final int DEDUP_DEFAULT_IDLE_SECONDS = 1800;
    private static final int RISK_DETECTION_WINDOW_MS = 120000; // 检测窗口 120s（2 倍调度周期，避免遗漏）
    private static final int PROFILE_BUILD_LOOKBACK_MS = 120000; // 覆盖审计日志兜底采集延迟

    // ===== RuleFeedbackTask 阈值（方案 9.2） =====
    private static final double FP_RATE_AUTO_ADJUST = 0.30; // 误报率 >30% 自动上调阈值
    private static final double FP_RATE_MANUAL_REVIEW = 0.50; // 误报率 >50% 标记待人工复核
    private static final double THRESHOLD_INCREASE_FACTOR = 1.20; // 阈值倍率 ×1.2（绝对阈值提高 20%）
    private static final int RULE_FEEDBACK_MIN_SAMPLES = 5; // 单规则样本下限

    // ===== 默认配置 =====
    private static final int PROFILE_TTL = 7 * 86400;
    private static final int BASELINE_TTL = 30 * 86400;
    private static final int ALERT_TTL = 90 * 86400;
    private static final int DEFAULT_MIN_SAMPLES = 10;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;
    private static final double DEFAULT_EMA_ALPHA = 0.1;
    private static final int SCAN_BATCH_SIZE = 200;
    private static final int MAX_SCAN_KEYS = 10000;

    // ===== 统计聚合 =====
    // 分项统计必须覆盖区间内全量告警: 逆序分页 + 管道批量读哈希, 避免只聚合一页样本导致分项之和与总数不符
    private static final int STATS_AGG_BATCH = 500;
    private static final int STATS_AGG_MAX = 20000;
    // 索引回收单轮上限, 避免一次清理阻塞 Redis
    private static final int INDEX_REAP_MAX = 2000;
    private static final String[] ALERT_STATUSES = {"open", "resolved", "acknowledged", "false_positive"};
    // 身份未解析的聚合桶: 计入告警数, 但不进 Top 排行(否则全部匿名流量塌陷成一行)
    private static final Set<String> UNRESOLVED_IDENTITIES =
        new HashSet<>(java.util.Arrays.asList("anonymous", "untrusted_anonymous"));
    // 时间线默认窗口上限: 与告警哈希 TTL 同量级, 更早数据已无实体
    private static final long TIMELINE_MAX_SPAN_MS = 90L * 86400000L;
    // 趋势分级序列的展示顺序：严重度降序，取值与告警列表的 risk_level 一致
    private static final List<String> ALERT_LEVEL_ORDER =
        java.util.Arrays.asList("critical", "high", "medium", "low");

    // ===== Lua 脚本：原子合并画像数值字段（方案 5.3） =====
    // ARGV 格式：ttl, field1, delta1, field2, delta2, ...
    // 特殊处理：sum_risk_score 累加后联动更新 avg_risk_score
    private static final String LUA_MERGE_PROFILE_NUMERIC =
        "local key = KEYS[1]\n" +
        "local ttl = tonumber(ARGV[1])\n" +
        "local i = 2\n" +
        "while i <= #ARGV do\n" +
        "  local field = ARGV[i]\n" +
        "  local delta = tonumber(ARGV[i+1]) or 0\n" +
        "  if delta ~= 0 then\n" +
        "    local old = tonumber(redis.call('HGET', key, field) or '0') or 0\n" +
        "    redis.call('HSET', key, field, tostring(old + delta))\n" +
        "  end\n" +
        "  i = i + 2\n" +
        "end\n" +
        "-- 联动计算 avg_risk_score = sum_risk_score / total_requests\n" +
        "-- 智能体画像用 total_calls（无 total_requests），此处回退读取保证两者均可算出均分\n" +
        "local sumRisk = tonumber(redis.call('HGET', key, 'sum_risk_score') or '0') or 0\n" +
        "local totalReq = tonumber(redis.call('HGET', key, 'total_requests') or '0') or 0\n" +
        "if totalReq == 0 then\n" +
        "  totalReq = tonumber(redis.call('HGET', key, 'total_calls') or '0') or 0\n" +
        "end\n" +
        "if totalReq > 0 then\n" +
        "  redis.call('HSET', key, 'avg_risk_score', tostring(sumRisk / totalReq))\n" +
        "end\n" +
        "redis.call('EXPIRE', key, ttl)\n" +
        "return 'OK'";

    // ===== Lua 脚本：EMA 合并基线数值字段（方案 5.4） =====
    // ARGV 格式：alpha, ttl, field1, newValue1, field2, newValue2, ...
    // 计算：new = old * (1-alpha) + newValue * alpha
    private static final String LUA_EMA_MERGE_BASELINE =
        "local key = KEYS[1]\n" +
        "local alpha = tonumber(ARGV[1])\n" +
        "local ttl = tonumber(ARGV[2])\n" +
        "local i = 3\n" +
        "while i <= #ARGV do\n" +
        "  local field = ARGV[i]\n" +
        "  local newVal = tonumber(ARGV[i+1]) or 0\n" +
        "  local old = tonumber(redis.call('HGET', key, field) or '0') or 0\n" +
        "  local merged = old * (1 - alpha) + newVal * alpha\n" +
        "  redis.call('HSET', key, field, tostring(merged))\n" +
        "  i = i + 2\n" +
        "end\n" +
        "-- sample_count 累加（非 EMA）\n" +
        "local oldCount = tonumber(redis.call('HGET', key, 'sample_count') or '0') or 0\n" +
        "local newCount = tonumber(ARGV[#ARGV]) or 0\n" +
        "redis.call('HSET', key, 'sample_count', tostring(oldCount + newCount))\n" +
        "redis.call('HSET', key, 'last_build_at', ARGV[#ARGV - 1])\n" +
        "redis.call('EXPIRE', key, ttl)\n" +
        "return 'OK'";

    // ===== Lua 脚本：初始化基线（冷启动，方案 5.4） =====
    // ARGV 格式：ttl, field1, value1, field2, value2, ...
    private static final String LUA_INIT_BASELINE =
        "local key = KEYS[1]\n" +
        "local ttl = tonumber(ARGV[1])\n" +
        "local i = 2\n" +
        "while i <= #ARGV do\n" +
        "  redis.call('HSET', key, ARGV[i], ARGV[i+1])\n" +
        "  i = i + 2\n" +
        "end\n" +
        "redis.call('EXPIRE', key, ttl)\n" +
        "return 'OK'";

    // ===== Lua 脚本：原子更新告警 risk_score（方案 10.5） =====
    // 仅当 new_score > old_score 时更新，evidence 追加覆盖
    private static final String LUA_UPDATE_ALERT_SCORE =
        "local key = KEYS[1]\n" +
        "local old = tonumber(redis.call('HGET', key, 'risk_score') or '0') or 0\n" +
        "local newScore = tonumber(ARGV[1]) or 0\n" +
        "if newScore > old then\n" +
        "  redis.call('HMSET', key, 'risk_score', ARGV[1], 'evidence', ARGV[2])\n" +
        "  return 1\n" +
        "end\n" +
        "return 0";

    private final String redisHost;
    private final int redisPort;

    public BehaviorAnalysisServiceImpl(String redisHost, int redisPort) {
        this.redisHost = redisHost != null ? redisHost : "redis-stack-server.higress-system.svc.cluster.local";
        this.redisPort = redisPort > 0 ? redisPort : 6379;
    }

    private Jedis createJedis() {
        return RedisClients.open(redisHost, redisPort);
    }

    /**
     * 合并 KEYS 与 ARGV 为单个 String[]，供 jedis.eval(script, keyCount, String...) 使用。
     * Jedis 的 eval varargs 期望单个数组（前 keyCount 个为 KEYS，其余为 ARGV）。
     */
    private static String[] evalArgs(String key, List<String> args) {
        String[] params = new String[args.size() + 1];
        params[0] = key;
        for (int i = 0; i < args.size(); i++) {
            params[i + 1] = args.get(i);
        }
        return params;
    }

    // ==================== 配置管理 ====================

    @Override
    public Map<String, Object> getConfig() {
        try (Jedis jedis = createJedis()) {
            Map<String, String> config = jedis.hgetAll(CONFIG_KEY);
            if (config.isEmpty()) {
                return getDefaultConfig();
            }
            return new LinkedHashMap<>(config);
        } catch (JedisConnectionException e) {
            log.error("Failed to connect to Redis: {}:{}", redisHost, redisPort, e);
            return getDefaultConfig();
        }
    }

    @Override
    public void updateConfig(Map<String, Object> config) {
        try (Jedis jedis = createJedis()) {
            String versionStr = jedis.hget(CONFIG_KEY, "config_version");
            long version = 0;
            if (versionStr != null) {
                try {
                    version = Long.parseLong(versionStr);
                } catch (NumberFormatException e) {
                    version = 0;
                }
            }
            version++;
            Map<String, String> fields = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : config.entrySet()) {
                // 准入目录: 允许管理端直接传 JSON 数组(自然写法), 统一归一化为 JSON 字符串;
                // 非法值抛 IllegalArgumentException 由 Controller 转 400, 避免"写入成功但规则静默关闭"。
                if ("global_whitelisted_models".equals(entry.getKey())
                    || "global_whitelisted_tools".equals(entry.getKey())) {
                    fields.put(entry.getKey(), normalizeAdmissionConfig(entry.getKey(), entry.getValue()));
                } else {
                    fields.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
            fields.put("config_version", String.valueOf(version));
            jedis.hmset(CONFIG_KEY, fields);
        } catch (JedisConnectionException e) {
            log.error("Failed to connect to Redis", e);
        }
    }

    private Map<String, Object> getDefaultConfig() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("enabled", "true");
        defaults.put("analysis_interval_seconds", "60");
        defaults.put("baseline_interval_seconds", "3600");
        defaults.put("baseline_min_samples", String.valueOf(DEFAULT_MIN_SAMPLES));
        defaults.put("baseline_ema_alpha", String.valueOf(DEFAULT_EMA_ALPHA));
        defaults.put("alert_retention_days", "90");
        defaults.put("profile_retention_days", "7");
        defaults.put("alert_dedup_window_seconds", "300");
        defaults.put("alert_dedup_mode", "sliding");
        defaults.put("alert_dedup_idle_seconds", String.valueOf(DEDUP_DEFAULT_IDLE_SECONDS));
        defaults.put("timezone", "Asia/Shanghai");
        defaults.put("absolute_token_threshold", "1000000");
        defaults.put("absolute_step_threshold", "200");
        defaults.put("absolute_request_threshold", "500");
        defaults.put("config_version", "0");
        return defaults;
    }

    private String getConfigValue(Jedis jedis, String field, String def) {
        String v = jedis.hget(CONFIG_KEY, field);
        return v != null ? v : def;
    }

    private static int parsePositiveInt(String raw, int def) {
        try {
            int v = Integer.parseInt(raw);
            return v > 0 ? v : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ==================== 画像查询 ====================

    @Override
    public Map<String, Object> getUserProfile(String userId) {
        return getHashAsMap(PROFILE_USER_PREFIX + userId);
    }

    @Override
    public Map<String, Object> getAgentProfile(String agentId) {
        return getHashAsMap(PROFILE_AGENT_PREFIX + agentId);
    }

    @Override
    public List<Map<String, Object>> listUserProfiles(int page, int pageSize) {
        return listHashProfiles(PROFILE_USER_PREFIX, page, pageSize);
    }

    @Override
    public List<Map<String, Object>> listAgentProfiles(int page, int pageSize) {
        return listHashProfiles(PROFILE_AGENT_PREFIX, page, pageSize);
    }

    private Map<String, Object> getHashAsMap(String key) {
        try (Jedis jedis = createJedis()) {
            Map<String, String> data = jedis.hgetAll(key);
            if (data.isEmpty()) {
                return Collections.emptyMap();
            }
            // 续期 TTL（方案 3.3.1：每次访问自动续期）
            jedis.expire(key, PROFILE_TTL);
            return new LinkedHashMap<>(data);
        } catch (JedisConnectionException e) {
            log.error("Failed to connect to Redis", e);
            return Collections.emptyMap();
        }
    }

    private List<Map<String, Object>> listHashProfiles(String prefix, int page, int pageSize) {
        List<Map<String, Object>> profiles = new ArrayList<>();
        try (Jedis jedis = createJedis()) {
            ScanParams scanParams = new ScanParams().match(prefix + "*").count(SCAN_BATCH_SIZE);
            String cursor = ScanParams.SCAN_POINTER_START;
            List<String> keys = new ArrayList<>();
            do {
                ScanResult<String> scanResult = jedis.scan(cursor, scanParams);
                keys.addAll(scanResult.getResult());
                if (keys.size() >= MAX_SCAN_KEYS) {
                    break;
                }
                cursor = scanResult.getCursor();
            } while (!ScanParams.SCAN_POINTER_START.equals(cursor));

            // 分页
            int start = (page - 1) * pageSize;
            int end = Math.min(start + pageSize, keys.size());
            if (start >= keys.size()) {
                return Collections.emptyList();
            }
            List<String> pageKeys = keys.subList(start, end);

            // Pipeline 批量 HGETALL
            Pipeline pipeline = jedis.pipelined();
            List<Response<Map<String, String>>> responses = new ArrayList<>();
            for (String key : pageKeys) {
                responses.add(pipeline.hgetAll(key));
            }
            pipeline.sync();
            for (int i = 0; i < responses.size(); i++) {
                Map<String, String> data = responses.get(i).get();
                if (!data.isEmpty()) {
                    Map<String, Object> profile = new LinkedHashMap<>(data);
                    profile.put("entity_id", pageKeys.get(i).substring(prefix.length()));
                    profiles.add(profile);
                }
            }
        } catch (JedisConnectionException e) {
            log.error("Failed to connect to Redis", e);
        }
        return profiles;
    }

    // ==================== 基线查询 ====================

    @Override
    public Map<String, Object> getBaseline(String entityType, String entityId) {
        return getHashAsMap(BASELINE_PREFIX + entityType + ":" + entityId);
    }

    @Override
    public void rebuildBaseline(String entityType, String entityId) {
        try (Jedis jedis = createJedis()) {
            rebuildBaselineForEntity(jedis, entityType, entityId);
        } catch (JedisConnectionException e) {
            log.error("Failed to connect to Redis", e);
        }
    }

    // ==================== 画像构建（定时任务，方案 5.3） ====================

    @Override
    public void rebuildProfiles() {
        try (Jedis jedis = createJedis()) {
            long lastBuildAt = loadWatermark(jedis, "profile_build_at");
            long now = System.currentTimeMillis();
            long fromScore = profileBuildFromScore(lastBuildAt);
            long toScore = now * 1000 + 999;

            // 1. 构建用户画像
            int profileFailed = 0;   // 逐实体隔离下失败计数: >0 则不前移全局水位, 保证下轮补建(防系统性故障被静默掩盖)
            Set<String> userIndexKeys = scanKeys(jedis, AUDIT_USER_INDEX_PREFIX + "*");
            for (String indexKey : userIndexKeys) {
                // 跳过未信任聚合桶（不为伪造身份建画像）
                if (UNTRUSTED_BUCKET_KEY.equals(indexKey)) {
                    continue;
                }
                String userId = indexKey.substring(AUDIT_USER_INDEX_PREFIX.length());
                // 逐实体容错隔离: 单实体画像异常只跳过该实体, 不中断整批(画像为尽力而为滑窗, 全局水位仍可前移)
                try {
                    buildUserProfile(jedis, userId, indexKey, fromScore, toScore);
                } catch (JedisConnectionException ce) {
                    throw ce;   // 连接类异常上抛中止整批: 外层 catch 接手, 水位不前移, 下轮重放积压窗口(避免坏 socket 逐实体空转)
                } catch (Exception e) {
                    profileFailed++;
                    log.error("buildUserProfile failed for user={}, skip and continue", userId, e);
                }
            }

            // 2. 构建智能体画像
            Set<String> agentIndexKeys = scanKeys(jedis, AUDIT_AGENT_INDEX_PREFIX + "*");
            for (String indexKey : agentIndexKeys) {
                String agentId = indexKey.substring(AUDIT_AGENT_INDEX_PREFIX.length());
                try {
                    buildAgentProfile(jedis, agentId, indexKey, fromScore, toScore);
                } catch (JedisConnectionException ce) {
                    throw ce;
                } catch (Exception e) {
                    profileFailed++;
                    log.error("buildAgentProfile failed for agent={}, skip and continue", agentId, e);
                }
            }

            // 3. 更新水位线
            // 水位门控: 仅当本轮无逐实体失败时才前移全局水位, 否则冻结待下轮补建(与基线每实体水位的 fail-safe 语义对齐)
            if (profileFailed == 0) {
                saveWatermark(jedis, "profile_build_at", now);
                log.info("rebuildProfiles completed, users={}, agents={}", userIndexKeys.size(), agentIndexKeys.size());
            } else {
                log.warn("rebuildProfiles held watermark, {} entities failed (users={}, agents={})",
                    profileFailed, userIndexKeys.size(), agentIndexKeys.size());
            }
        } catch (JedisConnectionException e) {
            log.error("rebuildProfiles failed: Redis connection error", e);
        } catch (Exception e) {
            log.error("rebuildProfiles failed", e);
        }
    }

    private void buildUserProfile(Jedis jedis, String userId, String indexKey,
        long fromScore, long toScore) {
        // 增量拉取审计日志（ZRANGEBYSCORE，禁止 SCAN）
        Set<String> eventIds = jedis.zrangeByScore(indexKey, fromScore, toScore);
        if (eventIds.isEmpty()) {
            return;
        }
        List<JSONObject> logs = batchGetFreshProfileLogs(jedis, PROFILE_PROCESSED_USER_PREFIX + userId, eventIds);
        if (logs.isEmpty()) {
            return;
        }

        String profileKey = PROFILE_USER_PREFIX + userId;
        long now = System.currentTimeMillis();

        // 聚合数值字段
        long totalRequests = logs.size();
        long totalTokens = 0;
        long totalViolations = 0;
        long totalEventCount = 0;
        long degradeCount = 0;
        long sumRiskScore = 0;
        long maxRiskScore = 0;
        Set<String> sessionIds = new java.util.HashSet<>();
        Map<String, Integer> modelFreq = new HashMap<>();
        Map<String, Integer> toolFreq = new HashMap<>();
        Map<String, Integer> agentFreq = new HashMap<>();
        Map<String, Integer> ipFreq = new HashMap<>();
        int[] hourCounts = new int[24];

        for (JSONObject log : logs) {
            totalTokens += log.getLongValue("input_token") + log.getLongValue("output_token");
            sumRiskScore += log.getIntValue("risk_score");
            maxRiskScore = Math.max(maxRiskScore, log.getIntValue("risk_score"));
            String sessionId = log.getString("session_id");
            if (sessionId != null) {
                sessionIds.add(sessionId);
            }
            JSONArray events = log.getJSONArray("events");
            if (events != null && !events.isEmpty()) {
                totalViolations++;
                totalEventCount += events.size();
            }
            String action = log.getString("action");
            if ("alert".equals(action) || "enhance".equals(action)) {
                degradeCount++;
            }
            incrementFreq(modelFreq, log.getString("model"));
            incrementFreq(toolFreq, log.getString("tool_name"));
            incrementFreq(agentFreq, log.getString("agent_id"));
            incrementFreq(ipFreq, log.getString("source_ip"));
            // 按时段统计（使用日志 timestamp，秒级 → 小时）
            long ts = log.getLongValue("timestamp");
            if (ts > 0) {
                int hour = (int)((ts / 3600) % 24);
                hourCounts[hour]++;
            }
        }

        // Lua 原子合并数值字段
        List<String> luaArgs = new ArrayList<>();
        luaArgs.add(String.valueOf(PROFILE_TTL));
        luaArgs.add("total_sessions"); luaArgs.add(String.valueOf(sessionIds.size()));
        luaArgs.add("total_requests"); luaArgs.add(String.valueOf(totalRequests));
        luaArgs.add("total_tokens"); luaArgs.add(String.valueOf(totalTokens));
        luaArgs.add("total_violations"); luaArgs.add(String.valueOf(totalViolations));
        luaArgs.add("total_event_count"); luaArgs.add(String.valueOf(totalEventCount));
        luaArgs.add("degrade_count"); luaArgs.add(String.valueOf(degradeCount));
        luaArgs.add("sum_risk_score"); luaArgs.add(String.valueOf(sumRiskScore));

        jedis.eval(LUA_MERGE_PROFILE_NUMERIC, 1,
            evalArgs(profileKey, luaArgs));

        // max_risk_score（best-effort，读-比较-写）
        String oldMaxStr = jedis.hget(profileKey, "max_risk_score");
        long oldMax = oldMaxStr != null ? parseLongSafe(oldMaxStr) : 0;
        if (maxRiskScore > oldMax) {
            jedis.hset(profileKey, "max_risk_score", String.valueOf(maxRiskScore));
        }

        // 基本身份字段 + 时间戳
        Map<String, String> metaFields = new LinkedHashMap<>();
        metaFields.put("user_id", userId);
        metaFields.put("last_seen", String.valueOf(now));
        if (jedis.hget(profileKey, "first_seen") == null) {
            metaFields.put("first_seen", String.valueOf(now));
        }
        // 从最新日志提取用户名/部门/角色
        if (!logs.isEmpty()) {
            JSONObject latest = logs.get(logs.size() - 1);
            putIfNotEmpty(metaFields, "user_name", latest.getString("user_name"));
            putIfNotEmpty(metaFields, "user_dept", latest.getString("user_dept"));
            putIfNotEmpty(metaFields, "user_role", latest.getString("user_role"));
        }
        jedis.hmset(profileKey, metaFields);

        // JSON 频次字段（Java 端合并，容忍最终一致）
        mergeJsonFreqField(jedis, profileKey, "common_models", modelFreq, 5);
        mergeJsonFreqField(jedis, profileKey, "common_tools", toolFreq, 5);
        mergeJsonFreqField(jedis, profileKey, "common_agents", agentFreq, 5);
        mergeJsonFreqField(jedis, profileKey, "common_source_ips", ipFreq, 5);
        mergeHourField(jedis, profileKey, "common_access_hours", hourCounts);

        // 续期
        jedis.expire(profileKey, PROFILE_TTL);
    }

    private void buildAgentProfile(Jedis jedis, String agentId, String indexKey,
        long fromScore, long toScore) {
        Set<String> eventIds = jedis.zrangeByScore(indexKey, fromScore, toScore);
        if (eventIds.isEmpty()) {
            return;
        }
        List<JSONObject> logs = batchGetFreshProfileLogs(jedis, PROFILE_PROCESSED_AGENT_PREFIX + agentId, eventIds);
        if (logs.isEmpty()) {
            return;
        }

        String profileKey = PROFILE_AGENT_PREFIX + agentId;
        long now = System.currentTimeMillis();

        long totalCalls = logs.size();
        long totalTokens = 0;
        long sumRiskScore = 0;
        Set<String> sessionIds = new java.util.HashSet<>();
        Map<String, Integer> toolFreq = new HashMap<>();
        Map<String, Integer> callerFreq = new HashMap<>();
        Map<String, Integer> modelFreq = new HashMap<>();

        for (JSONObject log : logs) {
            totalTokens += log.getLongValue("input_token") + log.getLongValue("output_token");
            sumRiskScore += log.getIntValue("risk_score");
            String sessionId = log.getString("session_id");
            if (sessionId != null) {
                sessionIds.add(sessionId);
            }
            incrementFreq(toolFreq, log.getString("tool_name"));
            incrementFreq(callerFreq, log.getString("user_id"));
            incrementFreq(modelFreq, log.getString("model"));
        }

        // Lua 原子合并数值字段
        List<String> luaArgs = new ArrayList<>();
        luaArgs.add(String.valueOf(PROFILE_TTL));
        luaArgs.add("total_sessions"); luaArgs.add(String.valueOf(sessionIds.size()));
        luaArgs.add("total_calls"); luaArgs.add(String.valueOf(totalCalls));
        luaArgs.add("total_tokens"); luaArgs.add(String.valueOf(totalTokens));
        luaArgs.add("sum_risk_score"); luaArgs.add(String.valueOf(sumRiskScore));

        jedis.eval(LUA_MERGE_PROFILE_NUMERIC, 1,
            evalArgs(profileKey, luaArgs));

        // 基本字段 + 时间戳
        Map<String, String> metaFields = new LinkedHashMap<>();
        metaFields.put("agent_id", agentId);
        metaFields.put("last_seen", String.valueOf(now));
        if (jedis.hget(profileKey, "first_seen") == null) {
            metaFields.put("first_seen", String.valueOf(now));
        }
        if (!logs.isEmpty()) {
            JSONObject latest = logs.get(logs.size() - 1);
            putIfNotEmpty(metaFields, "agent_owner", latest.getString("agent_owner"));
            putIfNotEmpty(metaFields, "agent_type", latest.getString("agent_type"));
        }
        jedis.hmset(profileKey, metaFields);

        // JSON 频次字段
        mergeJsonFreqField(jedis, profileKey, "common_tools", toolFreq, 5);
        mergeJsonFreqField(jedis, profileKey, "common_callers", callerFreq, 5);
        mergeJsonFreqField(jedis, profileKey, "common_models", modelFreq, 5);

        jedis.expire(profileKey, PROFILE_TTL);
    }

    // ==================== 基线建立（定时任务，方案 5.4） ====================

    @Override
    public void rebuildBaselines() {
        try (Jedis jedis = createJedis()) {
            long now = System.currentTimeMillis();
            double alpha = Double.parseDouble(
                getConfigValue(jedis, "baseline_ema_alpha", String.valueOf(DEFAULT_EMA_ALPHA)));
            int minSamples = Integer.parseInt(
                getConfigValue(jedis, "baseline_min_samples", String.valueOf(DEFAULT_MIN_SAMPLES)));

            // 为所有有画像的实体重建基线
            Set<String> userProfileKeys = scanKeys(jedis, PROFILE_USER_PREFIX + "*");
            for (String profileKey : userProfileKeys) {
                String userId = profileKey.substring(PROFILE_USER_PREFIX.length());
                // 逐实体容错隔离: 单实体基线重建异常只跳过该实体, 不中断整批;
                // rebuildBaselineForEntity 末尾才 saveWatermark, 异常时水位不前移, 下轮自然重试(fail-safe 不建脏集合)。
                try {
                    rebuildBaselineForEntity(jedis, "user", userId);
                } catch (JedisConnectionException ce) {
                    throw ce;
                } catch (Exception e) {
                    log.error("rebuildBaseline failed for user={}, skip and continue", userId, e);
                }
            }

            Set<String> agentProfileKeys = scanKeys(jedis, PROFILE_AGENT_PREFIX + "*");
            for (String profileKey : agentProfileKeys) {
                String agentId = profileKey.substring(PROFILE_AGENT_PREFIX.length());
                try {
                    rebuildBaselineForEntity(jedis, "agent", agentId);
                } catch (JedisConnectionException ce) {
                    throw ce;
                } catch (Exception e) {
                    log.error("rebuildBaseline failed for agent={}, skip and continue", agentId, e);
                }
            }

            log.info("rebuildBaselines completed, users={}, agents={}",
                userProfileKeys.size(), agentProfileKeys.size());
        } catch (JedisConnectionException e) {
            log.error("rebuildBaselines failed: Redis connection error", e);
        } catch (Exception e) {
            log.error("rebuildBaselines failed", e);
        }
    }

    private void rebuildBaselineForEntity(Jedis jedis, String entityType, String entityId) {
        String baselineKey = BASELINE_PREFIX + entityType + ":" + entityId;
        String indexKey = (entityType.equals("user") ? AUDIT_USER_INDEX_PREFIX : AUDIT_AGENT_INDEX_PREFIX) + entityId;

        long lastBuildAt = loadWatermark(jedis, "baseline_build_at:" + entityType + ":" + entityId);
        long now = System.currentTimeMillis();
        long fromScore = lastBuildAt * 1000;
        long toScore = now * 1000 + 999;

        Set<String> eventIds = jedis.zrangeByScore(indexKey, fromScore, toScore);
        if (eventIds.isEmpty()) {
            return;
        }
        List<JSONObject> logs = batchGetLogs(jedis, eventIds);
        if (logs.isEmpty()) {
            return;
        }

        double alpha = Double.parseDouble(
            getConfigValue(jedis, "baseline_ema_alpha", String.valueOf(DEFAULT_EMA_ALPHA)));
        int minSamples = Integer.parseInt(
            getConfigValue(jedis, "baseline_min_samples", String.valueOf(DEFAULT_MIN_SAMPLES)));

        // 计算新样本统计量
        long sampleCount = logs.size();
        double avgRiskScore = 0;
        double avgTokens = 0;
        double avgRequests = 0;
        double avgChainLength = 0;
        double avgLatency = 0;
        Map<String, Integer> modelFreq = new HashMap<>();
        Map<String, Integer> toolFreq = new HashMap<>();
        Map<String, Integer> ipFreq = new HashMap<>();
        int[] hourCounts = new int[24];
        Set<String> sessionIds = new java.util.HashSet<>();

        for (JSONObject log : logs) {
            avgRiskScore += log.getIntValue("risk_score");
            avgTokens += log.getLongValue("input_token") + log.getLongValue("output_token");
            sessionIds.add(log.getString("session_id"));
            incrementFreq(modelFreq, log.getString("model"));
            incrementFreq(toolFreq, log.getString("tool_name"));
            incrementFreq(ipFreq, log.getString("source_ip"));
            avgLatency += log.getLongValue("response_latency");
            long ts = log.getLongValue("timestamp");
            if (ts > 0) {
                int hour = (int)((ts / 3600) % 24);
                hourCounts[hour]++;
            }
        }
        avgRiskScore /= sampleCount;
        avgTokens /= sampleCount;
        avgRequests = sampleCount; // 每次增量窗口的请求数
        avgChainLength = sessionIds.isEmpty() ? 0 : (double)sampleCount / sessionIds.size();
        avgLatency /= sampleCount;

        // 检查旧基线是否存在且样本量足够
        boolean oldExists = jedis.exists(baselineKey);
        long oldSampleCount = 0;
        if (oldExists) {
            String oldCountStr = jedis.hget(baselineKey, "sample_count");
            oldSampleCount = oldCountStr != null ? parseLongSafe(oldCountStr) : 0;
        }

        if (oldExists && oldSampleCount >= minSamples) {
            // EMA 平滑合并（Lua 原子，仅数值字段）
            List<String> luaArgs = new ArrayList<>();
            luaArgs.add(String.valueOf(alpha));
            luaArgs.add(String.valueOf(BASELINE_TTL));
            luaArgs.add("avg_risk_score"); luaArgs.add(String.valueOf(avgRiskScore));
            luaArgs.add("avg_tokens_per_session"); luaArgs.add(String.valueOf(avgTokens));
            luaArgs.add("avg_requests_per_session"); luaArgs.add(String.valueOf(avgRequests));
            luaArgs.add("avg_chain_length"); luaArgs.add(String.valueOf(avgChainLength));
            luaArgs.add("avg_response_latency"); luaArgs.add(String.valueOf(avgLatency));
            luaArgs.add("std_risk_score"); luaArgs.add("0"); // 标准差暂不计算
            // last_build_at 和 sample_count 由 Lua 脚本内部处理
            luaArgs.add(String.valueOf(now)); // ARGV[#ARGV-1] = last_build_at
            luaArgs.add(String.valueOf(sampleCount)); // ARGV[#ARGV] = new sample count

            jedis.eval(LUA_EMA_MERGE_BASELINE, 1,
                evalArgs(baselineKey, luaArgs));

            // JSON 频次字段 Java 端 EMA 合并
            mergeBaselineJsonFreq(jedis, baselineKey, "common_models", modelFreq, alpha);
            mergeBaselineJsonFreq(jedis, baselineKey, "common_tools", toolFreq, alpha);
            mergeHourField(jedis, baselineKey, "common_hours", hourCounts);
        } else {
            // 冷启动：直接初始化
            List<String> luaArgs = new ArrayList<>();
            luaArgs.add(String.valueOf(BASELINE_TTL));
            luaArgs.add("entity_type"); luaArgs.add(entityType);
            luaArgs.add("entity_id"); luaArgs.add(entityId);
            luaArgs.add("baseline_version"); luaArgs.add("1");
            luaArgs.add("computed_at"); luaArgs.add(String.valueOf(now));
            luaArgs.add("last_build_at"); luaArgs.add(String.valueOf(now));
            luaArgs.add("sample_count"); luaArgs.add(String.valueOf(sampleCount));
            luaArgs.add("ema_alpha"); luaArgs.add(String.valueOf(alpha));
            luaArgs.add("avg_risk_score"); luaArgs.add(String.valueOf(avgRiskScore));
            luaArgs.add("avg_tokens_per_session"); luaArgs.add(String.valueOf(avgTokens));
            luaArgs.add("avg_requests_per_session"); luaArgs.add(String.valueOf(avgRequests));
            luaArgs.add("avg_chain_length"); luaArgs.add(String.valueOf(avgChainLength));
            luaArgs.add("avg_response_latency"); luaArgs.add(String.valueOf(avgLatency));
            luaArgs.add("std_risk_score"); luaArgs.add("0");

            jedis.eval(LUA_INIT_BASELINE, 1,
                evalArgs(baselineKey, luaArgs));

            // JSON 频次字段直接写入
            jedis.hset(baselineKey, "common_models", JSON.toJSONString(topFreqKeys(modelFreq, 5)));
            jedis.hset(baselineKey, "common_tools", JSON.toJSONString(topFreqKeys(toolFreq, 5)));
            jedis.hset(baselineKey, "common_hours", JSON.toJSONString(hourCounts));
        }

        // 已知来源IP集合(Redis SET): 仅 user 维度维护(agent 无来源IP语义, 不建 SET 省内存/避免误解);
        // 首次按整个审计索引保留窗口回填历史IP(消除迁移一次性尖峰), 之后按增量窗口并入。
        if ("user".equals(entityType)) {
            String knownIpKey = KNOWN_IPS_PREFIX + entityType + ":" + entityId;
            seedKnownIpsOnce(jedis, knownIpKey, indexKey);
            mergeBaselineSourceIpSet(jedis, knownIpKey, ipFreq);
        }

        // 更新水位线
        saveWatermark(jedis, "baseline_build_at:" + entityType + ":" + entityId, now);
    }

    // ==================== 辅助方法 ====================

    private Set<String> scanKeys(Jedis jedis, String pattern) {
        Set<String> keys = new java.util.LinkedHashSet<>();
        ScanParams scanParams = new ScanParams().match(pattern).count(SCAN_BATCH_SIZE);
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> scanResult = jedis.scan(cursor, scanParams);
            keys.addAll(scanResult.getResult());
            if (keys.size() >= MAX_SCAN_KEYS) {
                break;
            }
            cursor = scanResult.getCursor();
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        return keys;
    }

    private List<JSONObject> batchGetLogs(Jedis jedis, Set<String> eventIds) {
        if (eventIds.isEmpty()) {
            return Collections.emptyList();
        }
        Pipeline pipeline = jedis.pipelined();
        List<Response<String>> responses = new ArrayList<>();
        for (String eventId : eventIds) {
            responses.add(pipeline.get(AUDIT_LOG_PREFIX + eventId));
        }
        pipeline.sync();

        List<JSONObject> logs = new ArrayList<>();
        for (Response<String> resp : responses) {
            String json = resp.get();
            if (json != null) {
                try {
                    logs.add(JSON.parseObject(json));
                } catch (Exception e) {
                    log.warn("Failed to parse audit log JSON", e);
                }
            }
        }
        return logs;
    }

    private List<JSONObject> batchGetFreshProfileLogs(Jedis jedis, String processedKey, Set<String> eventIds) {
        if (eventIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> orderedEventIds = new ArrayList<>(eventIds);
        Pipeline pipeline = jedis.pipelined();
        List<Response<String>> responses = new ArrayList<>();
        for (String eventId : orderedEventIds) {
            responses.add(pipeline.get(AUDIT_LOG_PREFIX + eventId));
        }
        pipeline.sync();

        List<JSONObject> logs = new ArrayList<>();
        for (int i = 0; i < responses.size(); i++) {
            String json = responses.get(i).get();
            if (json == null) {
                continue;
            }
            try {
                JSONObject logObj = JSON.parseObject(json);
                Long added = jedis.sadd(processedKey, orderedEventIds.get(i));
                if (added != null && added == 1L) {
                    logs.add(logObj);
                }
            } catch (Exception e) {
                log.warn("Failed to parse audit log JSON", e);
            }
        }
        if (!logs.isEmpty()) {
            jedis.expire(processedKey, PROFILE_TTL);
        }
        return logs;
    }

    private long loadWatermark(Jedis jedis, String key) {
        String val = jedis.hget(CONFIG_KEY, key);
        if (val == null || val.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void saveWatermark(Jedis jedis, String key, long value) {
        jedis.hset(CONFIG_KEY, key, String.valueOf(value));
    }

    private long profileBuildFromScore(long lastBuildAt) {
        long fromMs = lastBuildAt > PROFILE_BUILD_LOOKBACK_MS ? lastBuildAt - PROFILE_BUILD_LOOKBACK_MS : 0;
        return fromMs * 1000;
    }

    private void incrementFreq(Map<String, Integer> freq, String key) {
        if (key != null && !key.isEmpty()) {
            freq.merge(key, 1, Integer::sum);
        }
    }

    private void putIfNotEmpty(Map<String, String> map, String field, String value) {
        if (value != null && !value.isEmpty()) {
            map.put(field, value);
        }
    }

    private long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 合并 JSON 频次字段（Java 端，容忍最终一致）
     * 读取旧频次 → 合并新频次 → 取 top N → 写回
     */
    @SuppressWarnings("unchecked")
    private void mergeJsonFreqField(Jedis jedis, String key, String field,
        Map<String, Integer> newFreq, int topN) {
        if (newFreq.isEmpty()) {
            return;
        }
        String oldJson = jedis.hget(key, field);
        Map<String, Integer> merged = new HashMap<>(newFreq);
        if (oldJson != null && !oldJson.isEmpty()) {
            try {
                List<JSONArray> oldList = JSON.parseArray(oldJson, JSONArray.class);
                // 旧格式：[{"name":"gpt-4","count":10}, ...] 或 ["gpt-4", ...]
                for (Object item : oldList) {
                    if (item instanceof JSONObject) {
                        JSONObject obj = (JSONObject)item;
                        String name = obj.getString("name");
                        int count = obj.getIntValue("count");
                        if (name != null) {
                            merged.merge(name, count, Integer::sum);
                        }
                    } else if (item instanceof String) {
                        merged.merge((String)item, 1, Integer::sum);
                    }
                }
            } catch (Exception e) {
                // 旧格式解析失败，用新频次覆盖
            }
        }
        String newJson = JSON.toJSONString(topFreqObjects(merged, topN));
        jedis.hset(key, field, newJson);
    }

    /**
     * 合并基线 JSON 频次字段（EMA 衰减，Java 端）
     * 旧频次 × (1-alpha) + 新频次 × alpha
     */
    @SuppressWarnings("unchecked")
    private void mergeBaselineJsonFreq(Jedis jedis, String key, String field,
        Map<String, Integer> newFreq, double alpha) {
        String oldJson = jedis.hget(key, field);
        Map<String, Double> merged = new HashMap<>();
        // 旧频次衰减
        if (oldJson != null && !oldJson.isEmpty()) {
            try {
                JSONArray oldArr = JSON.parseArray(oldJson);
                for (Object item : oldArr) {
                    if (item instanceof JSONObject) {
                        JSONObject obj = (JSONObject)item;
                        String name = obj.getString("name");
                        double count = obj.getDoubleValue("count");
                        if (name != null) {
                            merged.put(name, count * (1 - alpha));
                        }
                    }
                }
            } catch (Exception e) {
                // 解析失败，忽略旧值
            }
        }
        // 新频次叠加
        for (Map.Entry<String, Integer> entry : newFreq.entrySet()) {
            merged.merge(entry.getKey(), entry.getValue() * alpha, Double::sum);
        }
        // 取 top 5，过滤低频
        List<JSONObject> result = merged.entrySet().stream()
            .filter(e -> e.getValue() >= 0.5)
            .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
            .limit(5)
            .map(e -> {
                JSONObject obj = new JSONObject();
                obj.put("name", e.getKey());
                obj.put("count", Math.round(e.getValue()));
                return obj;
            })
            .collect(Collectors.toList());
        jedis.hset(key, field, JSON.toJSONString(result));
    }

    private void mergeHourField(Jedis jedis, String key, String field, int[] newHours) {
        String oldJson = jedis.hget(key, field);
        int[] merged = new int[24];
        if (oldJson != null && !oldJson.isEmpty()) {
            try {
                JSONArray oldArr = JSON.parseArray(oldJson);
                for (int i = 0; i < oldArr.size() && i < 24; i++) {
                    merged[i] = oldArr.getIntValue(i);
                }
            } catch (Exception e) {
                // 解析失败，用新值
            }
        }
        for (int i = 0; i < 24; i++) {
            merged[i] += newHours[i];
        }
        jedis.hset(key, field, JSON.toJSONString(merged));
    }

    /**
     * 把本批日志出现的来源 IP 规范化后并入"已知来源 IP 集合"(Redis SET)。
     * 用 SET 而非 Top-N：detectBehaviorRarity 以 SISMEMBER 做"是否从未出现过"的严格成员判定,
     * 彻底避免合法 IP 超过 N 个或 EMA 衰减导致的"新 IP"误报。
     * 集合按实体生命周期去重累积、每批含合法 IP 时滑动续期至 BASELINE_TTL(非固定窗口),
     * 内存上界为该用户历史去重 IP 数。
     */
    private void mergeBaselineSourceIpSet(Jedis jedis, String knownIpKey, Map<String, Integer> ipFreq) {
        if (ipFreq == null || ipFreq.isEmpty()) {
            return; // 无来源IP: 不建键, 读端据"键不存在"跳过(冷启动保护)
        }
        int added = 0;
        for (String ip : ipFreq.keySet()) {
            String norm = normalizeIp(ip);
            if (norm != null) {
                jedis.sadd(knownIpKey, norm);
                added++;
            }
        }
        if (added > 0) {
            jedis.expire(knownIpKey, BASELINE_TTL); // 滑动续期, 与基线同生命周期
        }
    }

    /**
     * 首次为某 user 建立已知IP集合时, 按整个审计索引保留窗口回填历史来源 IP。
     * 目的: 规避"上线后第一次增量 rebuild 只播种近窗口IP"导致历史常用但近期未见的IP被一次性误报为新IP。
     * 集合已存在则直接返回(后续走增量 SADD); 索引无历史则不建键(detect 冷启动保护保持不变)。
     */
    private void seedKnownIpsOnce(Jedis jedis, String knownIpKey, String indexKey) {
        if (jedis.exists(knownIpKey)) {
            return;
        }
        // 分页回填存量历史IP: 由新到旧按固定页拉取(不一次性物化整个保留窗口), 每页即时 SADD;
        // 逆序 + 上限 KNOWN_IPS_SEED_MAX 保证截断丢弃的是最陈旧IP而非近期IP; 更早IP靠周期 merge+写穿+TTL 收敛。
        // SADD 幂等, 中断/重跑安全; 每批规模有界(<=PAGE)。
        boolean seeded = false;
        for (int offset = 0; offset < KNOWN_IPS_SEED_MAX; offset += KNOWN_IPS_SEED_PAGE) {
            Set<String> page = jedis.zrevrangeByScore(indexKey, Double.MAX_VALUE, 0, offset, KNOWN_IPS_SEED_PAGE);
            if (page == null || page.isEmpty()) {
                break;
            }
            for (JSONObject l : batchGetLogs(jedis, page)) {
                String norm = normalizeIp(l.getString("source_ip"));
                if (norm != null) {
                    jedis.sadd(knownIpKey, norm);
                    seeded = true;
                }
            }
            if (page.size() < KNOWN_IPS_SEED_PAGE) {
                break;   // 末页
            }
        }
        if (seeded) {
            jedis.expire(knownIpKey, BASELINE_TTL);
        }
    }

    /**
     * 规范化 IP 字面量: 同一地址任意写法(前导零/大小写/:: 压缩)归一为唯一文本; 非 IP/空/0.0.0.0 返回 null。
     * IPv4 手动逐段校验(0-255)输出规范 a.b.c.d, 不经 getByName: 既杜绝非法八位组的 DNS 回退, 又消除前导零进位歧义;
     * IPv6 仅在通过严格字面量校验后才交给 getByName 展开(合法字面量不触发 DNS), 含 '.' 的罕见映射形式返回 null。
     */
    private String normalizeIp(String raw) {
        if (raw == null) {
            return null;
        }
        String ip = raw.trim();
        if (ip.isEmpty()) {
            return null;
        }
        if (ip.indexOf(':') >= 0) {
            if (ip.indexOf('.') >= 0) {
                return null; // v4-mapped 等罕见形式: 纯 IPv6 源地址不含 '.', 拒绝以免歧义与 DNS
            }
            if (!isIpv6Literal(ip)) {
                return null; // 非法字面量: 不交给 getByName, 杜绝按主机名解析触发 DNS
            }
            try {
                return java.net.InetAddress.getByName(ip).getHostAddress();
            } catch (Exception e) {
                return null;
            }
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            String s = parts[i];
            if (s.isEmpty() || s.length() > 3) {
                return null;
            }
            int v = 0;
            for (int j = 0; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c < '0' || c > '9') {
                    return null;
                }
                v = v * 10 + (c - '0');
            }
            if (v > 255) {
                return null;
            }
            if (i > 0) {
                sb.append('.');
            }
            sb.append(v);
        }
        String out = sb.toString();
        return "0.0.0.0".equals(out) ? null : out;
    }

    /** 严格校验纯 IPv6 字面量: 至多一个 '::', 无 '.', 每组 1-4 位十六进制, 组数正确; 通过者 getByName 视为字面量不触发 DNS。 */
    private boolean isIpv6Literal(String ip) {
        int dc = ip.indexOf("::");
        if (dc >= 0 && ip.indexOf("::", dc + 1) >= 0) {
            return false; // 多个 '::'
        }
        if (dc >= 0) {
            String left = ip.substring(0, dc);
            String right = ip.substring(dc + 2);
            if (!isHexGroups(left) || !isHexGroups(right)) {
                return false;
            }
            return countGroups(left) + countGroups(right) <= 7; // '::' 至少代表一组
        }
        String[] g = ip.split(":", -1);
        if (g.length != 8) {
            return false;
        }
        for (String s : g) {
            if (!isHexGroup(s)) {
                return false;
            }
        }
        return true;
    }

    private boolean isHexGroups(String side) {
        if (side.isEmpty()) {
            return true;
        }
        for (String s : side.split(":", -1)) {
            if (!isHexGroup(s)) {
                return false;
            }
        }
        return true;
    }

    private int countGroups(String side) {
        if (side.isEmpty()) {
            return 0;
        }
        return side.split(":", -1).length;
    }

    private boolean isHexGroup(String s) {
        if (s.isEmpty() || s.length() > 4) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private List<String> topFreqKeys(Map<String, Integer> freq, int topN) {
        return freq.entrySet().stream()
            .sorted((a, b) -> b.getValue().compareTo(a.getValue()))
            .limit(topN)
            .map(Map.Entry::getKey)
            .collect(Collectors.toList());
    }

    private List<JSONObject> topFreqObjects(Map<String, Integer> freq, int topN) {
        return freq.entrySet().stream()
            .sorted((a, b) -> b.getValue().compareTo(a.getValue()))
            .limit(topN)
            .map(e -> {
                JSONObject obj = new JSONObject();
                obj.put("name", e.getKey());
                obj.put("count", e.getValue());
                return obj;
            })
            .collect(Collectors.toList());
    }

    // ==================== 风险检测引擎（方案 5.5 / 7.1-7.6） ====================

    @Override
    public void runRiskDetection() {
        try (Jedis jedis = createJedis()) {
            long lastRunAt = loadWatermark(jedis, "risk_detection_at");
            long now = System.currentTimeMillis();
            // 回扫 RISK_DETECTION_WINDOW_MS（120s）缓冲，覆盖 Wasm 审计日志的写入延迟
            // （大模型响应可能耗时 60s+，Wasm 在响应阶段才写日志但 score 用请求开始时间戳）
            // 去重窗口 300s 可防止重复告警
            long fromScore = (lastRunAt > RISK_DETECTION_WINDOW_MS ? lastRunAt - RISK_DETECTION_WINDOW_MS : 0) * 1000;
            long toScore = now * 1000 + 999;

            // 收集窗口内活跃 session 与每条日志，执行 per-log 规则
            Set<String> activeSessions = new HashSet<>();
            boolean enabled = "true".equals(getConfigValue(jedis, "enabled", "true"));
            if (!enabled) {
                saveWatermark(jedis, "risk_detection_at", now);
                return;
            }

            // 准入目录每轮(3s 补扫)加载一次即可, 避免逐事件 HGET 与配置非法时的日志放大。
            Set<String> admissionModels = loadAdmissionSet(jedis, "global_whitelisted_models");
            Set<String> admissionTools = loadAdmissionSet(jedis, "global_whitelisted_tools");

            // 遍历用户维度索引（跳过 untrusted 桶）
            Set<String> userIndexKeys = scanKeys(jedis, AUDIT_USER_INDEX_PREFIX + "*");
            for (String indexKey : userIndexKeys) {
                if (UNTRUSTED_BUCKET_KEY.equals(indexKey)) {
                    continue;
                }
                Set<String> eventIds = jedis.zrangeByScore(indexKey, fromScore, toScore);
                if (eventIds.isEmpty()) {
                    continue;
                }
                List<JSONObject> logs = batchGetLogs(jedis, eventIds);
                for (JSONObject log : logs) {
                    String sessionId = log.getString("session_id");
                    if (sessionId != null) {
                        activeSessions.add(sessionId);
                    }
                    // per-log 规则
                    detectIdentityMismatch(jedis, log);
                    detectBehaviorRarity(jedis, log, admissionModels, admissionTools);
                }
            }

            // session 级规则：链路异常、数据异常、权限蔓延
            for (String sessionId : activeSessions) {
                Map<String, String> meta = jedis.hgetAll(
                    SESSION_META_PREFIX + sessionId + SESSION_META_SUFFIX);
                if (!meta.isEmpty()) {
                    detectChainAnomaly(jedis, sessionId, meta);
                    detectDataAnomaly(jedis, sessionId, meta);
                }
                detectPrivilegePropagation(jedis, sessionId);
            }

            // 用户级规则：降级滥用（policy_anomaly 规则 2）
            detectPolicyAnomaly(jedis, userIndexKeys);

            saveWatermark(jedis, "risk_detection_at", now);
            log.info("runRiskDetection completed, activeSessions={}", activeSessions.size());
        } catch (JedisConnectionException e) {
            log.error("runRiskDetection failed: Redis connection error", e);
        } catch (Exception e) {
            log.error("runRiskDetection failed", e);
        }
    }

    // ==================== 误报复盘闭环（方案 9.2 / 阶段五 任务 3） ====================

    /**
     * 每日误报复盘任务（由调度器触发，方案 9.2）。
     *
     * 流程：
     * 1. 扫描过去 24h 告警，按 risk_type 聚合 (total, false_positive)
     * 2. 误报率 > 30% → 自动上调 threshold_multiplier ×1.2（绝对阈值提高 20%）
     * 3. 误报率 > 50% → 标记 needs_review=true、auto_block=false（暂停自动阻断）
     * 4. 误报涉及的 user/agent → 加入临时白名单（7 天），createAlert 期间同类告警降级为 low
     * 5. 阈值变更记录写入 agent_behavior:rule_changes:zset（供 KPI policyIterateDays 计算）
     */
    @Override
    public void runRuleFeedback() {
        try (Jedis jedis = createJedis()) {
            long now = System.currentTimeMillis();
            long oneDayAgo = now - 86400000L;

            // 1. 扫描过去 24h 告警并聚合
            Set<String> recentAlertIds = jedis.zrangeByScore(ALERTS_ZSET_KEY, oneDayAgo, now);
            Map<String, long[]> stats = new HashMap<>(); // riskType -> [total, falsePositive]
            Map<String, Set<String>> fpUsers = new HashMap<>();
            Map<String, Set<String>> fpAgents = new HashMap<>();

            for (String alertId : recentAlertIds) {
                Map<String, String> alert = jedis.hgetAll(ALERT_KEY_PREFIX + alertId);
                if (alert.isEmpty()) {
                    continue;
                }
                String riskType = alert.get("risk_type");
                if (riskType == null || riskType.isEmpty()) {
                    continue;
                }
                long[] arr = stats.computeIfAbsent(riskType, k -> new long[2]);
                arr[0]++;
                if ("false_positive".equals(alert.get("disposition"))) {
                    arr[1]++;
                    String userId = alert.get("user_id");
                    String agentId = alert.get("agent_id");
                    if (userId != null && !userId.isEmpty() && !"null".equals(userId)) {
                        fpUsers.computeIfAbsent(riskType, k -> new HashSet<>()).add(userId);
                    }
                    if (agentId != null && !agentId.isEmpty() && !"null".equals(agentId)) {
                        fpAgents.computeIfAbsent(riskType, k -> new HashSet<>()).add(agentId);
                    }
                }
            }

            // 2. 读取当前 risk_thresholds
            String riskThresholdsJson = getConfigValue(jedis, "risk_thresholds", "{}");
            JSONObject riskThresholds;
            try {
                riskThresholds = JSON.parseObject(riskThresholdsJson);
                if (riskThresholds == null) {
                    riskThresholds = new JSONObject();
                }
            } catch (Exception e) {
                log.warn("RuleFeedback: risk_thresholds parse error, resetting to empty JSON", e);
                riskThresholds = new JSONObject();
            }

            boolean thresholdsChanged = false;
            for (Map.Entry<String, long[]> entry : stats.entrySet()) {
                String riskType = entry.getKey();
                long total = entry.getValue()[0];
                long fp = entry.getValue()[1];
                if (total < RULE_FEEDBACK_MIN_SAMPLES) {
                    continue; // 样本不足跳过，避免噪声
                }
                double fpRate = (double) fp / total;

                JSONObject ruleConfig = riskThresholds.getJSONObject(riskType);
                if (ruleConfig == null) {
                    ruleConfig = new JSONObject();
                    ruleConfig.put("threshold_multiplier", 1.0);
                    ruleConfig.put("auto_block", true);
                    ruleConfig.put("needs_review", false);
                }

                if (fpRate > FP_RATE_MANUAL_REVIEW) {
                    // 误报率 > 50%：标记待人工复核，暂停自动阻断
                    ruleConfig.put("auto_block", false);
                    ruleConfig.put("needs_review", true);
                    ruleConfig.put("last_fp_rate", roundRate(fpRate));
                    ruleConfig.put("last_evaluated_at", now);
                    riskThresholds.put(riskType, ruleConfig);
                    thresholdsChanged = true;
                    log.warn("RuleFeedback: riskType={} fpRate={} > 0.5, paused auto-block, marked for review",
                        riskType, String.format("%.4f", fpRate));

                    // 加入临时白名单（7 天）
                    addTempWhitelist(jedis, fpUsers.get(riskType), WHITELIST_USER_PREFIX,
                        riskType, now);
                    addTempWhitelist(jedis, fpAgents.get(riskType), WHITELIST_AGENT_PREFIX,
                        riskType, now);
                } else if (fpRate > FP_RATE_AUTO_ADJUST) {
                    // 误报率 > 30%：自动上调 threshold_multiplier ×1.2
                    double currentMult = ruleConfig.getDoubleValue("threshold_multiplier");
                    if (currentMult <= 0) {
                        currentMult = 1.0;
                    }
                    double newMult = roundRate(currentMult * THRESHOLD_INCREASE_FACTOR);
                    ruleConfig.put("threshold_multiplier", newMult);
                    ruleConfig.put("last_fp_rate", roundRate(fpRate));
                    ruleConfig.put("last_evaluated_at", now);
                    riskThresholds.put(riskType, ruleConfig);
                    thresholdsChanged = true;
                    log.info("RuleFeedback: riskType={} fpRate={} > 0.3, threshold_multiplier {} -> {}",
                        riskType, String.format("%.4f", fpRate), currentMult, newMult);
                }
            }

            // 3. 写回 risk_thresholds + 变更记录（供 policyIterateDays KPI）
            if (thresholdsChanged) {
                jedis.hset(CONFIG_KEY, "risk_thresholds", riskThresholds.toJSONString());
                JSONObject changeRecord = new JSONObject();
                changeRecord.put("timestamp", now);
                changeRecord.put("changes", riskThresholds.toJSONString());
                jedis.zadd(RULE_CHANGES_ZSET_KEY, now, changeRecord.toJSONString());
                jedis.expire(RULE_CHANGES_ZSET_KEY, RULE_CHANGES_TTL);
                log.info("RuleFeedback: risk_thresholds updated, changeRecord saved");
            } else {
                log.info("RuleFeedback: no threshold adjustments needed");
            }
        } catch (JedisConnectionException e) {
            log.error("runRuleFeedback failed: Redis connection error", e);
        } catch (Exception e) {
            log.error("runRuleFeedback failed", e);
        }
    }

    /**
     * 写入临时白名单条目（7 天 TTL，方案 9.2 第 4 步）。
     */
    private void addTempWhitelist(Jedis jedis, Set<String> entityIds, String prefix,
        String riskType, long now) {
        if (entityIds == null || entityIds.isEmpty()) {
            return;
        }
        for (String entityId : entityIds) {
            JSONObject entry = new JSONObject();
            entry.put("risk_type", riskType);
            entry.put("reason", "false_positive_temp_whitelist");
            entry.put("created_at", now);
            entry.put("expire_at", now + (long) WHITELIST_DEFAULT_TTL * 1000);
            jedis.setex(prefix + entityId, WHITELIST_DEFAULT_TTL, entry.toJSONString());
        }
    }

    /**
     * 检查 (userId, agentId) 是否在临时白名单中且匹配该 riskType（方案 9.2 第 4 步降级依据）。
     */
    private boolean isTempWhitelisted(Jedis jedis, String userId, String agentId, String riskType) {
        if (riskType == null) {
            return false;
        }
        if (checkWhitelistEntry(jedis, WHITELIST_USER_PREFIX, userId, riskType)) {
            return true;
        }
        return checkWhitelistEntry(jedis, WHITELIST_AGENT_PREFIX, agentId, riskType);
    }

    private boolean checkWhitelistEntry(Jedis jedis, String prefix, String entityId, String riskType) {
        if (entityId == null || entityId.isEmpty() || "null".equals(entityId)) {
            return false;
        }
        String entry = jedis.get(prefix + entityId);
        if (entry == null) {
            return false;
        }
        try {
            JSONObject obj = JSON.parseObject(entry);
            return riskType.equals(obj.getString("risk_type"));
        } catch (Exception e) {
            return false;
        }
    }

    // --- 7.1 身份错配 ---
    private void detectIdentityMismatch(Jedis jedis, JSONObject log) {
        boolean identityTrusted = log.getBooleanValue("identity_trusted");
        if (!identityTrusted) {
            return; // 未信任身份跳过身份类规则
        }
        String userId = log.getString("user_id");
        String userRole = log.getString("user_role");
        String agentId = log.getString("agent_id");
        String sessionId = log.getString("session_id");
        String traceId = log.getString("trace_id");
        int riskScore = log.getIntValue("risk_score");

        // 规则 1：低权限用户 + 高风险智能体
        if ("guest".equals(userRole) && riskScore >= 70) {
            JSONObject evidence = new JSONObject();
            evidence.put("user_role", userRole);
            evidence.put("session_risk_score", riskScore);
            evidence.put("session_id", sessionId);
            evidence.put("event_id", log.getString("event_id"));
            createAlert(jedis, "identity_mismatch", "high", riskScore,
                userId, agentId, sessionId, traceId,
                "低权限用户驱动高风险智能体",
                "用户(" + userRole + ")驱动风险分:" + riskScore + " 的智能体",
                evidence, Collections.singletonList(log.getString("event_id")));
        }

        // 规则 2：同一智能体短时间内被多用户调用（横向移动）
        if (agentId != null && !agentId.isEmpty()) {
            long distinctUsers = jedis.zcard(CALLERS_WINDOW_PREFIX + agentId);
            if (distinctUsers >= 3) {
                JSONObject evidence = new JSONObject();
                evidence.put("distinct_user_count", distinctUsers);
                evidence.put("agent_id", agentId);
                evidence.put("window_seconds", 300);
                createAlert(jedis, "identity_mismatch", "medium", 50,
                    userId, agentId, sessionId, traceId,
                    "智能体被多用户调用",
                    "智能体" + agentId + "在5分钟内被" + distinctUsers + "个不同用户调用",
                    evidence, Collections.singletonList(log.getString("event_id")));
            }
        }
    }

    // --- 7.2 行为罕见 ---
    private void detectBehaviorRarity(Jedis jedis, JSONObject log, Set<String> whitelistedModels, Set<String> whitelistedTools) {
        boolean identityTrusted = log.getBooleanValue("identity_trusted");
        if (!identityTrusted) {
            return;
        }
        String userId = log.getString("user_id");
        String agentId = log.getString("agent_id");
        String sessionId = log.getString("session_id");
        String traceId = log.getString("trace_id");
        String model = log.getString("model");
        String toolName = log.getString("tool_name");
        String sourceIp = log.getString("source_ip");

        // 准入目录由 runRiskDetection 每轮加载后传入: 值为 JSON 字符串数组, 口径=请求体里的 model/tool 名。
        // 未配置/空数组 = 该项准入管控关闭, 不告警。
        // 边界: 本规则不判定匿名/未受信身份及 user_id 为空的事件, 与 detectIdentityMismatch、
        //       detectPrivilegePropagation 的 identity_trusted 门控一致; 这类流量是否被阻断取决于
        //       网关鉴权策略, 本服务不做校验, 也不构成覆盖保证。

        // 未准入模型/工具: 准入目录是权威判据, 不依赖基线/画像(新用户同样要拦), 也不再判断"首次使用"。
        // title 带违规对象名, 使去重键按对象隔离: 同会话多个不同的未准入模型/工具各自留痕。
        // 准入违规是确定性策略判定, allowDowngrade=false 使其不被 behavior_rarity 的误报降级吞掉。
        String modelName = model == null ? "" : model.trim();
        if (userId != null && !userId.isEmpty() && !modelName.isEmpty()
            && !whitelistedModels.isEmpty() && !whitelistedModels.contains(modelName)) {
            JSONObject evidence = new JSONObject();
            String label = clip(modelName, 64);
            evidence.put("model", clip(modelName, 256));
            evidence.put("whitelist_size", whitelistedModels.size());
            createAlert(jedis, "behavior_rarity", "medium", 40,
                userId, agentId, sessionId, traceId,
                "使用未准入模型: " + label,
                "用户使用了准入目录外的模型: " + label,
                evidence, Collections.singletonList(log.getString("event_id")), false);
        }
        String toolNameTrimmed = toolName == null ? "" : toolName.trim();
        if (userId != null && !userId.isEmpty() && !toolNameTrimmed.isEmpty()
            && !whitelistedTools.isEmpty() && !whitelistedTools.contains(toolNameTrimmed)) {
            JSONObject evidence = new JSONObject();
            String label = clip(toolNameTrimmed, 64);
            evidence.put("tool", clip(toolNameTrimmed, 256));
            evidence.put("whitelist_size", whitelistedTools.size());
            createAlert(jedis, "behavior_rarity", "medium", 40,
                userId, agentId, sessionId, traceId,
                "使用未准入工具: " + label,
                "用户使用了准入目录外的工具: " + label,
                evidence, Collections.singletonList(log.getString("event_id")), false);
        }

        // 冷启动保护: 基线不足时回退到画像; 二者都缺失则跳过后续新 IP 判定(准入判定已在上面完成)
        Map<String, String> baseline = jedis.hgetAll(BASELINE_PREFIX + "user:" + userId);
        boolean baselineAvailable = !baseline.isEmpty();
        if (baselineAvailable) {
            String sampleCountStr = baseline.get("sample_count");
            long sampleCount = sampleCountStr != null ? parseLongSafe(sampleCountStr) : 0;
            int minSamples = Integer.parseInt(
                getConfigValue(jedis, "baseline_min_samples", String.valueOf(DEFAULT_MIN_SAMPLES)));
            if (sampleCount < minSamples) {
                baselineAvailable = false;
            }
        }
        Map<String, String> profile = null;
        if (!baselineAvailable) {
            profile = jedis.hgetAll(PROFILE_USER_PREFIX + userId);
            if (profile.isEmpty()) {
                return;
            }
        }
        // 首次从某 IP 访问: 以"只增不减"的已知IP集合(Redis SET)做严格成员判定, 规避 Top-N 截断/EMA 衰减误报
        if (sourceIp != null && !sourceIp.isEmpty() && !"0.0.0.0".equals(sourceIp)) {
            String knownIpKey = KNOWN_IPS_PREFIX + "user:" + userId;
            // 迁移/冷启动保护: 集合尚未建立时跳过, 避免把历史IP全判新引发告警风暴
            if (jedis.exists(knownIpKey)) {
                String normIp = normalizeIp(sourceIp);
                if (normIp != null && !jedis.sismember(knownIpKey, normIp)) {
                    JSONObject evidence = new JSONObject();
                    evidence.put("source_ip", sourceIp);
                    List<String> knownSample = jedis.srandmember(knownIpKey, 10);
                    evidence.put("baseline_ips", knownSample != null ? knownSample : Collections.emptyList());
                    evidence.put("known_ip_total", jedis.scard(knownIpKey));
                    boolean emitted = createAlert(jedis, "behavior_rarity", "medium", 30,
                        userId, agentId, sessionId, traceId,
                        "新 IP 访问",
                        "用户从新IP地址访问(历史集合内未见): " + sourceIp,
                        evidence, Collections.singletonList(log.getString("event_id")));
                    // 告警即自愈(条件化): 仅当本次"新IP访问"告警确实新建时才并入已知集合。
                    // 三条 rarity 规则共用 behavior_rarity 去重键, 若本条被同日志的首次模型/工具抢占而 emitted=false,
                    // 则【不】并入, 留待去重窗口过期后补报, 避免把从未报出的IP永久静默(fail-open)。
                    // 并入后同一来源在下一次周期 rebuild 前不再重复刷屏; SADD 幂等, 与 rebuild 合并无冲突。
                    if (emitted) {
                        jedis.sadd(knownIpKey, normIp);
                        jedis.expire(knownIpKey, BASELINE_TTL);
                    }
                }
            }
        }
    }

    // --- 7.3 链路异常 ---
    private void detectChainAnomaly(Jedis jedis, String sessionId, Map<String, String> meta) {
        String userId = meta.get("user_id");
        String agentId = meta.get("agent_id");
        String traceId = meta.get("trace_id");
        String stepCountStr = meta.get("step_count");
        int stepCount = stepCountStr != null ? Integer.parseInt(stepCountStr) : 0;
        if (stepCount <= 0 || userId == null) {
            return;
        }

        Map<String, String> baseline = jedis.hgetAll(BASELINE_PREFIX + "user:" + userId);
        if (baseline.isEmpty()) {
            return;
        }
        double avgChainLength = parseDoubleSafe(baseline.get("avg_chain_length"));
        int absoluteStepThreshold = Integer.parseInt(
            getConfigValue(jedis, "absolute_step_threshold", "200"));

        // 动态阈值 + 静态绝对阈值兜底
        if (avgChainLength > 0 && stepCount > avgChainLength * 3
            && stepCount > absoluteStepThreshold) {
            JSONObject evidence = new JSONObject();
            evidence.put("step_count", stepCount);
            evidence.put("baseline_avg_chain_length", avgChainLength);
            evidence.put("absolute_threshold", absoluteStepThreshold);
            createAlert(jedis, "chain_anomaly", "medium", 40,
                userId, agentId, sessionId, traceId,
                "会话轮次突增",
                "会话轮次(" + stepCount + ")远超基线均值(" + avgChainLength + ")且超绝对阈值",
                evidence, null);
        }
    }

    // --- 7.4 数据异常 ---
    private void detectDataAnomaly(Jedis jedis, String sessionId, Map<String, String> meta) {
        String userId = meta.get("user_id");
        String agentId = meta.get("agent_id");
        String traceId = meta.get("trace_id");
        String requestCountStr = meta.get("request_count");
        int requestCount = requestCountStr != null ? Integer.parseInt(requestCountStr) : 0;

        // Token 异常
        String totalTokensStr = meta.get("total_tokens");
        long totalTokens = totalTokensStr != null ? parseLongSafe(totalTokensStr) : 0;
        if (totalTokens > 0 && userId != null) {
            Map<String, String> baseline = jedis.hgetAll(BASELINE_PREFIX + "user:" + userId);
            if (!baseline.isEmpty()) {
                double avgTokens = parseDoubleSafe(baseline.get("avg_tokens_per_session"));
                long absoluteTokenThreshold = parseLongSafe(
                    getConfigValue(jedis, "absolute_token_threshold", "1000000"));
                if (avgTokens > 0 && totalTokens > avgTokens * 5
                    && totalTokens > absoluteTokenThreshold) {
                    JSONObject evidence = new JSONObject();
                    evidence.put("total_tokens", totalTokens);
                    evidence.put("baseline_avg_tokens", avgTokens);
                    evidence.put("absolute_threshold", absoluteTokenThreshold);
                    createAlert(jedis, "data_anomaly", "high", 60,
                        userId, agentId, sessionId, traceId,
                        "Token 消耗异常",
                        "Token消耗(" + totalTokens + ")远超基线均值(" + avgTokens
                            + ")且超绝对阈值",
                        evidence, null);
                }
            }
        }

        // 深夜批量操作（后端 Java 侧时区判定）
        String timezone = getConfigValue(jedis, "timezone", "Asia/Shanghai");
        int hour = getCurrentHour(timezone);
        if (hour >= 2 && hour < 6 && requestCount > 10) {
            JSONObject evidence = new JSONObject();
            evidence.put("hour", hour);
            evidence.put("request_count", requestCount);
            evidence.put("timezone", timezone);
            createAlert(jedis, "data_anomaly", "medium", 40,
                userId, agentId, sessionId, traceId,
                "深夜批量操作",
                "深夜时段(" + hour + ":00)批量操作(" + requestCount + "次请求)",
                evidence, null);
        }
    }

    // --- 7.5 策略异常（降级滥用） ---
    private void detectPolicyAnomaly(Jedis jedis, Set<String> userIndexKeys) {
        // 全局降级比例均值（从所有用户画像统计）
        double globalDegradeSum = 0;
        double globalEventSum = 0;
        int userCount = 0;

        // 先收集用户列表与全局统计
        List<String> userIds = new ArrayList<>();
        for (String indexKey : userIndexKeys) {
            if (UNTRUSTED_BUCKET_KEY.equals(indexKey)) {
                continue;
            }
            String userId = indexKey.substring(AUDIT_USER_INDEX_PREFIX.length());
            userIds.add(userId);
            Map<String, String> profile = jedis.hgetAll(PROFILE_USER_PREFIX + userId);
            if (profile.isEmpty()) {
                continue;
            }
            long degradeCount = parseLongSafe(profile.get("degrade_count"));
            long totalEventCount = parseLongSafe(profile.get("total_event_count"));
            if (totalEventCount > 0) {
                globalDegradeSum += degradeCount;
                globalEventSum += totalEventCount;
                userCount++;
            }
        }
        if (globalEventSum == 0 || userCount == 0) {
            return;
        }
        double globalDegradeRatio = globalDegradeSum / globalEventSum;

        // 检查每个用户是否降级比例远超大盘均值 ×3
        for (String userId : userIds) {
            Map<String, String> profile = jedis.hgetAll(PROFILE_USER_PREFIX + userId);
            if (profile.isEmpty()) {
                continue;
            }
            long degradeCount = parseLongSafe(profile.get("degrade_count"));
            long totalEventCount = parseLongSafe(profile.get("total_event_count"));
            if (totalEventCount <= 20) {
                continue; // 样本不足不告警
            }
            double userDegradeRatio = (double)degradeCount / totalEventCount;
            if (userDegradeRatio > globalDegradeRatio * 3) {
                JSONObject evidence = new JSONObject();
                evidence.put("user_degrade_ratio", userDegradeRatio);
                evidence.put("global_degrade_ratio", globalDegradeRatio);
                evidence.put("degrade_count", degradeCount);
                evidence.put("total_event_count", totalEventCount);
                createAlert(jedis, "policy_anomaly", "medium", 45,
                    userId, null, null, null,
                    "降级滥用",
                    "用户 WARN 降级比例(" + String.format("%.2f", userDegradeRatio)
                        + ")远超大盘均值(" + String.format("%.2f", globalDegradeRatio) + ")",
                    evidence, null);
            }
        }
    }

    // --- 7.6 权限蔓延 ---
    private void detectPrivilegePropagation(Jedis jedis, String sessionId) {
        // 读取 session 全量审计日志（ZRANGE 升序）
        String auditZsetKey = "agent_audit:" + sessionId;
        Set<String> eventIds = jedis.zrange(auditZsetKey, 0, -1);
        if (eventIds.isEmpty()) {
            return;
        }
        List<JSONObject> logs = batchGetLogs(jedis, eventIds);
        if (logs.isEmpty()) {
            return;
        }

        // 按 trace_id 分组构建链路
        Map<String, List<JSONObject>> traceGraph = new HashMap<>();
        for (JSONObject log : logs) {
            String traceId = log.getString("trace_id");
            if (traceId == null || traceId.isEmpty()) {
                traceId = "default";
            }
            traceGraph.computeIfAbsent(traceId, k -> new ArrayList<>()).add(log);
        }

        for (List<JSONObject> chain : traceGraph.values()) {
            // 找到链路起点（root，无 parent_step）
            JSONObject root = null;
            for (JSONObject node : chain) {
                String parentStep = node.getString("parent_step");
                if (parentStep == null || parentStep.isEmpty()) {
                    root = node;
                    break;
                }
            }
            if (root == null) {
                root = chain.get(0); // 回退：取第一条
            }
            boolean identityTrusted = root.getBooleanValue("identity_trusted");
            if (!identityTrusted) {
                continue;
            }
            String rootRole = root.getString("user_role");
            String rootUserId = root.getString("user_id");
            String rootSessionId = root.getString("session_id");
            String rootTraceId = root.getString("trace_id");
            if (rootRole == null) {
                continue;
            }
            boolean isLowPrivilege = "guest".equals(rootRole) || "viewer".equals(rootRole);
            if (!isLowPrivilege && !"operator".equals(rootRole)) {
                continue; // 仅关注 guest/viewer/operator
            }

            // 检测链路中高敏感工具调用
            for (JSONObject node : chain) {
                String toolName = node.getString("tool_name");
                String agentId = node.getString("agent_id");
                if (toolName == null || toolName.isEmpty() || agentId == null) {
                    continue;
                }
                Map<String, String> agentProfile = jedis.hgetAll(PROFILE_AGENT_PREFIX + agentId);
                Set<String> privilegedTools = parseJsonArrayToSet(agentProfile.get("privileged_tools"));
                if (!privilegedTools.contains(toolName)) {
                    continue; // 非高敏感工具
                }
                String agentOwner = agentProfile.get("agent_owner");
                JSONObject evidence = new JSONObject();
                evidence.put("root_user", rootUserId);
                evidence.put("root_role", rootRole);
                evidence.put("agent_owner", agentOwner);
                evidence.put("tool", toolName);
                evidence.put("trace_id", rootTraceId);
                evidence.put("event_id", node.getString("event_id"));

                if (isLowPrivilege) {
                    // guest/viewer：无权调用任何高敏感工具
                    createAlert(jedis, "privilege_propagation", "high", 70,
                        rootUserId, agentId, rootSessionId, rootTraceId,
                        "低权限用户调用高敏感工具",
                        "低权限用户(" + rootRole + ")调用高敏感工具: " + toolName
                            + "(Agent 无论是否自建，访客无权调用高敏感工具)",
                        evidence, Collections.singletonList(node.getString("event_id")));
                } else if (!rootUserId.equals(agentOwner)) {
                    // operator：仅当使用非自建的特权 Agent 时告警
                    createAlert(jedis, "privilege_propagation", "medium", 50,
                        rootUserId, agentId, rootSessionId, rootTraceId,
                        "普通用户经非自建 Agent 调用高敏感工具",
                        "普通用户(" + rootRole + ")经非自建 Agent 调用高敏感工具: " + toolName,
                        evidence, Collections.singletonList(node.getString("event_id")));
                }
            }
        }
    }

    // ==================== 告警创建与去重（方案 3.3.4 / 10.5） ====================

    /**
     * 创建告警（含去重）。同一 (user_id, agent_id, session_id, risk_type) 在去重窗口内只生成一条，
     * 后续命中更新 risk_score（取最高值）与 evidence。
     * @return true=本次真正新建了告警; false=命中去重窗口仅更新分数(未新建)。调用方据此决定是否执行自愈并入。
     */
    private boolean createAlert(Jedis jedis, String riskType, String riskLevel, int riskScore,
        String userId, String agentId, String sessionId, String traceId,
        String title, String description, JSONObject evidence, List<String> relatedLogs) {
        return createAlert(jedis, riskType, riskLevel, riskScore, userId, agentId, sessionId, traceId,
            title, description, evidence, relatedLogs, true);
    }

    private boolean createAlert(Jedis jedis, String riskType, String riskLevel, int riskScore,
        String userId, String agentId, String sessionId, String traceId,
        String title, String description, JSONObject evidence, List<String> relatedLogs,
        boolean allowDowngrade) {
        // 临时白名单降级（方案 9.2 第 4 步）：误报复盘后 user/agent 被加入临时白名单，
        // 同类风险告警在白名单有效期内降级为 low，避免持续误报打扰。
        // 准入违规等确定性策略判定传 allowDowngrade=false, 不受误报降级影响。
        if (allowDowngrade && !"low".equals(riskLevel)
            && isTempWhitelisted(jedis, userId, agentId, riskType)) {
            riskLevel = "low";
        }

        // 去重键：user_id:agent_id:session_id:risk_type
        // 去重键含 title: 三条 rarity 规则共用 risk_type=behavior_rarity 但 title 不同, 加入 title 后互不抢占,
        // 消除"首次模型"吞并"新IP"去重键导致的漏报; 同规则同 title 在窗口内仍正常去重。risk_type 不变, 前端分类无副作用。
        String dedupKey = DEDUP_KEY_PREFIX + nullSafe(userId) + ":" + nullSafe(agentId)
            + ":" + nullSafe(sessionId) + ":" + riskType + ":" + nullSafe(title);
        int dedupTtl = Integer.parseInt(
            getConfigValue(jedis, "alert_dedup_window_seconds", String.valueOf(DEDUP_DEFAULT_TTL)));
        // sliding(默认): 去重键生命周期 = 最后一次会话活动后 alert_dedup_idle_seconds；
        // fixed 或 mode 值非法: 与改动前完全一致（固定 dedupTtl、不续期），用于一键回退。
        // idle_seconds 缺失或非法时 parsePositiveInt 回退到默认 30min。
        boolean sliding = "sliding".equalsIgnoreCase(
            getConfigValue(jedis, "alert_dedup_mode", "sliding"));
        int idleTtl = parsePositiveInt(
            getConfigValue(jedis, "alert_dedup_idle_seconds", String.valueOf(DEDUP_DEFAULT_IDLE_SECONDS)),
            DEDUP_DEFAULT_IDLE_SECONDS);
        int initialTtl = sliding ? idleTtl : dedupTtl;

        // 先生成 alertId，用 SET NX 原子抢占去重键
        String alertId = "ba-" + System.currentTimeMillis() + "-"
            + UUID.randomUUID().toString().substring(0, 8);
        SetParams nxParams = new SetParams().nx().ex(initialTtl);
        String setResult = jedis.set(dedupKey, alertId, nxParams);
        if (setResult == null) {
            // 去重命中：已有告警，原子更新 risk_score（仅取最高值）
            String existingAlertId = jedis.get(dedupKey);
            if (existingAlertId != null) {
                if (sliding) {
                    // 会话仍活跃：空闲窗口从本次命中重新起算，活跃会话不会被切成多条告警
                    jedis.expire(dedupKey, idleTtl);
                }
                String evidenceJson = evidence != null ? evidence.toJSONString() : "{}";
                // KEYS[1]=existingAlertId, ARGV[1]=riskScore, ARGV[2]=evidenceJson
                // eval(String, int, String...) 要求 KEYS+ARGV 合并为单个 String[]
                String[] evalParams = {existingAlertId, String.valueOf(riskScore), evidenceJson};
                jedis.eval(LUA_UPDATE_ALERT_SCORE, 1, evalParams);
            }
            return false;
        }

        // 创建新告警（Hash 结构，支持 Lua 原子字段更新）
        String alertKey = ALERT_KEY_PREFIX + alertId;
        long now = System.currentTimeMillis();
        List<String> logs = relatedLogs != null ? relatedLogs : Collections.emptyList();

        Map<String, String> alertFields = new LinkedHashMap<>();
        alertFields.put("alert_id", alertId);
        alertFields.put("timestamp", String.valueOf(now));
        alertFields.put("session_id", nullSafe(sessionId));
        alertFields.put("trace_id", nullSafe(traceId));
        alertFields.put("user_id", nullSafe(userId));
        alertFields.put("agent_id", nullSafe(agentId));
        alertFields.put("risk_type", riskType);
        alertFields.put("risk_level", riskLevel);
        alertFields.put("risk_score", String.valueOf(riskScore));
        alertFields.put("title", title);
        alertFields.put("description", description);
        alertFields.put("evidence", evidence != null ? evidence.toJSONString() : "{}");
        alertFields.put("status", "open");
        alertFields.put("disposition", "");
        alertFields.put("disposition_by", "");
        alertFields.put("disposition_at", "0");
        alertFields.put("disposition_note", "");
        alertFields.put("related_logs", JSON.toJSONString(logs));
        jedis.hmset(alertKey, alertFields);
        jedis.expire(alertKey, ALERT_TTL);

        // 写入 ZSET 索引
        jedis.zadd(ALERTS_ZSET_KEY, now, alertId);
        if (userId != null && !userId.isEmpty()) {
            jedis.zadd(ALERTS_USER_ZSET_PREFIX + userId, now, alertId);
        }
        if (agentId != null && !agentId.isEmpty()) {
            jedis.zadd(ALERTS_AGENT_ZSET_PREFIX + agentId, now, alertId);
        }
        jedis.zadd(ALERTS_STATUS_ZSET_PREFIX + "open", now, alertId);

        // 告警计数累计到画像（仅当画像已存在，避免为未构建画像创建空壳）
        // 解决仪表盘/画像 total_alerts 与告警中心一致性问题
        incrementProfileAlertCount(jedis, PROFILE_USER_PREFIX, userId);
        incrementProfileAlertCount(jedis, PROFILE_AGENT_PREFIX, agentId);

        // 去重键已在上方用 SET NX EX 原子设置
        return true;
    }

    /**
     * 告警创建时累加画像 total_alerts（Lua 原子，仅当画像存在时）。
     */
    private void incrementProfileAlertCount(Jedis jedis, String prefix, String entityId) {
        if (entityId == null || entityId.isEmpty() || "null".equals(entityId)) {
            return;
        }
        String profileKey = prefix + entityId;
        if (!jedis.exists(profileKey)) {
            return;
        }
        List<String> luaArgs = new ArrayList<>();
        luaArgs.add(String.valueOf(PROFILE_TTL));
        luaArgs.add("total_alerts"); luaArgs.add("1");
        jedis.eval(LUA_MERGE_PROFILE_NUMERIC, 1, evalArgs(profileKey, luaArgs));
    }

    // ==================== 告警查询 ====================

    @Override
    public Map<String, Object> getAlerts(String status, String riskType, String riskLevel, String userId,
        String agentId, long startTime, long endTime, int page, int pageSize) {
        Map<String, Object> result = new LinkedHashMap<>();
        try (Jedis jedis = createJedis()) {
            // 选择索引：优先按状态/用户/智能体过滤，否则用全局 ZSET
            String indexKey = ALERTS_ZSET_KEY;
            if (status != null && !status.isEmpty()) {
                indexKey = ALERTS_STATUS_ZSET_PREFIX + status;
            } else if (userId != null && !userId.isEmpty()) {
                indexKey = ALERTS_USER_ZSET_PREFIX + userId;
            } else if (agentId != null && !agentId.isEmpty()) {
                indexKey = ALERTS_AGENT_ZSET_PREFIX + agentId;
            }

            long min = startTime > 0 ? startTime : 0;
            long max = endTime > 0 ? endTime : System.currentTimeMillis() + 60000;
            // 防御性入参钳制：page<1 归一为 1；pageSize<1 归一为默认值并按 [1, MAX_PAGE_SIZE] 钳制上限
            if (page < 1) {
                page = 1;
            }
            if (pageSize < 1) {
                pageSize = DEFAULT_PAGE_SIZE;
            } else if (pageSize > MAX_PAGE_SIZE) {
                pageSize = MAX_PAGE_SIZE;
            }
            // 用 long 计算 offset 规避 (page-1)*pageSize 溢出；offset>=total 直接返回空页，
            // 避免负 offset(page<=0) 或超大 offset 触发 Redis "value is out of range"
            long offset = (long) (page - 1) * pageSize;

            // 入参归一化: 首尾空白会让精确匹配静默落空
            riskType = riskType == null ? null : riskType.trim();
            riskLevel = riskLevel == null ? null : riskLevel.trim();
            // risk_type/risk_level 没有 ZSET 索引, 必须在分页前过滤:
            // 若先分页再过滤, 页内条数会被削少, 且 total 仍是未过滤值, 前端翻页会出现空页。
            boolean hasFieldFilter = (riskType != null && !riskType.isEmpty())
                || (riskLevel != null && !riskLevel.isEmpty());
            List<Map<String, Object>> alerts = new ArrayList<>();
            long matchedTotal;
            boolean totalCapped = false;
            if (!hasFieldFilter) {
                matchedTotal = jedis.zcount(indexKey, min, max);
                // ZREVRANGEBYSCORE 降序取分页：Jedis 签名为 (offset, count)，count 恒为 pageSize
                Set<String> alertIds = offset >= matchedTotal
                    ? Collections.<String>emptySet()
                    : jedis.zrevrangeByScore(indexKey, max, min, (int) offset, pageSize);
                alerts.addAll(fetchAlerts(jedis, alertIds));
            } else {
                FilterScanResult scanned = scanAlerts(jedis, indexKey, min, max, riskType, riskLevel, offset, pageSize, alerts);
                matchedTotal = scanned.matched;
                totalCapped = scanned.capped;
            }

            result.put("list", alerts);
            result.put("total", matchedTotal);
            if (totalCapped) {
                // 命中扫描上限时 total 只是已扫描范围内的匹配数, 显式告知, 避免被误读为全量
                result.put("totalCapped", true);
            }
            result.put("page", page);
            result.put("pageSize", pageSize);
        } catch (JedisConnectionException e) {
            log.error("getAlerts failed", e);
            result.put("list", Collections.emptyList());
            result.put("total", 0);
        }
        return result;
    }

    // Pipeline 批量取告警详情, 顺序与传入 id 顺序一致(即分数降序, 新到旧)
    private List<Map<String, Object>> fetchAlerts(Jedis jedis, Set<String> alertIds) {
        List<Map<String, Object>> alerts = new ArrayList<>();
        if (alertIds.isEmpty()) {
            return alerts;
        }
        Pipeline pipeline = jedis.pipelined();
        List<Response<Map<String, String>>> responses = new ArrayList<>();
        for (String alertId : alertIds) {
            responses.add(pipeline.hgetAll(ALERT_KEY_PREFIX + alertId));
        }
        pipeline.sync();
        for (Response<Map<String, String>> resp : responses) {
            Map<String, String> data = resp.get();
            if (!data.isEmpty()) {
                alerts.add(new LinkedHashMap<String, Object>(data));
            }
        }
        return alerts;
    }

    // 字段过滤查询的结果: matched=匹配总数, capped=因扫描上限未覆盖全量
    private static final class FilterScanResult {
        private final long matched;
        private final boolean capped;

        private FilterScanResult(long matched, boolean capped) {
            this.matched = matched;
            this.capped = capped;
        }
    }

    // 字段过滤型查询: 按分数降序分批扫描索引, 过滤后取目标页, 返回匹配总数(供 total 使用)。
    // 扫描上限 ALERT_FILTER_SCAN_MAX 用于兜底时延, 命中上限时 capped=true。
    private FilterScanResult scanAlerts(Jedis jedis, String indexKey, long min, long max, String riskType,
        String riskLevel, long offset, int pageSize, List<Map<String, Object>> out) {
        long matched = 0;
        int cursor = 0;
        int scanned = 0;
        boolean exhausted = false;
        // 分批按 offset 游标读取不是快照读, 期间新告警写入会使窗口整体位移, 按 id 去重兜底
        Set<String> seen = new HashSet<>();
        while (scanned < ALERT_FILTER_SCAN_MAX) {
            int want = Math.min(ALERT_FILTER_SCAN_BATCH, ALERT_FILTER_SCAN_MAX - scanned);
            Set<String> ids = jedis.zrevrangeByScore(indexKey, max, min, cursor, want);
            if (ids.isEmpty()) {
                exhausted = true;
                break;
            }
            cursor += ids.size();
            scanned += ids.size();
            Set<String> fresh = new LinkedHashSet<>();
            for (String id : ids) {
                if (seen.add(id)) {
                    fresh.add(id);
                }
            }
            for (Map<String, Object> alert : fetchAlerts(jedis, fresh)) {
                if (riskType != null && !riskType.isEmpty()
                    && !riskType.equals(alert.get("risk_type"))) {
                    continue;
                }
                if (riskLevel != null && !riskLevel.isEmpty()
                    && !riskLevel.equalsIgnoreCase((String) alert.get("risk_level"))) {
                    continue;
                }
                if (matched >= offset && matched < offset + pageSize) {
                    out.add(alert);
                }
                matched++;
            }
            if (ids.size() < want) {
                exhausted = true;
                break;
            }
        }
        // 恰好扫满上限时再探一条: 区分"刚好扫完"与"确有更多数据", 避免误报 capped
        if (!exhausted && jedis.zrevrangeByScore(indexKey, max, min, cursor, 1).isEmpty()) {
            exhausted = true;
        }
        return new FilterScanResult(matched, !exhausted);
    }

    @Override
    public Map<String, Object> getAlertDetail(String alertId) {
        try (Jedis jedis = createJedis()) {
            Map<String, String> data = jedis.hgetAll(ALERT_KEY_PREFIX + alertId);
            if (data.isEmpty()) {
                return Collections.emptyMap();
            }
            return new LinkedHashMap<>(data);
        } catch (JedisConnectionException e) {
            log.error("getAlertDetail failed", e);
            return Collections.emptyMap();
        }
    }

    // ==================== 告警处置（方案 6.3） ====================

    @Override
    public boolean updateAlertDisposition(String alertId, String disposition, String disposer, String note,
        Integer ttl) {
        try (Jedis jedis = createJedis()) {
            String alertKey = ALERT_KEY_PREFIX + alertId;
            Map<String, String> alert = jedis.hgetAll(alertKey);
            if (alert.isEmpty()) {
                // 目标不存在必须让调用方知道: 静默成功会让"处置已生效"变成假象
                return false;
            }
            long now = System.currentTimeMillis();
            String safeNote = note == null ? "" : note;
            if (safeNote.length() > DISPOSITION_NOTE_MAX) {
                // 按码点边界截断, 避免把 emoji 等增补字符的代理对切一半
                int cut = DISPOSITION_NOTE_MAX;
                if (Character.isHighSurrogate(safeNote.charAt(cut - 1))) {
                    cut--;
                }
                safeNote = safeNote.substring(0, cut);
            }
            String safeDisposer = nullSafe(disposer);

            Map<String, String> updates = new LinkedHashMap<>();
            updates.put("disposition", disposition);
            updates.put("disposition_by", safeDisposer);
            updates.put("disposition_at", String.valueOf(now));
            updates.put("disposition_note", safeNote);

            // 状态映射: degrade_config 已在 Controller 拒绝, 此处只处理三种落地的动作
            String newStatus = "acknowledged";
            if ("blacklist".equals(disposition)) {
                newStatus = "resolved";
            } else if ("false_positive".equals(disposition)) {
                newStatus = "false_positive";
            }
            updates.put("status", newStatus);

            String oldStatus = alert.get("status");
            // 状态索引同时用于排序与时间窗统计, score 必须沿用告警创建时刻, 否则处置后告警会移位
            long indexScore = resolveAlertScore(jedis, oldStatus, alertId, alert);

            // 告警状态与其状态索引放在同一事务里, 避免只改一半
            Transaction tx = jedis.multi();
            tx.hmset(alertKey, updates);
            // 仅在状态真正变化时迁移索引: 重复处置同一状态若先 zrem 又不补回, 会把告警从索引里抹掉
            if (oldStatus == null) {
                tx.zadd(ALERTS_STATUS_ZSET_PREFIX + newStatus, indexScore, alertId);
            } else if (!oldStatus.equals(newStatus)) {
                tx.zrem(ALERTS_STATUS_ZSET_PREFIX + oldStatus, alertId);
                tx.zadd(ALERTS_STATUS_ZSET_PREFIX + newStatus, indexScore, alertId);
            }
            List<Object> txResults = tx.exec();
            // 事务内单条命令失败不会抛异常, 而是把异常对象放回结果列表, 必须显式检查
            if (txResults == null) {
                throw new JedisDataException("disposition transaction discarded, alertId=" + alertId);
            }
            for (Object txResult : txResults) {
                if (txResult instanceof Exception) {
                    throw new JedisDataException("disposition transaction failed, alertId=" + alertId,
                        (Exception) txResult);
                }
            }

            String userId = alert.get("user_id");
            String agentId = alert.get("agent_id");
            if ("blacklist".equals(disposition)) {
                int blacklistTtl = normalizeBlacklistTtl(ttl);
                JSONObject blacklistEntry = new JSONObject();
                blacklistEntry.put("reason", nullSafe(alert.get("description")));
                blacklistEntry.put("alert_id", alertId);
                blacklistEntry.put("disposition_by", safeDisposer);
                blacklistEntry.put("disposition_note", safeNote);
                boolean written = writeBlacklist(jedis, BLACKLIST_USER_PREFIX + nullSafe(userId), userId, alertId,
                    blacklistEntry, blacklistTtl);
                written |= writeBlacklist(jedis, BLACKLIST_AGENT_PREFIX + nullSafe(agentId), agentId, alertId,
                    blacklistEntry, blacklistTtl);
                if (!written) {
                    // 告警没有可封禁对象时不能装作已生效
                    log.warn("blacklist disposition has no valid target, alertId={} user={} agent={}", alertId,
                        userId, agentId);
                }
            } else {
                // 改判即解封: 只删"由本告警写入"的键, 避免误删其他告警的拉黑
                revokeBlacklist(jedis, BLACKLIST_USER_PREFIX + nullSafe(userId), userId, alertId);
                revokeBlacklist(jedis, BLACKLIST_AGENT_PREFIX + nullSafe(agentId), agentId, alertId);
            }

            updateProfileDisposition(jedis, PROFILE_USER_PREFIX, DISPOSITION_SEEN_USER_PREFIX, userId, alertId,
                disposition, safeDisposer, now);
            updateProfileDisposition(jedis, PROFILE_AGENT_PREFIX, DISPOSITION_SEEN_AGENT_PREFIX, agentId, alertId,
                disposition, safeDisposer, now);
            return true;
        }
    }

    /**
     * 处置反馈写入画像（方案 阶段五 任务 2）。
     * 累计 total_disposed_alerts，按处置类型分别累计 total_blacklisted / total_false_positives，
     * 并记录最近一次处置动作 last_disposition / last_disposition_at / last_disposition_by。
     *
     * <p>三个计数都是"发生过该处置的告警数"(按告警去重)，不是当前生效的封禁数量;
     * 同一告警先拉黑再改判仍会同时计入两个子计数。
     */
    private void updateProfileDisposition(Jedis jedis, String profilePrefix, String seenPrefix, String entityId,
        String alertId, String disposition, String disposer, long now) {
        if (entityId == null || entityId.isEmpty() || "null".equals(entityId)) {
            return;
        }
        String profileKey = profilePrefix + entityId;
        // 仅当画像存在时更新，避免为已失效实体创建空壳画像
        if (!jedis.exists(profileKey)) {
            return;
        }
        // total_disposed_alerts 语义是"被处置告警数": 同一告警重复处置只累计一次
        String seenKey = seenPrefix + entityId;
        List<String> luaArgs = new ArrayList<>();
        luaArgs.add(String.valueOf(PROFILE_TTL));
        if (markDispositionCounted(jedis, seenKey, alertId, "disposed")) {
            luaArgs.add("total_disposed_alerts"); luaArgs.add("1");
        }
        if ("blacklist".equals(disposition) && markDispositionCounted(jedis, seenKey, alertId, "blacklist")) {
            luaArgs.add("total_blacklisted"); luaArgs.add("1");
        } else if ("false_positive".equals(disposition)
            && markDispositionCounted(jedis, seenKey, alertId, "false_positive")) {
            luaArgs.add("total_false_positives"); luaArgs.add("1");
        }
        if (luaArgs.size() > 1) {
            // 数值字段走 Lua 原子合并（沿用方案 5.3）
            jedis.eval(LUA_MERGE_PROFILE_NUMERIC, 1, evalArgs(profileKey, luaArgs));
        }

        // 非数值字段直接 HMSET
        Map<String, String> metaFields = new LinkedHashMap<>();
        metaFields.put("last_disposition", disposition != null ? disposition : "");
        metaFields.put("last_disposition_at", String.valueOf(now));
        metaFields.put("last_disposition_by", disposer != null ? disposer : "");
        jedis.hmset(profileKey, metaFields);
    }

    /**
     * 幂等计数: 同一告警的同一种处置只统计一次。
     *
     * <p>计数键独立于 {@code agent_behavior:profile:*} 前缀, 避免被画像枚举(SCAN profile 前缀)当成画像。
     */
    private boolean markDispositionCounted(Jedis jedis, String seenKey, String alertId, String counter) {
        boolean first = jedis.sadd(seenKey, alertId + ":" + counter) == 1;
        // 只在集合新建时设 TTL: 每次新增都续期会让集合跟着处置量无限增长, 永不被回收
        if (first && jedis.ttl(seenKey) < 0) {
            jedis.expire(seenKey, PROFILE_TTL);
        }
        return first;
    }

    /** 取告警在时间序索引中的原始 score, 保证状态迁移不改变其时间位置。 */
    private long resolveAlertScore(Jedis jedis, String oldStatus, String alertId, Map<String, String> alert) {
        if (oldStatus != null) {
            Double score = jedis.zscore(ALERTS_STATUS_ZSET_PREFIX + oldStatus, alertId);
            if (score != null) {
                return score.longValue();
            }
        }
        Double globalScore = jedis.zscore(ALERTS_ZSET_KEY, alertId);
        if (globalScore != null) {
            return globalScore.longValue();
        }
        String timestamp = alert.get("timestamp");
        if (timestamp != null) {
            try {
                return Long.parseLong(timestamp);
            } catch (NumberFormatException e) {
                log.warn("alert {} has non-numeric timestamp {}", alertId, timestamp);
            }
        }
        return System.currentTimeMillis();
    }

    /** 黑名单有效期: 缺省 7 天, 其余按前端可选区间夹取。 */
    private static int normalizeBlacklistTtl(Integer ttl) {
        if (ttl == null) {
            return DEFAULT_BLACKLIST_TTL;
        }
        return Math.max(BLACKLIST_TTL_MIN, Math.min(ttl, BLACKLIST_TTL_MAX));
    }

    /**
     * 写黑名单, 返回 true 表示该实体已处于本方法负责的封禁状态; 告警没有可封禁对象时返回 false。
     *
     * <p>有效期与归属一起决定, 二者必须来自同一条处置:
     * <ul>
     *   <li>同一告警重复处置: 只允许缩短, 不允许续期, 防止反复点击把封禁无限延长;</li>
     *   <li>其他告警且期限不短于既有封禁: 由本次处置接管, 归属改为本次告警;</li>
     *   <li>其他告警但期限更短: 整条记录保持原样, 否则一次短处置就能把长封禁连归属一起撤掉。</li>
     * </ul>
     */
    private boolean writeBlacklist(Jedis jedis, String key, String entityId, String alertId, JSONObject entry,
        int ttlSeconds) {
        if (entityId == null || entityId.isEmpty() || "null".equals(entityId)) {
            return false;
        }
        Long remaining = jedis.ttl(key);
        int effectiveTtl = ttlSeconds;
        if (remaining != null && remaining > 0) {
            boolean sameAlert = alertId.equals(parseAlertId(jedis.get(key)));
            if (sameAlert) {
                effectiveTtl = (int) Math.min(remaining.longValue(), (long)ttlSeconds);
            } else if ((long)ttlSeconds < remaining.longValue()) {
                // 既有封禁更久: 不写内容也不改归属, 避免弱处置撤销强封禁
                return true;
            }
        }
        JSONObject stored = new JSONObject();
        stored.putAll(entry);
        // 落库的过期时刻必须与真实 TTL 对齐, 否则界面与审计看到的有效期都是错的
        stored.put("expire_at", System.currentTimeMillis() + (long)effectiveTtl * 1000);
        jedis.setex(key, effectiveTtl, stored.toJSONString());
        return true;
    }

    /**
     * 解封: 仅删除由该告警写入的黑名单键, 其他来源的封禁保持不动。
     *
     * <p>一个用户/智能体只保留一条封禁记录, {@code alert_id} 记录最后处置它的告警; 因此改判只对
     * "最后一次拉黑"生效, 更早的告警被判误报时封禁仍由后续告警支撑。
     */
    private void revokeBlacklist(Jedis jedis, String key, String entityId, String alertId) {
        if (entityId == null || entityId.isEmpty() || "null".equals(entityId)) {
            return;
        }
        String value = jedis.get(key);
        if (value == null) {
            return;
        }
        if (alertId.equals(parseAlertId(value))) {
            jedis.del(key);
        }
    }

    /** 取黑名单条目的写入方告警 id; 内容异常返回 null, 调用方据此不动该键。 */
    private static String parseAlertId(String blacklistJson) {
        if (blacklistJson == null) {
            return null;
        }
        try {
            return JSON.parseObject(blacklistJson).getString("alert_id");
        } catch (Exception e) {
            // 保留原键, 交人工核查, 避免误删有效封禁
            log.warn("blacklist entry is not parsable, left untouched: {}", blacklistJson);
            return null;
        }
    }

    // ==================== 行为统计与时间线 ====================

    @Override
    public Map<String, Object> getBehaviorStats(long startTime, long endTime) {
        Map<String, Object> result = new LinkedHashMap<>();
        try (Jedis jedis = createJedis()) {
            long min = startTime > 0 ? startTime : 0;
            long max = endTime > 0 ? endTime : System.currentTimeMillis() + 60000;

            // 告警统计
            long totalAlerts = jedis.zcount(ALERTS_ZSET_KEY, min, max);
            long openAlerts = jedis.zcount(ALERTS_STATUS_ZSET_PREFIX + "open", min, max);
            long resolvedAlerts = jedis.zcount(ALERTS_STATUS_ZSET_PREFIX + "resolved", min, max);
            long acknowledgedAlerts = jedis.zcount(ALERTS_STATUS_ZSET_PREFIX + "acknowledged", min, max);
            long falsePositiveAlerts = jedis.zcount(ALERTS_STATUS_ZSET_PREFIX + "false_positive", min, max);

            // 画像统计
            long userProfiles = scanKeys(jedis, PROFILE_USER_PREFIX + "*").size();
            long agentProfiles = scanKeys(jedis, PROFILE_AGENT_PREFIX + "*").size();

            // 按风险类型统计 + 收集 KPI 所需指标（逆序分页覆盖区间内全量告警, 超出上限时保留最近数据）
            Map<String, Integer> alertsByType = new LinkedHashMap<>();
            Map<String, Integer> alertsByLevel = new LinkedHashMap<>();
            // Top 风险实体聚合：entityId -> [alertCount, maxRiskScore, sumRiskScore]
            Map<String, long[]> userAlertStats = new HashMap<>();
            Map<String, long[]> agentAlertStats = new HashMap<>();
            long sumDispositionMinutes = 0;
            long disposedCount = 0;
            long untrustedAlerts = 0;
            Set<String> highRiskSessions = new HashSet<>();
            Set<String> highRiskSessionsReplayable = new HashSet<>();
            // 逆序 offset 分页遇上并发写入时，后续成员下标会整体后移，导致上一页末尾被重复读到；按 id 去重
            Set<String> seenAlertIds = new HashSet<>();
            int offset = 0;
            while (true) {
                Set<String> page = jedis.zrevrangeByScore(
                    ALERTS_ZSET_KEY, max, min, offset, STATS_AGG_BATCH);
                if (page == null || page.isEmpty()) {
                    break;
                }
                List<String> pageIds = new ArrayList<>(page.size());
                for (String alertId : page) {
                    if (seenAlertIds.add(alertId)) {
                        pageIds.add(alertId);
                    }
                }
                if (pageIds.isEmpty()) {
                    // 整页都是重复成员，直接推进下标
                    offset += page.size();
                    continue;
                }
                Pipeline pipe = jedis.pipelined();
                List<Response<Map<String, String>>> responses = new ArrayList<>(pageIds.size());
                for (String alertId : pageIds) {
                    responses.add(pipe.hgetAll(ALERT_KEY_PREFIX + alertId));
                }
                pipe.sync();
                for (Response<Map<String, String>> response : responses) {
                    Map<String, String> alert = response.get();
                    if (alert == null || alert.isEmpty()) {
                        continue;
                    }
                    String riskType = alert.get("risk_type");
                    if (riskType != null) {
                        alertsByType.merge(riskType, 1, Integer::sum);
                    }
                    String riskLevel = alert.get("risk_level");
                    if (riskLevel != null) {
                        alertsByLevel.merge(riskLevel, 1, Integer::sum);
                    }
                    // 聚合 Top 风险用户/智能体（按告警数 + 最高/均值告警风险分）
                    int score = (int) parseLongSafe(alert.get("risk_score"));
                    String aUserId = alert.get("user_id");
                    // 空串/"null"/匿名桶都算身份未解析: 计入 untrusted 提示, 不进 Top 榜
                    if (aUserId == null || aUserId.isEmpty() || "null".equals(aUserId)
                        || UNRESOLVED_IDENTITIES.contains(aUserId)) {
                        untrustedAlerts++;
                    } else {
                        long[] us = userAlertStats.computeIfAbsent(aUserId, k -> new long[3]);
                        us[0]++;
                        us[2] += score;
                        if (score > us[1]) {
                            us[1] = score;
                        }
                    }
                    String aAgentId = alert.get("agent_id");
                    if (aAgentId != null && !aAgentId.isEmpty() && !"null".equals(aAgentId)) {
                        long[] as = agentAlertStats.computeIfAbsent(aAgentId, k -> new long[3]);
                        as[0]++;
                        as[2] += score;
                        if (score > as[1]) {
                            as[1] = score;
                        }
                    }
                    // 平均处置时长：disposition_at - timestamp
                    String dispositionAtStr = alert.get("disposition_at");
                    if (dispositionAtStr != null) {
                        long dispositionAt = parseLongSafe(dispositionAtStr);
                        if (dispositionAt > 0) {
                            long ts = parseLongSafe(alert.get("timestamp"));
                            if (dispositionAt > ts) {
                                sumDispositionMinutes += (dispositionAt - ts) / 60000L;
                                disposedCount++;
                            }
                        }
                    }
                    // 高风险会话回放成功率的分母：此处只收集 session, 循环外一次性管道判活
                    if ("high".equals(riskLevel) || "critical".equals(riskLevel)) {
                        String sessionId = alert.get("session_id");
                        if (sessionId != null && !sessionId.isEmpty()) {
                            highRiskSessions.add(sessionId);
                        }
                    }
                }
                offset += page.size();
                if (seenAlertIds.size() >= STATS_AGG_MAX) {
                    break;
                }
            }
            // 回放判活：把逐个 ZCARD 收敛为一次管道往返, 避免样本上限放大到 2 万后出现万级串行 RTT
            if (!highRiskSessions.isEmpty()) {
                List<String> replaySessions = new ArrayList<>(highRiskSessions);
                Pipeline replayPipe = jedis.pipelined();
                List<Response<Long>> replayCounts = new ArrayList<>(replaySessions.size());
                for (String sessionId : replaySessions) {
                    replayCounts.add(replayPipe.zcard("agent_audit:" + sessionId));
                }
                replayPipe.sync();
                for (int i = 0; i < replaySessions.size(); i++) {
                    Long sessionAuditCount = replayCounts.get(i).get();
                    if (sessionAuditCount != null && sessionAuditCount > 0) {
                        highRiskSessionsReplayable.add(replaySessions.get(i));
                    }
                }
            }
            // 只有真的撞到上限才算截断：并发写入会让 offset 分页跳过个别成员，不能因此误报「超出上限」
            boolean statsTruncated = seenAlertIds.size() >= STATS_AGG_MAX
                && totalAlerts > seenAlertIds.size();

            // Top 风险用户/智能体（按告警数降序取 Top 5）
            result.put("top_risk_users", buildTopRiskList(jedis, PROFILE_USER_PREFIX, userAlertStats));
            result.put("top_risk_agents", buildTopRiskList(jedis, PROFILE_AGENT_PREFIX, agentAlertStats));

            result.put("total_alerts", totalAlerts);
            // 卡片文案为「今日告警」, 必须单独按当日 00:00 统计, 不能用累计 total_alerts
            result.put("today_alerts", countTodayAlerts(jedis));
            result.put("open_alerts", openAlerts);
            result.put("resolved_alerts", resolvedAlerts);
            result.put("acknowledged_alerts", acknowledgedAlerts);
            result.put("false_positive_alerts", falsePositiveAlerts);
            // 去重后的高风险会话数, 由后端给出, 前端不再用告警条数冒充
            result.put("high_risk_sessions", highRiskSessions.size());
            result.put("untrusted_alerts", untrustedAlerts);
            result.put("stats_truncated", statsTruncated);
            result.put("user_profiles", userProfiles);
            result.put("agent_profiles", agentProfiles);
            result.put("alerts_by_type", alertsByType);
            result.put("alerts_by_level", alertsByLevel);

            // ===== KPI 指标（方案 6.2 / 阶段五 任务 4） =====
            // 比率统一返回 0~1, 目标值用可读单位下发, 避免前端二次折算
            Map<String, Object> kpi = new LinkedHashMap<>();

            // 1. 误报率：false_positive 处置数 / 总告警数（目标 ≤15%）
            //    无告警时无样本可算，不能返回 0.0 冒充达标
            if (totalAlerts > 0) {
                kpi.put("falsePositiveRate", roundRate((double) falsePositiveAlerts / totalAlerts));
            } else {
                kpi.put("falsePositiveRate", null);
                kpi.put("falsePositiveRateNote", "no alert in range");
            }
            kpi.put("falsePositiveRateTarget", "<=15%");

            // 2. 平均处置时长（分钟）：disposed 告警 disposition_at - timestamp 均值（目标 <30min）
            if (disposedCount > 0) {
                kpi.put("avgDispositionMinutes", roundRate((double) sumDispositionMinutes / disposedCount));
            } else {
                kpi.put("avgDispositionMinutes", null);
                kpi.put("avgDispositionMinutesNote", "no disposed alert in range");
            }
            kpi.put("avgDispositionMinutesTarget", "<30min");

            // 3. 异常会话检出率：人工确认数 / 规则命中数
            //    人工确认 = 已处置（resolved+acknowledged），规则命中 = 总告警（目标 ≥85%）
            long humanConfirmed = resolvedAlerts + acknowledgedAlerts;
            if (totalAlerts > 0) {
                kpi.put("anomalyDetectRate", roundRate((double) humanConfirmed / totalAlerts));
            } else {
                kpi.put("anomalyDetectRate", null);
                kpi.put("anomalyDetectRateNote", "no alert in range");
            }
            kpi.put("anomalyDetectRateTarget", ">=85%");

            // 4. 高风险会话回放成功率：无高风险会话时返回 null, 不能用 1.0 冒充达标
            if (highRiskSessions.isEmpty()) {
                kpi.put("replaySuccessRate", null);
                kpi.put("replaySuccessRateNote", "no high/critical alert in range");
            } else {
                kpi.put("replaySuccessRate",
                    roundRate((double) highRiskSessionsReplayable.size() / highRiskSessions.size()));
            }
            kpi.put("replaySuccessRateTarget", ">=99%");

            // 5. 实时告警到达率：分母 agent_session:*:meta 当前无写入方，取不到活跃会话时返回 null
            //    已知无埋点写入，直接返回 null 并保留 Note，不再每次请求做一次全 keyspace SCAN
            kpi.put("alertArrivalRate", null);
            kpi.put("alertArrivalRateNote", "active session meta is empty (no writer yet)");
            kpi.put("alertArrivalRateTarget", ">=95%");

            // 6. 高风险前置拦截率：blacklist 拦截的请求数 / 触发 high/critical 告警的会话数（目标 ≥90%）
            //    需 Wasm 上报 blacklist 命中计数（方案未落地埋点），本期返回 null + 说明
            kpi.put("blockInterceptRate", null);
            kpi.put("blockInterceptRateTarget", ">=90%");
            kpi.put("blockInterceptRateNote",
                "needs Wasm blacklist hit counter instrumentation");

            // 7. 策略迭代闭环周期：规则阈值变更到误报率下降的周期（目标 ≤7 天）
            //    需 RuleFeedbackTask 变更记录 + 后续误报率对比，本期返回最近变更距今（天）
            Long policyIterateDays = computePolicyIterateDays(jedis);
            kpi.put("policyIterateDays", policyIterateDays);
            kpi.put("policyIterateDaysTarget", "<=7d");
            if (policyIterateDays == null) {
                kpi.put("policyIterateDaysNote", "no rule change record yet");
            }

            result.put("kpi", kpi);
        } catch (JedisConnectionException e) {
            log.error("getBehaviorStats failed", e);
        }
        return result;
    }

    /** 今日告警数（产品时区当日 00:00 起），与累计 total_alerts 区分开。 */
    private long countTodayAlerts(Jedis jedis) {
        java.time.ZoneId zone = resolveZone(jedis);
        long todayStart = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli();
        return jedis.zcount(ALERTS_ZSET_KEY, todayStart, System.currentTimeMillis() + 60000);
    }

    /**
     * 策略迭代闭环周期：最近一次规则阈值变更距今天数（方案 阶段五 KPI 7）。
     * 由 RuleFeedbackTask 写入 agent_behavior:rule_changes:zset，score=变更时间。
     */
    private Long computePolicyIterateDays(Jedis jedis) {
        try {
            Set<String> latest = jedis.zrevrange("agent_behavior:rule_changes:zset", 0, 0);
            if (latest == null || latest.isEmpty()) {
                return null;
            }
            // score 即变更时间戳
            Double score = jedis.zscore("agent_behavior:rule_changes:zset", latest.iterator().next());
            if (score == null) {
                return null;
            }
            long changedAt = score.longValue();
            long elapsedDays = (System.currentTimeMillis() - changedAt) / 86400000L;
            return elapsedDays;
        } catch (Exception e) {
            return null;
        }
    }

    private static double roundRate(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /**
     * 构建 Top 风险实体列表（按告警数降序，Top 5）。
     * 每条包含：entity_id, alert_count, max_risk_score, avg_alert_risk_score（告警风险分均值 0~100）。
     * 风险分与榜单排序同源（告警 risk_score），不用画像 7 天全流量均分，避免口径与量级错配。
     */
    private List<Map<String, Object>> buildTopRiskList(Jedis jedis, String profilePrefix,
        Map<String, long[]> stats) {
        List<Map<String, Object>> top = new ArrayList<>();
        if (stats == null || stats.isEmpty()) {
            return top;
        }
        stats.entrySet().stream()
            .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
            .limit(5)
            .forEach(e -> {
                long alertCount = e.getValue()[0];
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("entity_id", e.getKey());
                item.put("alert_count", alertCount);
                item.put("max_risk_score", e.getValue()[1]);
                item.put("avg_alert_risk_score", alertCount > 0
                    ? Math.round(e.getValue()[2] * 10.0 / alertCount) / 10.0 : 0);
                // 用户名与会话数取自用户画像（智能体画像无这两个字段）
                if (PROFILE_USER_PREFIX.equals(profilePrefix)) {
                    List<String> profile = jedis.hmget(profilePrefix + e.getKey(), "user_name", "total_sessions");
                    String name = profile.get(0);
                    item.put("user_name", name != null ? name : e.getKey());
                    // 画像缺失时返回 null 而不是 0：页面上「会话数 0」会被读成该用户没有任何会话
                    String sessions = profile.get(1);
                    item.put("total_sessions", sessions != null ? parseLongSafe(sessions) : null);
                }
                top.add(item);
            });
        return top;
    }

    @Override
    public Map<String, Object> getBehaviorTimeline(long startTime, long endTime, String granularity) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> timeline = new ArrayList<>();
        try (Jedis jedis = createJedis()) {
            long now = System.currentTimeMillis();
            long max = endTime > 0 ? endTime : now + 60000;
            // 显式 startTime 也要夹进哈希 TTL 窗口: 索引残留成员更老, 否则补零会生成上千个空桶
            long min = Math.max(startTime > 0 ? startTime : 0, now - TIMELINE_MAX_SPAN_MS);
            String bucketUnit = resolveGranularity(granularity, max - min);
            boolean dayBucket = "day".equals(bucketUnit);
            // 天界必须与产品时区一致（默认 Asia/Shanghai），否则 UTC 对齐会把每日 00:00-08:00 的告警算成前一天
            java.time.ZoneId zone = resolveZone(jedis);
            // 告警 ZSET 的 score 即告警发生时刻，直接按 score 分桶，不再逐条读哈希（原实现为 N+1 查询）
            List<Tuple> alerts = new ArrayList<>(
                jedis.zrangeByScoreWithScores(ALERTS_ZSET_KEY, min, max));
            TreeMap<Long, Integer> buckets = new TreeMap<>();
            for (Tuple alert : alerts) {
                buckets.merge(bucketStart((long) alert.getScore(), dayBucket, zone), 1, Integer::sum);
            }
            // 分级序列与总量共用同一次扫描的桶键, 保证同一时间轴; 超出聚合上限时不做分级(前端退回单系列)
            boolean levelsTruncated = alerts.size() > STATS_AGG_MAX;
            Map<String, TreeMap<Long, Integer>> levelBuckets = levelsTruncated
                ? Collections.<String, TreeMap<Long, Integer>>emptyMap()
                : collectAlertLevelBuckets(jedis, alerts, dayBucket, zone);
            // 空桶补零：稀疏点直接连线会画出并不存在的高位趋势。
            // 轴必须覆盖整个请求窗口：起点取窗口首桶而非首个有数据的桶，
            // 否则区间前段无告警时头部桶缺失，X 轴起点随数据漂移（周视图只剩 5 天、今天视图只剩半天）
            List<Long> axis = new ArrayList<>();
            long axisStart = bucketStart(min, dayBucket, zone);
            long lastBucket = Math.max(buckets.isEmpty() ? axisStart : buckets.lastKey(),
                bucketStart(Math.min(max, now), dayBucket, zone));
            for (long cursor = axisStart; cursor <= lastBucket;
                    cursor = nextBucketStart(cursor, dayBucket, zone)) {
                axis.add(cursor);
            }
            for (Long bucket : axis) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("timestamp", bucket);
                point.put("count", buckets.getOrDefault(bucket, 0));
                timeline.add(point);
            }
            result.put("list", timeline);
            result.put("levels", buildLevelSeries(levelBuckets, axis));
            result.put("levels_truncated", levelsTruncated);
            result.put("granularity", bucketUnit);
            result.put("start", min);
            result.put("end", max);
        } catch (JedisConnectionException e) {
            log.error("getBehaviorTimeline failed", e);
        }
        return result;
    }

    /**
     * 按 risk_level 分桶统计趋势。只读 risk_level 单字段并分批 pipeline,
     * 避免逐条 hgetAll（总量序列已按 score 分桶, 这里只为拆分级别）。
     * 哈希已过期的条目取不到字段, 只计入总量, 因此各级别求和可能小于总量。
     */
    private Map<String, TreeMap<Long, Integer>> collectAlertLevelBuckets(
        Jedis jedis, List<Tuple> alerts, boolean dayBucket, java.time.ZoneId zone) {
        Map<String, TreeMap<Long, Integer>> levelBuckets = new LinkedHashMap<>();
        for (int from = 0; from < alerts.size(); from += STATS_AGG_BATCH) {
            int to = Math.min(from + STATS_AGG_BATCH, alerts.size());
            Pipeline pipe = jedis.pipelined();
            List<Response<List<String>>> responses = new ArrayList<>(to - from);
            for (int i = from; i < to; i++) {
                responses.add(pipe.hmget(ALERT_KEY_PREFIX + alerts.get(i).getElement(), "risk_level"));
            }
            pipe.sync();
            for (int i = 0; i < responses.size(); i++) {
                String level = responses.get(i).get().get(0);
                if (level == null || level.isEmpty()) {
                    continue;
                }
                long bucket = bucketStart((long) alerts.get(from + i).getScore(), dayBucket, zone);
                levelBuckets.computeIfAbsent(level, k -> new TreeMap<>()).merge(bucket, 1, Integer::sum);
            }
        }
        return levelBuckets;
    }

    /**
     * 组装分级序列：按严重度降序输出（图例顺序不随告警写入顺序漂移），
     * 未收录的级别值排在已知级别之后并保持原有先后顺序, 每个级别都沿总量轴补零以对齐折线。
     */
    private static List<Map<String, Object>> buildLevelSeries(
        Map<String, TreeMap<Long, Integer>> levelBuckets, List<Long> axis) {
        List<Map<String, Object>> levels = new ArrayList<>();
        List<String> ordered = new ArrayList<>(levelBuckets.keySet());
        ordered.sort(java.util.Comparator.<String>comparingInt(level -> {
            int rank = ALERT_LEVEL_ORDER.indexOf(level);
            return rank < 0 ? ALERT_LEVEL_ORDER.size() : rank;
        }));
        for (String level : ordered) {
            TreeMap<Long, Integer> levelBucket = levelBuckets.get(level);
            List<Map<String, Object>> points = new ArrayList<>(axis.size());
            for (Long bucket : axis) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("timestamp", bucket);
                point.put("count", levelBucket.getOrDefault(bucket, 0));
                points.add(point);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("level", level);
            item.put("points", points);
            levels.add(item);
        }
        return levels;
    }

    /**
     * 分桶粒度：显式 day 用天桶；显式 hour 在跨度超过 7 天时降为天桶；未指定时按跨度自适应。
     */
    private static String resolveGranularity(String requested, long spanMs) {
        long sevenDays = 7L * 86400000L;
        if ("day".equalsIgnoreCase(requested)) {
            return "day";
        }
        if ("hour".equalsIgnoreCase(requested)) {
            return spanMs > sevenDays ? "day" : "hour";
        }
        return spanMs <= 2L * 86400000L ? "hour" : "day";
    }

    /** 取产品时区（与检测规则的 timezone 配置同源），配置异常时回退系统时区。 */
    private java.time.ZoneId resolveZone(Jedis jedis) {
        String timezone = getConfigValue(jedis, "timezone", "Asia/Shanghai");
        try {
            return java.time.ZoneId.of(timezone);
        } catch (Exception e) {
            return java.time.ZoneId.systemDefault();
        }
    }

    /** 桶起点：天桶取时区当日 00:00，小时桶取整点。 */
    private static long bucketStart(long timestamp, boolean dayBucket, java.time.ZoneId zone) {
        java.time.ZonedDateTime t = java.time.Instant.ofEpochMilli(timestamp).atZone(zone);
        if (dayBucket) {
            return t.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
        }
        return t.truncatedTo(java.time.temporal.ChronoUnit.HOURS).toInstant().toEpochMilli();
    }

    /**
     * 下一个桶起点：按日历推进后重新取桶起点，保证与 bucketStart 落在同一键空间
     * （午夜被夏令时跳过的时区，atStartOfDay 不是 00:00，直接取 instant 会与真实桶键错位）。
     */
    private static long nextBucketStart(long bucketStart, boolean dayBucket, java.time.ZoneId zone) {
        java.time.ZonedDateTime t = java.time.Instant.ofEpochMilli(bucketStart).atZone(zone);
        long next = (dayBucket ? t.plusDays(1) : t.plusHours(1)).toInstant().toEpochMilli();
        return bucketStart(next, dayBucket, zone);
    }

    /**
     * 回收残留索引：告警哈希 90 天过期，但索引 ZSET 无 TTL，
     * 哈希消失后成员会永久留在索引里，使 total/open 等计数只增不减。
     */
    @Override
    public void cleanupStaleAlertIndexes() {
        try (Jedis jedis = createJedis()) {
            long cutoff = System.currentTimeMillis() - ALERT_TTL * 1000L;
            // 单轮总预算：全局索引与所有实体索引共享，达到即结束，剩余留给下一轮，
            // 否则「每键 2000」在同键多、成员多时仍会把一次清理拉成数分钟
            int budget = INDEX_REAP_MAX;
            int removed = 0;

            // 全局索引：整页批量判活后再批量 ZREM
            Set<String> stale = jedis.zrangeByScore(ALERTS_ZSET_KEY, 0, cutoff, 0, INDEX_REAP_MAX);
            List<String> deadGlobal = collectExpiredAlertIds(jedis, stale);
            if (!deadGlobal.isEmpty()) {
                jedis.zrem(ALERTS_ZSET_KEY, deadGlobal.toArray(new String[0]));
                for (String status : ALERT_STATUSES) {
                    jedis.zrem(ALERTS_STATUS_ZSET_PREFIX + status, deadGlobal.toArray(new String[0]));
                }
                removed += deadGlobal.size();
                budget -= deadGlobal.size();
            }

            // 实体索引按实体分键，需逐键回收
            for (String prefix : new String[] {ALERTS_USER_ZSET_PREFIX, ALERTS_AGENT_ZSET_PREFIX}) {
                if (budget <= 0) {
                    break;
                }
                for (String indexKey : scanKeys(jedis, prefix + "*")) {
                    if (budget <= 0) {
                        break;
                    }
                    Set<String> members = jedis.zrangeByScore(indexKey, 0, cutoff, 0, budget);
                    // 预算按「扫描量」扣减：全判活为真的键也要计入, 否则空转键多时一轮仍会扫上万次
                    budget -= members.size();
                    List<String> dead = collectExpiredAlertIds(jedis, members);
                    if (dead.isEmpty()) {
                        continue;
                    }
                    // 成员清空后 Redis 会自动删除该 key, 无需再 ZCARD+DEL（DEL 与并发新建告警存在竞态）
                    jedis.zrem(indexKey, dead.toArray(new String[0]));
                    removed += dead.size();
                }
            }
            if (removed > 0) {
                log.info("cleanupStaleAlertIndexes removed {} stale index members", removed);
            }
        } catch (Exception e) {
            log.warn("cleanupStaleAlertIndexes failed", e);
        }
    }

    /** 批量判活：返回告警哈希已过期（不存在）的 id；Pipeline 把 N 次 EXISTS 压成一次往返。 */
    private List<String> collectExpiredAlertIds(Jedis jedis, Set<String> alertIds) {
        List<String> expired = new ArrayList<>();
        if (alertIds == null || alertIds.isEmpty()) {
            return expired;
        }
        List<String> ids = new ArrayList<>(alertIds);
        Pipeline pipe = jedis.pipelined();
        List<Response<Boolean>> exists = new ArrayList<>(ids.size());
        for (String alertId : ids) {
            exists.add(pipe.exists(ALERT_KEY_PREFIX + alertId));
        }
        pipe.sync();
        for (int i = 0; i < ids.size(); i++) {
            if (!Boolean.TRUE.equals(exists.get(i).get())) {
                expired.add(ids.get(i));
            }
        }
        return expired;
    }

    // ==================== 会话图谱（方案 5.6） ====================

    @Override
    public Map<String, Object> getSessionGraph(String sessionId) {
        Map<String, Object> result = new LinkedHashMap<>();
        try (Jedis jedis = createJedis()) {
            // 1. 读取 session 全量审计日志（ZRANGE 升序）
            String auditZsetKey = "agent_audit:" + sessionId;
            Set<String> eventIds = jedis.zrange(auditZsetKey, 0, -1);
            if (eventIds.isEmpty()) {
                result.put("nodes", Collections.emptyList());
                result.put("edges", Collections.emptyList());
                return result;
            }
            List<JSONObject> logs = batchGetLogs(jedis, eventIds);

            // 2. 构建节点与边
            List<Map<String, Object>> nodes = new ArrayList<>();
            List<Map<String, Object>> edges = new ArrayList<>();
            int maxNodes = 50; // 大图折叠阈值
            for (int i = 0; i < logs.size(); i++) {
                JSONObject log = logs.get(i);
                Map<String, Object> node = new LinkedHashMap<>();
                String stepIndex = log.getString("step_index");
                String nodeId = "step-" + i;
                node.put("id", nodeId);
                node.put("step_index", stepIndex);
                node.put("tool_name", log.getString("tool_name"));
                node.put("step_type", log.getString("step_type"));
                node.put("risk_score", log.getIntValue("risk_score"));
                node.put("high_risk", log.getBooleanValue("high_risk"));
                node.put("model", log.getString("model"));
                node.put("timestamp", log.getLongValue("timestamp"));
                nodes.add(node);

                String parentStep = log.getString("parent_step");
                if (parentStep != null && !parentStep.isEmpty()) {
                    Map<String, Object> edge = new LinkedHashMap<>();
                    edge.put("source", parentStep);
                    edge.put("target", nodeId);
                    edge.put("trace_id", log.getString("trace_id"));
                    edges.add(edge);
                } else if (i > 0) {
                    Map<String, Object> edge = new LinkedHashMap<>();
                    edge.put("source", "step-" + (i - 1));
                    edge.put("target", nodeId);
                    edge.put("trace_id", log.getString("trace_id"));
                    edges.add(edge);
                }
            }

            // 3. 大图折叠：节点数 > maxNodes 时标记需折叠（前端处理折叠展示）
            result.put("nodes", nodes);
            result.put("edges", edges);
            result.put("node_count", nodes.size());
            result.put("folded", nodes.size() > maxNodes);
            result.put("max_nodes", maxNodes);
            result.put("session_id", sessionId);
        } catch (JedisConnectionException e) {
            log.error("getSessionGraph failed", e);
            result.put("nodes", Collections.emptyList());
            result.put("edges", Collections.emptyList());
        }
        return result;
    }

    // ==================== 辅助方法（Phase 3） ====================

    private static String nullSafe(String s) {
        return s != null ? s : "";
    }

    private double parseDoubleSafe(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private int getCurrentHour(String timezone) {
        try {
            return java.time.LocalTime.now(java.time.ZoneId.of(timezone)).getHour();
        } catch (Exception e) {
            return java.time.LocalTime.now().getHour(); // 回退到系统时区
        }
    }

    @SuppressWarnings("unchecked")
    private Set<String> parseJsonArrayToSet(String json) {
        if (json == null || json.isEmpty() || "[]".equals(json)) {
            return Collections.emptySet();
        }
        try {
            JSONArray arr = JSON.parseArray(json);
            Set<String> set = new HashSet<>();
            for (Object item : arr) {
                if (item instanceof String) {
                    String v = ((String)item).trim();
                    if (!v.isEmpty()) {
                        set.add(v);
                    }
                }
            }
            return set;
        } catch (Exception e) {
            return Collections.emptySet();
        }
    }

    // 脏值常驻时每轮都会走到这里, 按字段去重, 只在值变化时记一次, 避免按轮次刷屏。
    private final Map<String, String> lastBadAdmission = new ConcurrentHashMap<>();

    private Set<String> loadAdmissionSet(Jedis jedis, String field) {
        String raw = jedis.hget(CONFIG_KEY, field);
        if (raw == null || raw.trim().isEmpty()) {
            lastBadAdmission.remove(field);   // 关闭后清账, 便于再次被写脏时重新告警
            return Collections.emptySet();   // 未配置 = 该规则关闭
        }
        // 非法判定与写侧 normalizeAdmissionConfig 对齐: 解析失败/解析为 null(如字符串 "null")/含非字符串元素。
        // 合法但为空(如 [""])属正常配置(=关闭), 不记 error。
        JSONArray arr;
        try {
            arr = JSON.parseArray(raw);
        } catch (Exception e) {
            arr = null;
        }
        boolean illegal = arr == null;
        Set<String> set = new HashSet<>();
        if (!illegal) {
            for (int i = 0; i < arr.size(); i++) {
                Object item = arr.get(i);
                if (!(item instanceof String)) {
                    illegal = true;
                    break;
                }
                String v = ((String) item).trim();
                if (!isBlankText(v)) {
                    set.add(v);
                }
            }
        }
        if (illegal) {
            set = Collections.emptySet();   // 非法目录一律关闭, 避免半可用目录造成误报
            // put 返回旧值: 同一脏值只在写入时记一次, 判重与记账是同一次原子操作。
            if (!raw.equals(lastBadAdmission.put(field, raw))) {
                log.error("准入目录配置非法(要求 JSON 字符串数组), 该规则已关闭: {}={}",
                    field, clip(raw, 256));
            }
        } else {
            lastBadAdmission.remove(field);
        }
        return set;
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    // 空白名(含全角空格、不换行空格)不能作为准入条目: 它不等于任何真实 model/tool, 却会让规则保持开启。
    private static boolean isBlankText(String s) {
        return s.chars().allMatch(ch -> Character.isWhitespace(ch) || Character.isSpaceChar(ch));
    }

    private String normalizeAdmissionConfig(String key, Object value) {
        if (value == null) {
            throw new IllegalArgumentException(key + " 不能为 null; 如需关闭准入请显式传 []");
        }
        String json = value instanceof String ? ((String) value).trim() : JSON.toJSONString(value);
        if (json.isEmpty()) {
            throw new IllegalArgumentException(key + " 不能为空字符串; 如需关闭准入请显式传 []");
        }
        JSONArray arr;
        try {
            arr = JSON.parseArray(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(key + " 必须是 JSON 字符串数组, 实际值: " + clip(json, 64));
        }
        if (arr == null) {
            // 字符串 "null" 会被 parseArray 解析为 null, 不拦会 NPE -> 500
            throw new IllegalArgumentException(key + " 必须是 JSON 字符串数组, 实际值: " + clip(json, 64));
        }
        // 读侧只收非空白字符串元素, 非字符串/空白元素会被静默丢弃导致"配置成功但规则关闭或永不匹配", 故写入前拦截。
        for (int i = 0; i < arr.size(); i++) {
            Object item = arr.get(i);
            if (!(item instanceof String)) {
                throw new IllegalArgumentException(
                    key + " 第 " + (i + 1) + " 个元素不是字符串, 实际值: " + clip(json, 64));
            }
            if (isBlankText(((String) item).trim())) {
                throw new IllegalArgumentException(
                    key + " 第 " + (i + 1) + " 个元素为空白; 如需关闭准入请显式传 []");
            }
        }
        return json;
    }
}
