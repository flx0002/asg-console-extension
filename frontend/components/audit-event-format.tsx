/**
 * 审计日志 / 安全事件展示层的唯一入口。
 *
 * 后端 AuditChainServiceImpl 已在输出层归一出 disposition / blocked / timestamp_ms /
 * display_time；这里只做展示与历史数据兜底，避免多页各自挑字符串导致语义再次分叉。
 */
import React from 'react';
import { Descriptions, Tag } from 'antd';
import moment from 'moment';
import i18n from '@/i18n';

export type Disposition = 'blocked' | 'alerted' | 'masked' | 'passed';

const LOCAL_TIME_RE = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/;

/** 未信任身份机器码的展示层翻译：兼容 4 号仓新机器码与历史中文原文。 */
export const formatUserName = (
  value?: string,
  t: (key: string, opts?: Record<string, any>) => string = i18n.t,
): string => {
  if (!value || value === '-') return '-';
  if (value === 'untrusted_anonymous' || value === '匿名用户') {
    return t('auditEvent.user.untrustedAnonymous');
  }
  return value;
};

/** 时间唯一入口：排序/筛选/activeToday 用数值 tsMs，展示用 time。 */
export const formatEventTime = (r: any, zh = true): { tsMs: number; time: string } => {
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
      ? new Date(tsMs).toLocaleString(zh ? 'zh-CN' : 'en-US', { hour12: !zh, timeZone: 'Asia/Shanghai' })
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

/** 产品内置默认拒绝规则名的展示翻译；用户自定义规则名原样返回。 */
export const formatRuleName = (
  value?: string,
  t: (key: string, opts?: Record<string, any>) => string = i18n.t,
): string => {
  if (!value) return '-';
  const key = `securityEvents.ruleName.${value}`;
  return i18n.exists(key) ? t(key) : value;
};

/**
 * 事件描述（detail）的多语言解析：优先结构化 detail_code；
 * 历史无 detail_code 的 request-block 拦截事件（keyword_block）按稳定结构字段兜底。
 * 返回空串表示当前语言无需覆盖，由调用方回退原文/已有摘要。
 */
const EVENT_DETAIL_CODE_KEYS: Record<string, string> = {
  'keyword_filter.custom_blocked': 'auditEvent.code.keywordFilterCustomBlocked',
  'request_block.content_blocked': 'auditEvent.code.requestBlockContentBlocked',
};

export const translateEventDetail = (
  event: any,
  zh: boolean,
  t: (key: string, opts?: Record<string, any>) => string = i18n.t,
): string => {
  const e = event || {};
  const code = e.detail_code || (e.type === 'keyword_block'
    && (e.source === 'request-block' || e.rule_group === 'request-block')
    ? 'request_block.content_blocked' : '');
  const key = code ? EVENT_DETAIL_CODE_KEYS[code] : '';
  return !zh && key ? t(key) : '';
};

/**
 * 详情面板：补齐「报了提示注入却看不到输入和判断原因」。
 * event = 事件级对象（hit_content / reason / rule_name ...）；
 * record = 记录级对象（request_body_content / events ...）。
 */
export const renderEventDetail = (
  record: any,
  event?: any,
  zh?: boolean,
  t: (key: string, opts?: Record<string, any>) => string = i18n.t,
): React.ReactNode => {
  const isZh = zh ?? (i18n.language || 'zh').startsWith('zh');
  const e = event || (Array.isArray(record?.events) ? record.events[0] : undefined) || {};
  const REASON_CODE_KEY: Record<string, string> = {
    'pii_guard.regex_hit': 'auditEvent.code.piiGuardRegexHit',
    'prompt_guard.blocked': 'auditEvent.code.promptGuardBlocked',
    'prompt_guard.low_confidence': 'auditEvent.code.promptGuardLowConfidence',
    'prompt_guard.alerted': 'auditEvent.code.promptGuardAlerted',
  };
  const reasonKey = e.reason_code ? REASON_CODE_KEY[e.reason_code] : '';
  const reasonText = !isZh && reasonKey
    ? t(reasonKey, {
        rule: e.rule_group, method: e.match_method, matched: e.matched_text,
        action: e.detect_mode, evidence: e.evidence,
      })
    : (e.reason || '-');
  const detailText = translateEventDetail(e, isZh, t) || e.detail || '-';
  const d = normalizeDisposition(record);
  const items: Array<[string, string, React.ReactNode]> = [
    ['auditEvent.detail.hitContent', t('auditEvent.detail.hitContent'), redactContent(e.hit_content || record?.request_body_content) || '-'],
    ['auditEvent.detail.reason', t('auditEvent.detail.reason'), reasonText],
    ['auditEvent.detail.rule', t('auditEvent.detail.rule'), formatRuleName(e.rule_name || e.rule || e.rule_id || '-', t)],
    ['auditEvent.detail.ruleGroup', t('auditEvent.detail.ruleGroup'), e.rule_group || '-'],
    ['auditEvent.detail.matchMethod', t('auditEvent.detail.matchMethod'), e.match_method || '-'],
    ['auditEvent.detail.matchedText', t('auditEvent.detail.matchedText'), e.matched_text || '-'],
    ['auditEvent.detail.direction', t('auditEvent.detail.direction'), fieldText('direction', e.direction, isZh)],
    ['auditEvent.detail.detectMode', t('auditEvent.detail.detectMode'), fieldText('detectMode', e.detect_mode, isZh)],
    ['auditEvent.detail.severity', t('auditEvent.detail.severity'), e.severity
      ? <Tag color={fieldColor('severity', e.severity)}>{fieldText('severity', e.severity, isZh)}</Tag>
      : '-'],
    ['auditEvent.detail.score', t('auditEvent.detail.score'), e.score != null ? String(e.score) : '-'],
    ['auditEvent.detail.action', t('auditEvent.detail.action'), <Tag color={DISPOSITION_COLOR[d]}>{fieldText('action', d, isZh)}</Tag>],
    ['auditEvent.detail.description', t('auditEvent.detail.description'), detailText],
  ];

  // request-block 在 header 阶段短路，审计事件只有客观拦截事实：读不到命中词、判断原因、
  // 命中片段与检测模式（见插件 event.go collectRequestBlockEvent）。这 4 个字段对该来源
  // 恒定为空，静态隐藏，避免用 "-" 误导为"有值但未产出"。其他来源（提示注入/PII/脱敏等）
  // 这些字段有真实内容，保持完整展示；白名单内为空仍显示 "-"，不按值隐藏，以保留
  // "本该有值却没产出"的诊断信号。
  const HIDDEN_FOR_REQUEST_BLOCK = new Set([
    'auditEvent.detail.hitContent', 'auditEvent.detail.reason',
    'auditEvent.detail.matchedText', 'auditEvent.detail.detectMode',
  ]);
  const visibleItems = e.source === 'request-block'
    ? items.filter(([key]) => !HIDDEN_FOR_REQUEST_BLOCK.has(key))
    : items;

  return (
    <div>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720 }}>
        {visibleItems.map(([key, label, value]) => (
          <Descriptions.Item key={key} label={label}>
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
  { re: /^PUT \/v1\/ai-shadow\/action\/batch$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.batchUpdate', item: 'adminAction.item.authorizedConsumers' },
  { re: /^PUT \/v1\/ai-shadow\/action$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.adjust', item: 'adminAction.item.consumerAuthz' },
  { re: /^(PUT|POST|DELETE) \/v1\/ai-shadow\/consumers.*$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.adjust', item: 'adminAction.item.consumerList' },
  { re: /^PUT \/v1\/ai-shadow\/authorized-domains$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.domainWhitelist', verb: 'adminAction.verb.modify', item: 'adminAction.item.authorizedDomains' },
  { re: /^PUT \/v1\/ai-shadow\/dns-policy$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.dnsPolicy' },
  { re: /^PUT \/v1\/ai-shadow\/detect-mode$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.detectMode' },
  { re: /^PUT \/v1\/ai-shadow\/mode$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.routeRunMode' },
  { re: /^PUT \/v1\/ai-shadow\/enabled$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.toggle', item: 'adminAction.item.shadowAiMasterSwitch' },
  { re: /^PUT \/v1\/ai-shadow\/capture\/config$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.bypassCapture', verb: 'adminAction.verb.modify', item: 'adminAction.item.captureInterface' },
  { re: /^POST \/v1\/ai-kb\/license\/import$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.import', item: 'adminAction.item.licenseFile' },
  { re: /^POST \/v1\/ai-kb\/online-update$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.onlineUpdate', item: 'adminAction.item.aiKb' },
  { re: /^POST \/v1\/ai-kb\/sync-gateway$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.syncToGateway', item: 'adminAction.item.aiKb' },
  { re: /^POST \/v1\/ai-kb\/import$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.import', item: 'adminAction.item.aiKb' },
  { re: /^POST \/v1\/ai-kb\/online-setting$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.modify', item: 'adminAction.item.onlineSetting' },
  { re: /^POST \/v1\/ai-kb\/rollback\/.+$/, menu: 'menu.aiShadowManagement', page: 'menu.aiKb', verb: 'adminAction.verb.rollback', item: 'adminAction.item.aiKbVersion' },

  // —— AI安全 ——
  { re: /^POST \/v1\/compliance-kb\/import$/, menu: 'menu.aiContentSecurity', page: 'menu.complianceLexicon', verb: 'adminAction.verb.offlineImport', item: 'adminAction.item.complianceLexicon' },
  { re: /^POST \/v1\/compliance-kb\/online-update$/, menu: 'menu.aiContentSecurity', page: 'menu.complianceLexicon', verb: 'adminAction.verb.onlineUpdate', item: 'adminAction.item.complianceLexicon' },
  { re: /^POST \/v1\/compliance-kb\/rollback\/.+$/, menu: 'menu.aiContentSecurity', page: 'menu.complianceLexicon', verb: 'adminAction.verb.rollback', item: 'adminAction.item.complianceLexiconVersion' },
  { re: /^POST \/v1\/compliance-kb\/sync-gateway$/, menu: 'menu.aiContentSecurity', page: 'menu.complianceLexicon', verb: 'adminAction.verb.syncToGateway', item: 'adminAction.item.complianceLexicon' },
  // 插件实例 / 作用路由类动作不在此登记：菜单页随插件而变（基础安全下是 WAF、请求拦截），
  // 由下方 describePluginAction 按插件名落到具体页面。

  // —— AI智能体安全 / 行为分析 ——
  { re: /^POST \/v1\/ai-principals\/[^/]+\/actions$/, menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardConfig', verb: 'adminAction.verb.handle', item: 'adminAction.item.agentPrincipal' },
  { re: /^PUT \/v1\/ai-principals\/[^/]+$/, menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.principalInfo' },
  { re: /^POST \/v1\/ai-principals\/import$/, menu: 'menu.behaviorAnalysis', page: 'menu.behaviorProfiles', verb: 'adminAction.verb.import', item: 'adminAction.item.principalList' },
  { re: /^GET \/v1\/ai-principals\/export$/, menu: 'menu.behaviorAnalysis', page: 'menu.behaviorProfiles', verb: 'adminAction.verb.export', item: 'adminAction.item.principalList' },
  { re: /^POST \/v1\/ai-isolations$/, menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardConfig', verb: 'adminAction.verb.create', item: 'adminAction.item.isolationPolicy' },
  { re: /^DELETE \/v1\/ai-isolations\/.+$/, menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardConfig', verb: 'adminAction.verb.unbind', item: 'adminAction.item.isolationPolicy' },
  { re: /^DELETE \/v1\/agent-guard\/sessions\/[^/]+$/, menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardSessions', verb: 'adminAction.verb.cleanup', item: 'adminAction.item.sessionRecord' },
  { re: /^PUT \/v1\/behavior-analysis\/alerts\/[^/]+\/disposition$/, menu: 'menu.behaviorAnalysis', page: 'menu.behaviorAlerts', verb: 'adminAction.verb.handle', item: 'adminAction.item.alert' },
  { re: /^POST \/v1\/behavior-analysis\/baselines\/[^/]+\/[^/]+\/rebuild$/, menu: 'menu.behaviorAnalysis', page: 'menu.behaviorProfiles', verb: 'adminAction.verb.rebuild', item: 'adminAction.item.profileBaseline' },
  { re: /^PUT \/v1\/behavior-analysis\/config$/, menu: 'menu.behaviorAnalysis', page: 'adminAction.page.behaviorConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.detectionConfig' },

  // —— AI网关管理 ——
  { re: /^DELETE \/v1\/ai\/routes\/.+$/, menu: 'menu.aiServiceManagement', page: 'menu.aiRouteManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.aiRoute' },
  { re: /^PUT \/v1\/ai\/routes(\/.+)?$/, menu: 'menu.aiServiceManagement', page: 'menu.aiRouteManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.aiRoute' },
  { re: /^POST \/v1\/ai\/routes$/, menu: 'menu.aiServiceManagement', page: 'menu.aiRouteManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.aiRoute' },
  { re: /^POST \/v1\/ai\/providers$/, menu: 'menu.aiServiceManagement', page: 'menu.llmProviderManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.aiProvider' },
  { re: /^PUT \/v1\/ai\/providers\/[^/]+$/, menu: 'menu.aiServiceManagement', page: 'menu.llmProviderManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.aiProvider' },
  { re: /^DELETE \/v1\/ai\/providers\/[^/]+$/, menu: 'menu.aiServiceManagement', page: 'menu.llmProviderManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.aiProvider' },
  { re: /^PUT \/v1\/mcpServer\/consumers$/, menu: 'menu.aiServiceManagement', page: 'menu.mcpManagement', verb: 'adminAction.verb.authorize', item: 'adminAction.item.mcpConsumer' },
  { re: /^DELETE \/v1\/mcpServer\/consumers$/, menu: 'menu.aiServiceManagement', page: 'menu.mcpManagement', verb: 'adminAction.verb.revoke', item: 'adminAction.item.mcpConsumer' },
  { re: /^(PUT|POST) \/v1\/mcpServer$/, menu: 'menu.aiServiceManagement', page: 'menu.mcpManagement', verb: 'adminAction.verb.save', item: 'adminAction.item.mcpServer' },
  { re: /^POST \/v1\/mcpServer\/swaggerToMcpConfig$/, menu: 'menu.aiServiceManagement', page: 'menu.mcpManagement', verb: 'adminAction.verb.convert', item: 'adminAction.item.swaggerToMcp' },
  { re: /^DELETE \/v1\/mcpServer\/[^/]+$/, menu: 'menu.aiServiceManagement', page: 'menu.mcpManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.mcpServer' },

  // —— 消费者管理 ——
  { re: /^POST \/v1\/consumers$/, menu: 'menu.consumerManagement', page: 'menu.consumerManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.consumer' },
  { re: /^PUT \/v1\/consumers\/[^/]+$/, menu: 'menu.consumerManagement', page: 'menu.consumerManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.consumer' },
  { re: /^DELETE \/v1\/consumers\/[^/]+$/, menu: 'menu.consumerManagement', page: 'menu.consumerManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.consumer' },

  // —— 日志与审计 ——
  { re: /^GET \/v1\/access-logs\/export$/, menu: 'menu.logsAudit', page: 'menu.accessLogs', verb: 'adminAction.verb.export', item: 'menu.accessLogs' },
  { re: /^GET \/v1\/audit-chain\/admin-operations\/export$/, menu: 'menu.logsAudit', page: 'menu.adminOperationAudit', verb: 'adminAction.verb.export', item: 'adminAction.item.adminAuditRecord' },
  { re: /^GET \/v1\/audit-chain\/export\/.+$/, menu: 'menu.logsAudit', page: 'menu.auditLogs', verb: 'adminAction.verb.export', item: 'adminAction.item.sessionAuditLog' },
  { re: /^DELETE \/v1\/audit-chain\/logs\/session\/.+$/, menu: 'menu.logsAudit', page: 'menu.auditLogs', verb: 'adminAction.verb.cleanup', item: 'adminAction.item.sessionAuditLog' },
  { re: /^PUT \/v1\/audit-chain\/config$/, menu: 'menu.logsAudit', page: 'menu.auditLogs', verb: 'adminAction.verb.modify', item: 'adminAction.item.auditPolicy' },
  { re: /^POST \/v1\/audit-chain\/cleanup$/, menu: 'menu.logsAudit', page: 'menu.auditLogs', verb: 'adminAction.verb.cleanup', item: 'adminAction.item.expiredAuditRecords' },

  // —— 系统设置（配置备份与恢复）——
  { re: /^(PUT|POST|DELETE) \/v1\/config-version\/.*$/, menu: 'menu.systemSettings', page: 'adminAction.page.configBackup', verb: 'adminAction.verb.execute', item: 'adminAction.item.configBackupRestore' },

  { re: /^GET \/v1\/config-version\/backup\/export$/, menu: 'menu.systemSettings', page: 'adminAction.page.configBackup', verb: 'adminAction.verb.export', item: 'adminAction.item.configBackup' },

  // —— 插件配置 ——
  { re: /^POST \/v1\/wasm-plugins$/, menu: 'menu.pluginManagement', page: 'menu.pluginManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.wasmPlugin' },
  { re: /^PUT \/v1\/wasm-plugins\/[^/]+$/, menu: 'menu.pluginManagement', page: 'menu.pluginManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.wasmPlugin' },
  { re: /^DELETE \/v1\/wasm-plugins\/[^/]+$/, menu: 'menu.pluginManagement', page: 'menu.pluginManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.wasmPlugin' },

  // —— 上游网关资源（菜单在 ASG 已隐藏，仅直接调用 API 时留痕）——
  { re: /^POST \/v1\/routes$/, menu: 'menu.routeConfig', page: 'menu.routeConfig', verb: 'adminAction.verb.create', item: 'adminAction.item.route' },
  { re: /^PUT \/v1\/routes\/[^/]+$/, menu: 'menu.routeConfig', page: 'menu.routeConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.route' },
  { re: /^DELETE \/v1\/routes\/[^/]+$/, menu: 'menu.routeConfig', page: 'menu.routeConfig', verb: 'adminAction.verb.delete', item: 'adminAction.item.route' },
  { re: /^POST \/v1\/domains$/, menu: 'menu.domainManagement', page: 'menu.domainManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.domain' },
  { re: /^PUT \/v1\/domains\/[^/]+\/plugin-instances\/[^/]+$/, menu: 'menu.domainManagement', page: 'menu.domainManagement', verb: 'adminAction.verb.save', item: 'adminAction.item.domainProtectionConfig' },
  { re: /^DELETE \/v1\/domains\/[^/]+\/plugin-instances\/[^/]+$/, menu: 'menu.domainManagement', page: 'menu.domainManagement', verb: 'adminAction.verb.remove', item: 'adminAction.item.domainProtectionPlugin' },
  { re: /^PUT \/v1\/domains\/[^/]+$/, menu: 'menu.domainManagement', page: 'menu.domainManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.domain' },
  { re: /^DELETE \/v1\/domains\/[^/]+$/, menu: 'menu.domainManagement', page: 'menu.domainManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.domain' },
  { re: /^PUT \/v1\/services\/[^/]+\/plugin-instances\/[^/]+$/, menu: 'menu.serviceList', page: 'menu.serviceList', verb: 'adminAction.verb.save', item: 'adminAction.item.serviceProtectionConfig' },
  { re: /^DELETE \/v1\/services\/[^/]+\/plugin-instances\/[^/]+$/, menu: 'menu.serviceList', page: 'menu.serviceList', verb: 'adminAction.verb.remove', item: 'adminAction.item.serviceProtectionPlugin' },
  { re: /^POST \/v1\/service-sources$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.create', item: 'menu.serviceSources' },
  { re: /^PUT \/v1\/service-sources\/[^/]+$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.modify', item: 'menu.serviceSources' },
  { re: /^DELETE \/v1\/service-sources\/[^/]+$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.delete', item: 'menu.serviceSources' },
  { re: /^POST \/v1\/proxy-servers$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.create', item: 'adminAction.item.proxyServer' },
  { re: /^PUT \/v1\/proxy-servers\/[^/]+$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.modify', item: 'adminAction.item.proxyServer' },
  { re: /^DELETE \/v1\/proxy-servers\/[^/]+$/, menu: 'menu.serviceSources', page: 'menu.serviceSources', verb: 'adminAction.verb.delete', item: 'adminAction.item.proxyServer' },
  { re: /^POST \/v1\/tls-certificates$/, menu: 'menu.certManagement', page: 'menu.certManagement', verb: 'adminAction.verb.create', item: 'adminAction.item.tlsCertificate' },
  { re: /^PUT \/v1\/tls-certificates\/[^/]+$/, menu: 'menu.certManagement', page: 'menu.certManagement', verb: 'adminAction.verb.modify', item: 'adminAction.item.tlsCertificate' },
  { re: /^DELETE \/v1\/tls-certificates\/[^/]+$/, menu: 'menu.certManagement', page: 'menu.certManagement', verb: 'adminAction.verb.delete', item: 'adminAction.item.tlsCertificate' },

  // —— 细粒度业务动作（业务自报，无 HTTP 方法）——
  { re: /^set_mode$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.routeRunMode' },
  { re: /^set_detect_mode$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'adminAction.verb.modify', item: 'adminAction.item.detectMode' },
  { re: /^enable_shadow_ai$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'auditAction.on', item: 'adminAction.item.shadowAiMasterSwitch' },
  { re: /^disable_shadow_ai$/, menu: 'menu.aiShadowManagement', page: 'menu.aiShadowConfig', verb: 'auditAction.off', item: 'adminAction.item.shadowAiMasterSwitch' },
  { re: /^authorize$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.authorize', item: 'adminAction.item.consumer' },
  { re: /^block$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.block', item: 'adminAction.item.consumer' },
  { re: /^auto_manage$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.autoAdjust', item: 'adminAction.item.consumerControl' },
  { re: /^replace_consumers$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.routeAdmission', verb: 'adminAction.verb.batchUpdate', item: 'adminAction.item.authorizedConsumers' },
  { re: /^authorize_domain$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.domainWhitelist', verb: 'adminAction.verb.authorize', item: 'adminAction.item.domain' },
  { re: /^deauthorize_domain$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.domainWhitelist', verb: 'adminAction.verb.revoke', item: 'adminAction.item.domain' },
  { re: /^set_capture_config$/, menu: 'menu.aiShadowManagement', page: 'adminAction.page.bypassCapture', verb: 'adminAction.verb.modify', item: 'adminAction.item.captureInterface' },
];

/**
 * 插件实例名 → 该插件配置页在菜单里的位置（与 menu.config.ts 两级菜单一致）。
 * 插件页会变：基础安全下是 WAF / 请求拦截，AI 安全下按插件分页，AI 智能体安全只有一个防护配置页。
 * 改菜单或新增插件时同步这里，否则审计会显示已经不存在的菜单名。
 */
const PLUGIN_PAGE: Record<string, { menu: string; page: string }> = {
  waf: { menu: 'menu.basicSecurity', page: 'menu.aiWafProtection' },
  'request-block': { menu: 'menu.basicSecurity', page: 'menu.aiKeywordFilter' },
  'ai-prompt-guard': { menu: 'menu.aiContentSecurity', page: 'menu.aiPromptGuard' },
  'ai-pii-guard': { menu: 'menu.aiContentSecurity', page: 'menu.aiPiiGuard' },
  'ai-security-guard': { menu: 'menu.aiContentSecurity', page: 'menu.aiSecurityGuard' },
  'asg-data-masking': { menu: 'menu.aiContentSecurity', page: 'menu.aiDataMasking' },
  'ai-agent-guard': { menu: 'menu.aiAgentGuard', page: 'menu.aiAgentGuardConfig' },
};

const pluginTarget = (pluginName: string) => PLUGIN_PAGE[pluginName]
  || { menu: 'menu.aiContentSecurity', page: pluginName };

/**
 * 插件配置类动作：作用域（global / 某条路由）× 方法（写 / 删）× 形态（实例配置 / 作用路由）。
 * 未登记的插件不丢事件，落到「AI安全 › 插件名」，等菜单补齐后再更新 PLUGIN_PAGE。
 */
const describePluginAction = (raw: string, t: (key: string) => string): AdminActionDesc | null => {
  const inst = /^(PUT|POST|DELETE) \/v1\/(global|routes\/[^/]+)\/plugin-instances\/([^/?]+)$/.exec(raw);
  if (inst) {
    const method = inst[1];
    const onRoute = inst[2] !== 'global';
    const target = pluginTarget(inst[3]);
    const deleting = method === 'DELETE';
    return {
      menu: target.menu,
      page: target.page,
      verb: t(deleting ? (onRoute ? 'adminAction.verb.remove' : 'adminAction.verb.delete') : 'adminAction.verb.save'),
      item: t(deleting
        ? (onRoute ? 'adminAction.item.routeScopePlugin' : 'adminAction.item.pluginInstance')
        : (onRoute ? 'adminAction.item.routeScopeConfig' : 'menu.aiAgentGuardConfig')),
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
      verb: t(scope[1] === 'DELETE' ? 'adminAction.verb.remove' : 'adminAction.verb.save'),
      item: t('adminAction.item.scopeRoutes'),
      raw,
      matched: true,
    };
  }
  return null;
};
/** 把 action（兜底的 "METHOD /path"，或业务自报的细粒度动作名）翻译成业务可读描述。未匹配不猜、不硬翻。 */
export const describeAdminAction = (action?: string, t: (key: string) => string = i18n.t): AdminActionDesc => {
  const raw = String(action || '').trim();
  const pluginDesc = describePluginAction(raw, t);
  if (pluginDesc) return pluginDesc;
  for (let i = 0; i < ADMIN_ACTION_RULES.length; i += 1) {
    const rule = ADMIN_ACTION_RULES[i];
    if (rule.re.test(raw)) {
      return {
        menu: t(rule.menu), page: t(rule.page), verb: t(rule.verb), item: t(rule.item),
        raw, matched: true,
      };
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
export const describeAdminResult = (
  httpStatus?: string | number,
  t: (key: string) => string = i18n.t,
): AdminResultDesc => {
  const raw = httpStatus === null || httpStatus === undefined ? '' : String(httpStatus).trim();
  if (!raw || raw === '-' || raw === '0') {
    // 业务自报记录没有 HTTP 结果码；业务代码在成功路径写审计，按「成功」显示并标注来源。
    return { ok: true, label: t('auditEvent.status.success'), code: '—', reason: t('auditEvent.status.businessReported'), noted: true };
  }
  const n = Number(raw);
  if (Number.isFinite(n)) {
    if (n >= 200 && n < 400) return { ok: true, label: t('auditEvent.status.success'), code: raw, reason: '', noted: false };
    const reason = n === 401 ? t('auditEvent.reason.unauthenticated')
      : n === 403 ? t('auditEvent.reason.forbidden')
      : n === 404 ? t('auditEvent.reason.notFound')
      : n === 409 ? t('auditEvent.reason.conflict')
      : n === 429 ? t('auditEvent.reason.tooManyRequests')
      : n >= 500 ? t('auditEvent.reason.serverError')
      : t('auditEvent.reason.requestFailed');
    return { ok: false, label: t('auditEvent.status.failed'), code: raw, reason, noted: false };
  }
  return { ok: false, label: t('auditEvent.status.failed'), code: raw, reason: t('auditEvent.status.unknown'), noted: false };
};

const MONO: React.CSSProperties = { fontFamily: 'monospace', wordBreak: 'break-all' };

/** 系统操作审计详情：对齐原型的「摘要条 + 操作信息 / 执行信息分组 + 折叠技术信息」。安全收敛：不外泄 raw_json / query / 异常类名 / session_id。 */
export const renderAdminOperationDetail = (
  r: any,
  t: (key: string, opts?: Record<string, any>) => string = i18n.t,
  zh = true,
): React.ReactNode => {
  let raw: any = {};
  try {
    raw = r && r.rawJson ? JSON.parse(r.rawJson) : {};
  } catch (e) {
    raw = {};
  }
  const desc = describeAdminAction(r && r.action, t);
  const res = describeAdminResult(r && r.httpStatus, t);
  const actionStr = String((r && r.action) || '');
  const method = raw.http_method || (actionStr.indexOf(' ') > 0 ? actionStr.split(' ')[0] : '-');
  const path = raw.http_path || (actionStr.indexOf(' ') > 0 ? actionStr.slice(actionStr.indexOf(' ') + 1) : '-');
  const eventId = raw.event_id || '-';
  const operator = formatUserName((r && r.userId) || '-', t);
  const clientIp = (r && r.clientIp) || '-';
  const sourceLabel = r && r.source === 'ai_shadow_console'
    ? t('auditEvent.admin.sourceShadowAi')
    : (r && r.source === 'admin_http' ? t('auditEvent.admin.sourceConsole') : ((r && r.source) || '-'));
  // 时间：与列表列同源（DTO 字段名是 timestampMs），按 Asia/Shanghai 展示，兼容历史字符串
  const ts = Number(r && r.timestampMs);
  const opTime = Number.isFinite(ts) && ts > 0
    ? moment(ts).format('YYYY-MM-DD HH:mm:ss')
    : (String((r && r.time) || '-').slice(0, 19) || '-');
  // 操作对象：业务自报目标优先；缺失时从路径（全局/路由作用域插件）或动作映射的配置项兜底。
  // 兜底在展示层做，历史记录（path/action 已入库）也能补上，不必回填数据库。
  const targetParts: string[] = [];
  if (raw.route_name) targetParts.push(`${t('adminAction.item.route')} ${raw.route_name}`);
  if (raw.consumer_name) targetParts.push(`${t('adminAction.item.consumer')} ${raw.consumer_name}`);
  if (raw.mode) targetParts.push(`${t('adminAction.item.mode')} ${raw.mode}`);
  const pluginLabels: Record<string, string> = {
    'ai-prompt-guard': t('menu.aiPromptGuard'),
    'ai-pii-guard': t('menu.aiPiiGuard'),
    'asg-data-masking': t('menu.aiDataMasking'),
    // waf 页面的 PLUGIN_NAME 是 waf（不是 ai-waf）；两个 key 都留，防历史/别名混用
    'waf': 'WAF',
    'ai-waf': 'WAF',
    'ai-security-guard': t('menu.aiSecurityGuard'),
    'request-block': t('menu.aiKeywordFilter'),
    'ai-agent-guard': t('menu.aiAgentGuard'),
  };
  const pathStr = String(path || '');
  const routePlugin = pathStr.match(/\/v1\/routes\/([^/]+)\/plugin-instances\/([^/?]+)/);
  const globalPlugin = !routePlugin && pathStr.match(/\/v1\/global\/plugin-instances\/([^/?]+)/);
  if (routePlugin) {
    if (!raw.route_name) targetParts.push(`${t('adminAction.item.route')} ${routePlugin[1]}`);
    const pname = routePlugin[2];
    targetParts.push(`${t('adminAction.item.plugin')} ${pluginLabels[pname] || pname}`);
  } else if (globalPlugin) {
    const pname = globalPlugin[1];
    targetParts.push(`${t('adminAction.item.plugin')} ${pluginLabels[pname] || pname}`);
  }
  // 路径解析不出时（词库/备份/导出/影子AI开关等），用动作映射的配置项兜底。
  if (targetParts.length === 0 && desc.matched && desc.item) {
    targetParts.push(desc.item);
  }
  const target = targetParts.join('；') || '-';
  const detailText = (raw.detail && typeof raw.detail === 'string' && raw.detail.length < 200)
    ? raw.detail : '-';
  // 历史记录的 detail 已按英文插件名入库；展示层按当前语言插件名归一，长键优先，避免 waf 命中 ai-waf。
  const change = detailText === '-' || zh ? detailText : Object.keys(pluginLabels)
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
            {opTime} · {t('auditEvent.admin.operator')} {operator} · {t('auditEvent.admin.sourceIp')} {clientIp}
          </div>
        </div>
        <Tag color={res.ok ? 'green' : 'red'} style={{ marginTop: 2 }}>
          {res.label}{!res.noted ? ` · ${res.code}` : ''}
        </Tag>
      </div>

      <h4 style={sectionTitle}><span style={bar} />{t('auditEvent.admin.sectionOperation')}</h4>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720, marginBottom: 16 }}>
        {desc.matched ? (
          <>
            <Descriptions.Item label={t('auditEvent.admin.menu')}>{desc.menu}</Descriptions.Item>
            <Descriptions.Item label={t('auditEvent.admin.page')}>{desc.page}</Descriptions.Item>
            <Descriptions.Item label={t('auditEvent.admin.item')}><b>{desc.item}</b></Descriptions.Item>
            <Descriptions.Item label={t('auditEvent.admin.verb')}>{desc.verb}</Descriptions.Item>
          </>
        ) : (
          <Descriptions.Item label={t('auditEvent.admin.raw')}><span style={MONO}>{desc.raw}</span></Descriptions.Item>
        )}
        <Descriptions.Item label={t('auditEvent.admin.target')}><span style={MONO}>{target}</span></Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.change')}><span style={LONG_TEXT}>{change}</span></Descriptions.Item>
      </Descriptions>

      <h4 style={sectionTitle}><span style={bar} />{t('auditEvent.admin.sectionExecution')}</h4>
      <Descriptions bordered size="small" column={1} style={{ maxWidth: 720 }}>
        <Descriptions.Item label={t('auditEvent.admin.operator')}>{operator}</Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.clientIp')}><span style={MONO}>{clientIp}</span></Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.opTime')}><span style={MONO}>{opTime}</span></Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.result')}><Tag color={res.ok ? 'green' : 'red'}>{res.label}</Tag></Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.resultCode')}>
          {res.noted
            ? <span>{res.code}（{res.reason}）</span>
            : <span style={MONO}>{res.code}{res.reason ? ` · ${res.reason}` : ''}</span>}
        </Descriptions.Item>
        <Descriptions.Item label={t('auditEvent.admin.source')}>{sourceLabel}</Descriptions.Item>
      </Descriptions>

      <details style={{ marginTop: 12 }}>
        <summary style={{ cursor: 'pointer', color: '#1677ff', fontSize: 12 }}>
          {t('auditEvent.admin.technicalInfo')}
        </summary>
        <Descriptions bordered size="small" column={1} style={{ maxWidth: 720, marginTop: 8 }}>
          <Descriptions.Item label={t('auditEvent.admin.method')}><span style={MONO}>{method}</span></Descriptions.Item>
          <Descriptions.Item label={t('auditEvent.admin.path')}><span style={MONO}>{path}</span></Descriptions.Item>
          <Descriptions.Item label={t('auditEvent.admin.eventId')}><span style={MONO}>{eventId}</span></Descriptions.Item>
          <Descriptions.Item label={t('auditEvent.admin.internalId')}><span style={MONO}>{(r && r.source) || '-'}</span></Descriptions.Item>
        </Descriptions>
      </details>
    </div>
  );
};
