/**
 * 审计日志 / 安全事件展示层的唯一入口。
 *
 * 后端 AuditChainServiceImpl 已在输出层归一出 disposition / blocked / timestamp_ms /
 * display_time；这里只做展示与历史数据兜底，避免多页各自挑字符串导致语义再次分叉。
 */
import React from 'react';
import { Descriptions, Tag } from 'antd';
import moment from 'moment';

export type Disposition = 'blocked' | 'alerted' | 'masked' | 'passed';

const LOCAL_TIME_RE = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/;

/** 时间唯一入口：排序/筛选/activeToday 用数值 tsMs，展示用 time。 */
export const formatEventTime = (r: any): { tsMs: number; time: string } => {
  const n = Number(r?.timestamp_ms);
  let tsMs = Number.isFinite(n) && n > 0 ? n : 0;
  if (!tsMs) {
    // 兼容历史数据：UTC ISO 串、带偏移 ISO 串、本地时间串混存。
    const raw = r?.display_time ?? r?.timestamp ?? r?.time ?? r?.lastActiveTime;
    if (typeof raw === 'string' && raw && raw !== '-') {
      if (LOCAL_TIME_RE.test(raw)) {
        // 后端已按 Asia/Shanghai 格式化；直接展示，补 +08:00 求绝对时间，
        // 避免浏览器按自身时区二次解析导致日期/时区再次漂移。
        const parsed = new Date(`${raw.replace(' ', 'T')}+08:00`).getTime();
        return { tsMs: Number.isFinite(parsed) && parsed > 0 ? parsed : 0, time: raw };
      }
      const parsed = new Date(raw).getTime();
      tsMs = Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
    }
  }
  return {
    tsMs,
    time: tsMs
      ? new Date(tsMs).toLocaleString('zh-CN', { hour12: false, timeZone: 'Asia/Shanghai' })
      : '-',
  };
};

/** 处置归一：后端已给 disposition 时直接采用；旧数据按同一套优先级兜底。 */
export const normalizeDisposition = (r: any): Disposition => {
  const d = String(r?.disposition ?? '').toLowerCase();
  if (d === 'blocked' || d === 'alerted' || d === 'masked' || d === 'passed') {
    return d;
  }
  if (r?.blocked === true || r?.blocked === 'true') return 'blocked';
  const types: string[] = Array.isArray(r?.record_types) ? r.record_types.map(String) : [];
  if (types.includes('blocked')) return 'blocked';
  const status = String(r?.status ?? '').toLowerCase();
  const action = String(r?.action ?? '').toLowerCase();
  if (['blocked', 'block'].includes(status) || ['blocked', 'block'].includes(action)) return 'blocked';
  if (status === 'masked') return 'masked';
  if (['alerted', 'monitored', 'detected'].includes(status)
    || ['alert', 'alerted', 'enhance'].includes(action)
    || types.includes('security_event')) return 'alerted';
  return 'passed';
};

const DISPOSITION_COLOR: Record<Disposition, string> = {
  blocked: 'red',
  alerted: 'orange',
  masked: 'orange',
  passed: 'green',
};

/**
 * 枚举字段的中英展示映射（表格 / 抽屉 / 详情 / CSV 唯一来源）。
 * 后端与插件写入的是英文原值（request / blocked / high / deny ...），
 * 中文界面需转成中文，英文界面保留规范英文，未识别值原样透出便于回溯。
 */
type FieldKey = 'direction' | 'action' | 'severity' | 'detectMode';
const FIELD_META: Record<FieldKey, Record<string, { zh: string; en: string; color: string }>> = {
  direction: {
    request: { zh: '请求', en: 'Request', color: 'blue' },
    response: { zh: '响应', en: 'Response', color: 'cyan' },
  },
  action: {
    blocked: { zh: '拦截', en: 'Blocked', color: 'red' },
    alerted: { zh: '告警', en: 'Alerted', color: 'orange' },
    masked: { zh: '脱敏', en: 'Masked', color: 'orange' },
    passed: { zh: '放行', en: 'Passed', color: 'green' },
  },
  severity: {
    critical: { zh: '严重', en: 'Critical', color: 'red' },
    high: { zh: '高', en: 'High', color: 'red' },
    medium: { zh: '中', en: 'Medium', color: 'gold' },
    low: { zh: '低', en: 'Low', color: 'blue' },
  },
  detectMode: {
    deny: { zh: '拦截', en: 'Deny', color: 'red' },
    monitor: { zh: '仅告警', en: 'Monitor', color: 'orange' },
    // PII 插件回填规则 action，中文界面按实际动作显示而非透出英文。
    block: { zh: '拦截', en: 'Block', color: 'red' },
    mask: { zh: '脱敏', en: 'Mask', color: 'orange' },
    alert: { zh: '告警', en: 'Alert', color: 'orange' },
  },
};

/** 枚举值展示文本：中文界面给中文，英文界面给规范英文，未知值/空值原样或 '-'。 */
export const fieldText = (field: FieldKey, value: any, zh = true): string => {
  if (value == null || value === '' || String(value) === '-') return '-';
  const m = FIELD_META[field][String(value).toLowerCase()];
  return m ? (zh ? m.zh : m.en) : String(value);
};

/** 枚举值 Tag 颜色：未知值用默认色。 */
export const fieldColor = (field: FieldKey, value: any): string =>
  FIELD_META[field][String(value ?? '').toLowerCase()]?.color || 'default';

const LONG_TEXT: React.CSSProperties = {
  whiteSpace: 'pre-wrap',
  wordBreak: 'break-all',
  fontFamily: 'monospace',
  fontSize: 12,
};

/**
 * 展示层脱敏：命中内容可能夹带未脱敏的手机号 / 邮箱 / 身份证 / API Key。
 * PII 类事件在入库前已由插件脱敏；这里兜底其他类型（如提示注入）原文里夹带的敏感串。
 */
export const redactContent = (value: any): string => {
  const s = value == null ? '' : String(value);
  if (!s) return '';
  return s
    .replace(/\b\d{17}[\dXx]\b/g, (m) => `${m.slice(0, 6)}********${m.slice(-4)}`)
    .replace(/\b1[3-9]\d{9}\b/g, (m) => `${m.slice(0, 3)}****${m.slice(-4)}`)
    .replace(/\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g, (m) => {
      const at = m.indexOf('@');
      return `${m.slice(0, 1)}***${m.slice(at)}`;
    })
    .replace(/\bsk-[A-Za-z0-9_-]{16,}\b/g, 'sk-***');
};

/**
 * 详情面板：补齐「报了提示注入却看不到输入和判断原因」。
 * event = 事件级对象（hit_content / reason / rule_name ...）；
 * record = 记录级对象（request_body_content / events ...）。
 */
export const renderEventDetail = (record: any, event?: any, zh = true): React.ReactNode => {
  const e = event || (Array.isArray(record?.events) ? record.events[0] : undefined) || {};
  const d = normalizeDisposition(record);
  const items: Array<[string, React.ReactNode]> = [
    ['命中内容（输入原文）', redactContent(e.hit_content || record?.request_body_content) || '-'],
    ['判断原因', e.reason || '-'],
    ['命中规则', e.rule_name || e.rule || e.rule_id || '-'],
    ['规则组', e.rule_group || '-'],
    ['命中方式', e.match_method || '-'],
    ['命中片段', e.matched_text || '-'],
    ['检测方向', fieldText('direction', e.direction, zh)],
    ['检测模式', fieldText('detectMode', e.detect_mode, zh)],
    ['严重度', e.severity
      ? <Tag color={fieldColor('severity', e.severity)}>{fieldText('severity', e.severity, zh)}</Tag>
      : '-'],
    ['置信度', e.score != null ? String(e.score) : '-'],
    ['处置结果', <Tag color={DISPOSITION_COLOR[d]}>{fieldText('action', d, zh)}</Tag>],
    ['事件描述', e.detail || '-'],
  ];

  // request-block 在 header 阶段短路，审计事件只有客观拦截事实：读不到命中词、判断原因、
  // 命中片段与检测模式（见插件 event.go collectRequestBlockEvent）。这 4 个字段对该来源
  // 恒定为空，静态隐藏，避免用 "-" 误导为"有值但未产出"。其他来源（提示注入/PII/脱敏等）
  // 这些字段有真实内容，保持完整展示；白名单内为空仍显示 "-"，不按值隐藏，以保留
  // "本该有值却没产出"的诊断信号。
  const HIDDEN_FOR_REQUEST_BLOCK = new Set([
    '命中内容（输入原文）', '判断原因', '命中片段', '检测模式',
  ]);
  const visibleItems = e.source === 'request-block'
    ? items.filter(([label]) => !HIDDEN_FOR_REQUEST_BLOCK.has(label))
    : items;

  return (
    <div>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720 }}>
        {visibleItems.map(([label, value]) => (
          <Descriptions.Item key={label} label={label}>
            {typeof value === 'string' && value.length > 40
              ? <span style={LONG_TEXT}>{value}</span>
              : <span>{value || '-'}</span>}
          </Descriptions.Item>
        ))}
      </Descriptions>
    </div>
  );
};

/* ===================== 系统操作审计（原「管理操作审计」）展示 ===================== */
/*
 * 安全收敛：详情只展示业务/执行信息，技术字段最小化。
 * 不展示 raw_json、query_string、error（异常类名）、session_id、record_types 等——
 * 它们对使用者无意义，却是主要泄露面（query 可能含 token/关键字，异常类名暴露技术栈）。
 * 完整记录仍在数据库供追责，需要时走后端。
 */

export interface AdminActionDesc {
  menu: string;
  page: string;
  verb: string;
  item: string;
  raw: string;
  matched: boolean;
}

type AdminActionRule = {
  re: RegExp;
  menu: string;
  page: string;
  verb: string;
  item: string;
};

// 越具体越靠前；带路径参数的用正则吞掉 {name}/{id}/{sessionId}/{no}
const ADMIN_ACTION_RULES: AdminActionRule[] = [
  // —— 影子AI管理 ——
  { re: /^PUT \/v1\/ai-shadow\/action\/batch$/, menu: '影子AI管理', page: '路由准入', verb: '批量更新', item: '已授权消费者名单' },
  { re: /^PUT \/v1\/ai-shadow\/action$/, menu: '影子AI管理', page: '路由准入', verb: '调整', item: '消费者授权 / 阻断' },
  { re: /^(PUT|POST|DELETE) \/v1\/ai-shadow\/consumers.*$/, menu: '影子AI管理', page: '路由准入', verb: '调整', item: '消费者名单' },
  { re: /^PUT \/v1\/ai-shadow\/authorized-domains$/, menu: '影子AI管理', page: '域名白名单', verb: '修改', item: '授权域名名单' },
  { re: /^PUT \/v1\/ai-shadow\/dns-policy$/, menu: '影子AI管理', page: '影子AI配置', verb: '修改', item: 'DNS 检测策略' },
  { re: /^PUT \/v1\/ai-shadow\/detect-mode$/, menu: '影子AI管理', page: '影子AI配置', verb: '修改', item: '检测模式' },
  { re: /^PUT \/v1\/ai-shadow\/mode$/, menu: '影子AI管理', page: '影子AI配置', verb: '修改', item: '路由运行模式（监控 / 管控）' },
  { re: /^PUT \/v1\/ai-shadow\/enabled$/, menu: '影子AI管理', page: '影子AI配置', verb: '切换', item: '影子AI 总开关' },
  { re: /^PUT \/v1\/ai-shadow\/capture\/config$/, menu: '影子AI管理', page: '旁路采集', verb: '修改', item: '采集 / 回注网口' },
  { re: /^POST \/v1\/ai-kb\/license\/import$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '导入', item: '授权文件' },
  { re: /^POST \/v1\/ai-kb\/online-update$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '在线更新', item: '分类知识库' },
  { re: /^POST \/v1\/ai-kb\/sync-gateway$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '同步到网关', item: '分类知识库' },
  { re: /^POST \/v1\/ai-kb\/import$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '导入', item: '分类知识库' },
  { re: /^POST \/v1\/ai-kb\/online-setting$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '修改', item: '在线更新设置' },
  { re: /^POST \/v1\/ai-kb\/rollback\/.+$/, menu: '影子AI管理', page: 'AI分类知识库', verb: '回滚', item: '分类知识库版本' },

  // —— AI安全 ——
  { re: /^POST \/v1\/compliance-kb\/import$/, menu: 'AI安全', page: '内容合规词库', verb: '离线导入', item: '合规词库' },
  { re: /^POST \/v1\/compliance-kb\/online-update$/, menu: 'AI安全', page: '内容合规词库', verb: '在线更新', item: '合规词库' },
  { re: /^POST \/v1\/compliance-kb\/rollback\/.+$/, menu: 'AI安全', page: '内容合规词库', verb: '回滚', item: '合规词库版本' },
  { re: /^POST \/v1\/compliance-kb\/sync-gateway$/, menu: 'AI安全', page: '内容合规词库', verb: '同步到网关', item: '合规词库' },
  // 插件实例 / 作用路由类动作不在此登记：菜单页随插件而变（基础安全下是 WAF、请求拦截），
  // 由下方 describePluginAction 按插件名落到具体页面。

  // —— AI智能体安全 / 行为分析 ——
  { re: /^POST \/v1\/ai-principals\/[^/]+\/actions$/, menu: 'AI智能体安全', page: '防护配置', verb: '处置', item: '智能体主体' },
  { re: /^PUT \/v1\/ai-principals\/[^/]+$/, menu: 'AI智能体安全', page: '防护配置', verb: '修改', item: '主体信息' },
  { re: /^POST \/v1\/ai-principals\/import$/, menu: '行为分析', page: '用户/智能体画像', verb: '导入', item: '主体清单' },
  { re: /^GET \/v1\/ai-principals\/export$/, menu: '行为分析', page: '用户/智能体画像', verb: '导出', item: '主体清单' },
  { re: /^POST \/v1\/ai-isolations$/, menu: 'AI智能体安全', page: '防护配置', verb: '新建', item: '隔离策略' },
  { re: /^DELETE \/v1\/ai-isolations\/.+$/, menu: 'AI智能体安全', page: '防护配置', verb: '解除', item: '隔离策略' },
  { re: /^DELETE \/v1\/agent-guard\/sessions\/[^/]+$/, menu: 'AI智能体安全', page: 'Session监控', verb: '清理', item: '会话记录' },
  { re: /^PUT \/v1\/behavior-analysis\/alerts\/[^/]+\/disposition$/, menu: '行为分析', page: '告警中心', verb: '处置', item: '告警' },
  { re: /^POST \/v1\/behavior-analysis\/baselines\/[^/]+\/[^/]+\/rebuild$/, menu: '行为分析', page: '用户/智能体画像', verb: '重建', item: '画像基线' },
  { re: /^PUT \/v1\/behavior-analysis\/config$/, menu: '行为分析', page: '行为分析配置', verb: '修改', item: '检测配置' },

  // —— AI网关管理 ——
  { re: /^DELETE \/v1\/ai\/routes\/.+$/, menu: 'AI网关管理', page: 'AI路由管理', verb: '删除', item: 'AI 路由' },
  { re: /^PUT \/v1\/ai\/routes(\/.+)?$/, menu: 'AI网关管理', page: 'AI路由管理', verb: '修改', item: 'AI 路由' },
  { re: /^POST \/v1\/ai\/routes$/, menu: 'AI网关管理', page: 'AI路由管理', verb: '新建', item: 'AI 路由' },
  { re: /^POST \/v1\/ai\/providers$/, menu: 'AI网关管理', page: 'AI服务提供者管理', verb: '新建', item: 'AI 服务提供者' },
  { re: /^PUT \/v1\/ai\/providers\/[^/]+$/, menu: 'AI网关管理', page: 'AI服务提供者管理', verb: '修改', item: 'AI 服务提供者' },
  { re: /^DELETE \/v1\/ai\/providers\/[^/]+$/, menu: 'AI网关管理', page: 'AI服务提供者管理', verb: '删除', item: 'AI 服务提供者' },
  { re: /^PUT \/v1\/mcpServer\/consumers$/, menu: 'AI网关管理', page: 'MCP管理', verb: '授权', item: 'MCP 消费者' },
  { re: /^DELETE \/v1\/mcpServer\/consumers$/, menu: 'AI网关管理', page: 'MCP管理', verb: '取消授权', item: 'MCP 消费者' },
  { re: /^(PUT|POST) \/v1\/mcpServer$/, menu: 'AI网关管理', page: 'MCP管理', verb: '保存', item: 'MCP 服务' },
  { re: /^POST \/v1\/mcpServer\/swaggerToMcpConfig$/, menu: 'AI网关管理', page: 'MCP管理', verb: '转换', item: 'Swagger 转 MCP 配置' },
  { re: /^DELETE \/v1\/mcpServer\/[^/]+$/, menu: 'AI网关管理', page: 'MCP管理', verb: '删除', item: 'MCP 服务' },

  // —— 消费者管理 ——
  { re: /^POST \/v1\/consumers$/, menu: '消费者管理', page: '消费者管理', verb: '新建', item: '消费者' },
  { re: /^PUT \/v1\/consumers\/[^/]+$/, menu: '消费者管理', page: '消费者管理', verb: '修改', item: '消费者' },
  { re: /^DELETE \/v1\/consumers\/[^/]+$/, menu: '消费者管理', page: '消费者管理', verb: '删除', item: '消费者' },

  // —— 日志与审计 ——
  { re: /^GET \/v1\/access-logs\/export$/, menu: '日志与审计', page: '会话日志', verb: '导出', item: '会话日志' },
  { re: /^GET \/v1\/audit-chain\/admin-operations\/export$/, menu: '日志与审计', page: '系统操作审计', verb: '导出', item: '系统操作审计记录' },
  { re: /^GET \/v1\/audit-chain\/export\/.+$/, menu: '日志与审计', page: '审计日志', verb: '导出', item: '会话审计日志' },
  { re: /^DELETE \/v1\/audit-chain\/logs\/session\/.+$/, menu: '日志与审计', page: '审计日志', verb: '清理', item: '会话审计日志' },
  { re: /^PUT \/v1\/audit-chain\/config$/, menu: '日志与审计', page: '审计日志', verb: '修改', item: '审计策略' },
  { re: /^POST \/v1\/audit-chain\/cleanup$/, menu: '日志与审计', page: '审计日志', verb: '清理', item: '过期审计记录' },

  // —— 系统设置（配置备份与恢复）——
  { re: /^(PUT|POST|DELETE) \/v1\/config-version\/.*$/, menu: '系统设置', page: '配置备份与恢复', verb: '执行', item: '配置备份 / 恢复' },

  { re: /^GET \/v1\/config-version\/backup\/export$/, menu: '系统设置', page: '配置备份与恢复', verb: '导出', item: '配置备份' },

  // —— 插件配置 ——
  { re: /^POST \/v1\/wasm-plugins$/, menu: '插件配置', page: '插件配置', verb: '新建', item: 'WASM 插件' },
  { re: /^PUT \/v1\/wasm-plugins\/[^/]+$/, menu: '插件配置', page: '插件配置', verb: '修改', item: 'WASM 插件' },
  { re: /^DELETE \/v1\/wasm-plugins\/[^/]+$/, menu: '插件配置', page: '插件配置', verb: '删除', item: 'WASM 插件' },

  // —— 上游网关资源（菜单在 ASG 已隐藏，仅直接调用 API 时留痕）——
  { re: /^POST \/v1\/routes$/, menu: '路由配置', page: '路由配置', verb: '新建', item: '路由' },
  { re: /^PUT \/v1\/routes\/[^/]+$/, menu: '路由配置', page: '路由配置', verb: '修改', item: '路由' },
  { re: /^DELETE \/v1\/routes\/[^/]+$/, menu: '路由配置', page: '路由配置', verb: '删除', item: '路由' },
  { re: /^POST \/v1\/domains$/, menu: '域名管理', page: '域名管理', verb: '新建', item: '域名' },
  { re: /^PUT \/v1\/domains\/[^/]+\/plugin-instances\/[^/]+$/, menu: '域名管理', page: '域名管理', verb: '保存', item: '域名防护配置' },
  { re: /^DELETE \/v1\/domains\/[^/]+\/plugin-instances\/[^/]+$/, menu: '域名管理', page: '域名管理', verb: '移除', item: '域名防护插件' },
  { re: /^PUT \/v1\/domains\/[^/]+$/, menu: '域名管理', page: '域名管理', verb: '修改', item: '域名' },
  { re: /^DELETE \/v1\/domains\/[^/]+$/, menu: '域名管理', page: '域名管理', verb: '删除', item: '域名' },
  { re: /^PUT \/v1\/services\/[^/]+\/plugin-instances\/[^/]+$/, menu: '服务列表', page: '服务列表', verb: '保存', item: '服务防护配置' },
  { re: /^DELETE \/v1\/services\/[^/]+\/plugin-instances\/[^/]+$/, menu: '服务列表', page: '服务列表', verb: '移除', item: '服务防护插件' },
  { re: /^POST \/v1\/service-sources$/, menu: '服务来源', page: '服务来源', verb: '新建', item: '服务来源' },
  { re: /^PUT \/v1\/service-sources\/[^/]+$/, menu: '服务来源', page: '服务来源', verb: '修改', item: '服务来源' },
  { re: /^DELETE \/v1\/service-sources\/[^/]+$/, menu: '服务来源', page: '服务来源', verb: '删除', item: '服务来源' },
  { re: /^POST \/v1\/proxy-servers$/, menu: '服务来源', page: '服务来源', verb: '新建', item: '代理服务器' },
  { re: /^PUT \/v1\/proxy-servers\/[^/]+$/, menu: '服务来源', page: '服务来源', verb: '修改', item: '代理服务器' },
  { re: /^DELETE \/v1\/proxy-servers\/[^/]+$/, menu: '服务来源', page: '服务来源', verb: '删除', item: '代理服务器' },
  { re: /^POST \/v1\/tls-certificates$/, menu: '证书管理', page: '证书管理', verb: '新建', item: 'TLS 证书' },
  { re: /^PUT \/v1\/tls-certificates\/[^/]+$/, menu: '证书管理', page: '证书管理', verb: '修改', item: 'TLS 证书' },
  { re: /^DELETE \/v1\/tls-certificates\/[^/]+$/, menu: '证书管理', page: '证书管理', verb: '删除', item: 'TLS 证书' },

  // —— 细粒度业务动作（业务自报，无 HTTP 方法）——
  { re: /^set_mode$/, menu: '影子AI管理', page: '影子AI配置', verb: '修改', item: '路由运行模式（监控 / 管控）' },
  { re: /^set_detect_mode$/, menu: '影子AI管理', page: '影子AI配置', verb: '修改', item: '检测模式' },
  { re: /^enable_shadow_ai$/, menu: '影子AI管理', page: '影子AI配置', verb: '开启', item: '影子AI 总开关' },
  { re: /^disable_shadow_ai$/, menu: '影子AI管理', page: '影子AI配置', verb: '关闭', item: '影子AI 总开关' },
  { re: /^authorize$/, menu: '影子AI管理', page: '路由准入', verb: '授权', item: '消费者' },
  { re: /^block$/, menu: '影子AI管理', page: '路由准入', verb: '阻断', item: '消费者' },
  { re: /^auto_manage$/, menu: '影子AI管理', page: '路由准入', verb: '自动调整', item: '消费者管控' },
  { re: /^replace_consumers$/, menu: '影子AI管理', page: '路由准入', verb: '批量更新', item: '已授权消费者名单' },
  { re: /^authorize_domain$/, menu: '影子AI管理', page: '域名白名单', verb: '授权', item: '域名' },
  { re: /^deauthorize_domain$/, menu: '影子AI管理', page: '域名白名单', verb: '取消授权', item: '域名' },
  { re: /^set_capture_config$/, menu: '影子AI管理', page: '旁路采集', verb: '修改', item: '采集 / 回注网口' },
];

/**
 * 插件实例名 → 该插件配置页在菜单里的位置（与 menu.config.ts 两级菜单一致）。
 * 插件页会变：基础安全下是 WAF / 请求拦截，AI 安全下按插件分页，AI 智能体安全只有一个防护配置页。
 * 改菜单或新增插件时同步这里，否则审计会显示已经不存在的菜单名。
 */
const PLUGIN_PAGE: Record<string, { menu: string; page: string }> = {
  waf: { menu: '基础安全', page: 'WAF' },
  'request-block': { menu: '基础安全', page: '请求拦截' },
  'ai-prompt-guard': { menu: 'AI安全', page: '提示注入防护' },
  'ai-pii-guard': { menu: 'AI安全', page: '个人信息保护' },
  'ai-security-guard': { menu: 'AI安全', page: '合规防护' },
  'asg-data-masking': { menu: 'AI安全', page: '数据脱敏防护' },
  'ai-agent-guard': { menu: 'AI智能体安全', page: '防护配置' },
};

const pluginTarget = (pluginName: string) => PLUGIN_PAGE[pluginName]
  || { menu: 'AI安全', page: pluginName };

/**
 * 插件配置类动作：作用域（global / 某条路由）× 方法（写 / 删）× 形态（实例配置 / 作用路由）。
 * 未登记的插件不丢事件，落到「AI安全 › 插件名」，等菜单补齐后再更新 PLUGIN_PAGE。
 */
const describePluginAction = (raw: string): AdminActionDesc | null => {
  const inst = /^(PUT|POST|DELETE) \/v1\/(global|routes\/[^/]+)\/plugin-instances\/([^/?]+)$/.exec(raw);
  if (inst) {
    const method = inst[1];
    const onRoute = inst[2] !== 'global';
    const target = pluginTarget(inst[3]);
    const deleting = method === 'DELETE';
    return {
      menu: target.menu,
      page: target.page,
      verb: deleting ? (onRoute ? '移除' : '删除') : '保存',
      item: deleting
        ? (onRoute ? '路由作用域防护插件' : '防护插件实例')
        : (onRoute ? '路由作用域防护配置' : '防护配置'),
      raw,
      matched: true,
    };
  }
  const scope = /^(PUT|DELETE) \/v1\/wasm-plugins\/([^/?]+)\/route-scopes$/.exec(raw);
  if (scope) {
    const target = pluginTarget(scope[2]);
    return {
      menu: target.menu,
      page: target.page,
      verb: scope[1] === 'DELETE' ? '移除' : '保存',
      item: '作用路由',
      raw,
      matched: true,
    };
  }
  return null;
};
/** 把 action（兜底的 "METHOD /path"，或业务自报的细粒度动作名）翻译成业务可读描述。未匹配不猜、不硬翻。 */
export const describeAdminAction = (action?: string): AdminActionDesc => {
  const raw = String(action || '').trim();
  const pluginDesc = describePluginAction(raw);
  if (pluginDesc) return pluginDesc;
  for (let i = 0; i < ADMIN_ACTION_RULES.length; i += 1) {
    const rule = ADMIN_ACTION_RULES[i];
    if (rule.re.test(raw)) {
      return { menu: rule.menu, page: rule.page, verb: rule.verb, item: rule.item, raw, matched: true };
    }
  }
  return { menu: '', page: '', verb: '', item: '', raw: raw || '-', matched: false };
};

export interface AdminResultDesc {
  ok: boolean;
  label: string;
  code: string;
  reason: string;
  noted: boolean;
}

/** 结果归一：成功 / 失败 + 结果码 + 原因，替代裸 200/403/500。 */
export const describeAdminResult = (httpStatus?: string | number): AdminResultDesc => {
  const raw = httpStatus === null || httpStatus === undefined ? '' : String(httpStatus).trim();
  if (!raw || raw === '-' || raw === '0') {
    // 业务自报记录没有 HTTP 结果码；业务代码在成功路径写审计，按「成功」显示并标注来源。
    return { ok: true, label: '成功', code: '—', reason: '业务上报，未记录结果码', noted: true };
  }
  const n = Number(raw);
  if (Number.isFinite(n)) {
    if (n >= 200 && n < 400) return { ok: true, label: '成功', code: raw, reason: '', noted: false };
    const reason = n === 401 ? '未认证'
      : n === 403 ? '无权限'
      : n === 404 ? '资源不存在'
      : n === 409 ? '资源冲突'
      : n === 429 ? '请求过于频繁'
      : n >= 500 ? '服务异常'
      : '请求失败';
    return { ok: false, label: '失败', code: raw, reason, noted: false };
  }
  return { ok: false, label: '失败', code: raw, reason: '状态未知', noted: false };
};

const MONO: React.CSSProperties = { fontFamily: 'monospace', wordBreak: 'break-all' };

/** 系统操作审计详情：对齐原型的「摘要条 + 操作信息 / 执行信息分组 + 折叠技术信息」。安全收敛：不外泄 raw_json / query / 异常类名 / session_id。 */
export const renderAdminOperationDetail = (r: any): React.ReactNode => {
  let raw: any = {};
  try {
    raw = r && r.rawJson ? JSON.parse(r.rawJson) : {};
  } catch (e) {
    raw = {};
  }
  const desc = describeAdminAction(r && r.action);
  const res = describeAdminResult(r && r.httpStatus);
  const actionStr = String((r && r.action) || '');
  const method = raw.http_method || (actionStr.indexOf(' ') > 0 ? actionStr.split(' ')[0] : '-');
  const path = raw.http_path || (actionStr.indexOf(' ') > 0 ? actionStr.slice(actionStr.indexOf(' ') + 1) : '-');
  const eventId = raw.event_id || '-';
  const operator = (r && r.userId) || '-';
  const clientIp = (r && r.clientIp) || '-';
  const sourceLabel = r && r.source === 'ai_shadow_console'
    ? '影子AI 配置（业务上报）'
    : (r && r.source === 'admin_http' ? '控制台请求' : ((r && r.source) || '-'));
  // 时间：与列表列同源（DTO 字段名是 timestampMs），按 Asia/Shanghai 展示，兼容历史字符串
  const ts = Number(r && r.timestampMs);
  const opTime = Number.isFinite(ts) && ts > 0
    ? moment(ts).format('YYYY-MM-DD HH:mm:ss')
    : (String((r && r.time) || '-').slice(0, 19) || '-');
  // 操作对象：业务自报目标优先；缺失时从路径（全局/路由作用域插件）或动作映射的配置项兜底。
  // 兜底在展示层做，历史记录（path/action 已入库）也能补上，不必回填数据库。
  const targetParts: string[] = [];
  if (raw.route_name) targetParts.push(`路由 ${raw.route_name}`);
  if (raw.consumer_name) targetParts.push(`消费者 ${raw.consumer_name}`);
  if (raw.mode) targetParts.push(`模式 ${raw.mode}`);
  const pluginLabels: Record<string, string> = {
    'ai-prompt-guard': '提示注入防护',
    'ai-pii-guard': '个人信息保护',
    'asg-data-masking': '数据脱敏防护',
    // waf 页面的 PLUGIN_NAME 是 waf（不是 ai-waf）；两个 key 都留，防历史/别名混用
    'waf': 'WAF',
    'ai-waf': 'WAF',
    'ai-security-guard': '合规防护',
    'request-block': '请求拦截',
    'ai-agent-guard': 'AI智能体安全',
  };
  const pathStr = String(path || '');
  const routePlugin = pathStr.match(/\/v1\/routes\/([^/]+)\/plugin-instances\/([^/?]+)/);
  const globalPlugin = !routePlugin && pathStr.match(/\/v1\/global\/plugin-instances\/([^/?]+)/);
  if (routePlugin) {
    if (!raw.route_name) targetParts.push(`路由 ${routePlugin[1]}`);
    const pname = routePlugin[2];
    targetParts.push(`插件 ${pluginLabels[pname] || pname}`);
  } else if (globalPlugin) {
    const pname = globalPlugin[1];
    targetParts.push(`插件 ${pluginLabels[pname] || pname}`);
  }
  // 路径解析不出时（词库/备份/导出/影子AI开关等），用动作映射的配置项兜底。
  if (targetParts.length === 0 && desc.matched && desc.item) {
    targetParts.push(desc.item);
  }
  const target = targetParts.join('；') || '-';
  const detailText = (raw.detail && typeof raw.detail === 'string' && raw.detail.length < 200)
    ? raw.detail : '-';
  // 历史记录的 detail 已按英文插件名入库（如「保存asg-data-masking防护配置」）；
  // 展示层按当前插件中文名归一，长键优先，避免 waf 命中 ai-waf。
  const change = detailText === '-' ? '-' : Object.keys(pluginLabels)
    .sort((a, b) => b.length - a.length)
    .reduce((acc, key) => acc.split(key).join(pluginLabels[key]), detailText);

  const sectionTitle: React.CSSProperties = {
    fontSize: 13, fontWeight: 600, margin: '0 0 8px',
    display: 'flex', alignItems: 'center', gap: 8,
  };
  const bar: React.CSSProperties = {
    width: 3, height: 13, background: '#1677ff', borderRadius: 2, display: 'inline-block',
  };

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 16, marginBottom: 16, padding: '10px 12px', background: '#fafafa', borderRadius: 4 }}>
        <div>
          <div style={{ fontWeight: 600, fontSize: 14 }}>
            {desc.matched
              ? `${desc.menu} › ${desc.page} · ${desc.verb}「${desc.item}」`
              : <span style={MONO}>{desc.raw}</span>}
          </div>
          <div style={{ color: '#86909c', fontSize: 12, marginTop: 4 }}>
            {opTime} · 操作者 {operator} · 来源 IP {clientIp}
          </div>
        </div>
        <Tag color={res.ok ? 'green' : 'red'} style={{ marginTop: 2 }}>
          {res.label}{!res.noted ? ` · ${res.code}` : ''}
        </Tag>
      </div>

      <h4 style={sectionTitle}><span style={bar} />操作信息</h4>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720, marginBottom: 16 }}>
        {desc.matched ? (
          <>
            <Descriptions.Item label="所属菜单">{desc.menu}</Descriptions.Item>
            <Descriptions.Item label="所在页面">{desc.page}</Descriptions.Item>
            <Descriptions.Item label="配置项"><b>{desc.item}</b></Descriptions.Item>
            <Descriptions.Item label="操作类型">{desc.verb}</Descriptions.Item>
          </>
        ) : (
          <Descriptions.Item label="原始操作"><span style={MONO}>{desc.raw}</span></Descriptions.Item>
        )}
        <Descriptions.Item label="操作对象"><span style={MONO}>{target}</span></Descriptions.Item>
        <Descriptions.Item label="变更内容"><span style={LONG_TEXT}>{change}</span></Descriptions.Item>
      </Descriptions>

      <h4 style={sectionTitle}><span style={bar} />执行信息</h4>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720 }}>
        <Descriptions.Item label="操作者">{operator}</Descriptions.Item>
        <Descriptions.Item label="客户端 IP"><span style={MONO}>{clientIp}</span></Descriptions.Item>
        <Descriptions.Item label="操作时间"><span style={MONO}>{opTime}</span></Descriptions.Item>
        <Descriptions.Item label="结果"><Tag color={res.ok ? 'green' : 'red'}>{res.label}</Tag></Descriptions.Item>
        <Descriptions.Item label="结果码">
          {res.noted
            ? <span>{res.code}（{res.reason}）</span>
            : <span style={MONO}>{res.code}{res.reason ? ` · ${res.reason}` : ''}</span>}
        </Descriptions.Item>
        <Descriptions.Item label="记录来源">{sourceLabel}</Descriptions.Item>
      </Descriptions>

      <details style={{ marginTop: 12 }}>
        <summary style={{ cursor: 'pointer', color: '#1677ff', fontSize: 12 }}>
          技术信息（排障用）
        </summary>
        <Descriptions bordered size="small" column={1} style={{ maxWidth: 720, marginTop: 8 }}>
          <Descriptions.Item label="请求方法"><span style={MONO}>{method}</span></Descriptions.Item>
          <Descriptions.Item label="请求路径"><span style={MONO}>{path}</span></Descriptions.Item>
          <Descriptions.Item label="事件 ID"><span style={MONO}>{eventId}</span></Descriptions.Item>
          <Descriptions.Item label="内部记录标识"><span style={MONO}>{(r && r.source) || '-'}</span></Descriptions.Item>
        </Descriptions>
      </details>
    </div>
  );
};
