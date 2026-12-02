/* eslint-disable max-len, no-nested-ternary */
import React, { useState, useEffect } from 'react';
import { Card, Switch, Radio, Tag, Button, Input, message, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { useRequest } from 'ahooks';
import { getGlobalPluginInstance, updateRoutePluginInstance } from '@/services';
import request from '@/services/request';
import { GlobalSwitchHint, RouteScopeCard, useRouteScope } from '../_route-scope';
// 审计事件入口已统一到「AI 内容安全 → 内容安全事件」（三权分立），本页不再内嵌日志表
import yaml from 'js-yaml';

// 上游 Higress 内置 waf 插件（Coraza + OWASP CRS）真实配置契约：
//   useCRS: bool          —— 是否启用 OWASP 核心规则集
//   secRules: string[]    —— ModSecurity 指令数组（SecRule...），其余键插件一律忽略
// 因此本页只向网关下发 { useCRS, secRules }，自定义规则编译进 secRules。
// ASG 原四组预置规则集（9101xx/9202xx/9303xx/9404xx）已下线：LLM 场景规则迁至提示注入防护，
// 通用 Web 攻击由 CRS 承接；仅保留旧 ID 前缀用于清理存量 CR 中与 CRS 冲突的规则。
const PLUGIN_NAME = 'waf';

// The fallback auditor never reads the request body; it only copies this
// user-readable summary. encodeURIComponent keeps the header ASCII-safe.
const auditPut = (params: any, summary: string) => request.put(
  `/v1/global/plugin-instances/${PLUGIN_NAME}`,
  params,
  { headers: { 'X-Asg-Audit-Summary': encodeURIComponent(summary) } },
);

// Coraza 需要的引擎基线指令：规则引擎必须开启，请求/响应体访问按需开启，
// 否则 phase:2(请求体)/phase:4(响应体) 的 SecRule 取不到正文、不会命中。
const BASE_ENGINE = 'SecRuleEngine On';

// mode → 命中动作：block=拦截(deny,403)，detect=仅检测放行(pass)
const actionFor = (mode: string): string => (mode === 'block' ? 'deny,status:403' : 'pass');

// SecRule action 段处理：deny/block/drop/reject 是拦截动作（大小写无关），
// status:N 是配套状态码；msg:'...' 文案里即使含这些字样也不算动作。
const BLOCK_ACTION_RE = /^(deny|block|drop|reject)$/i;
const STATUS_RE = /^status\s*:\s*\d+$/i;

// 提取 SecRule 行尾的 action 段（含外层双引号）。正则允许单引号 msg 内含双引号，
// 例如 msg:'say "deny" now'——否则会把 msg 尾部误当 action 段导致拦截动作漏判/漏中和。
const ACTION_SEG_RE = /"(?:[^"']|'[^']*')*"\s*$/;
// 从正则 match（形如 "id:..,deny,msg:'..'"）中取出不含外层引号的 body
const actionBodyOf = (match: string): string => match.replace(/\s*$/, '').slice(1, -1);

// 按逗号切 action 段，但跳过引号内的逗号（msg:'a,b,c' 必须整体算一个 token）。
// neutralize 与 hasBlockAction 共用此解析器，保证"中和什么"与"判定什么"口径一致。
const splitAction = (body: string): string[] => {
  const tokens: string[] = [];
  let cur = '';
  let quote = '';
  for (const ch of body) {
    if (quote) {
      cur += ch;
      if (ch === quote) quote = '';
    } else if (ch === "'" || ch === '"') {
      quote = ch;
      cur += ch;
    } else if (ch === ',') {
      tokens.push(cur);
      cur = '';
    } else {
      cur += ch;
    }
  }
  tokens.push(cur);
  return tokens;
};

// 仅检测模式下中和自定义规则里的拦截动作：只改 action 段（行尾最后一组引号内），
// 不碰 @rx 模式串与 msg:'...' 文案。中和后丢弃 action 段内所有 status:N。
const neutralizeDenyAction = (line: string): string => line.replace(ACTION_SEG_RE, (match) => {
  const tokens = splitAction(actionBodyOf(match));
  const hasBlock = tokens.some((tk) => BLOCK_ACTION_RE.test(tk.trim()));
  if (!hasBlock) return match;
  const out: string[] = [];
  tokens.forEach((tk) => {
    const trimmed = tk.trim();
    if (BLOCK_ACTION_RE.test(trimmed)) {
      out.push(tk.replace(trimmed, 'pass'));
    } else if (!STATUS_RE.test(trimmed)) {
      out.push(tk);
    }
  });
  return `"${out.join(',')}"`;
});

// 回读命中模式：action 段存在独立拦截动作 token 才视为拦截，
// msg:'...,deny...' 文案不算（splitAction 保证 msg 整体是一个 token）。
const hasBlockAction = (lines: string[]): boolean => lines.some((line) => {
  const m = line.match(ACTION_SEG_RE);
  if (!m) return false;
  return splitAction(actionBodyOf(m[0])).some((tk) => BLOCK_ACTION_RE.test(tk.trim()));
});

// 每个预置规则集内真实 SecRule 模板中的 __ACT__ 占位符在保存时按 mode 替换。
// 旧预置规则 ID 前缀：仅用于回读时过滤清理存量 CR，不再下发。
// 这些 ID 落在 OWASP CRS 的 9xxxxx 段，任一条被写回都会导致插件 failed to load。
const LEGACY_PRESET_ID_PREFIXES = ['id:9101', 'id:9202', 'id:9303', 'id:9404'];

// 自定义规则默认样例：useCRS=false 下的传统 Web 防护基线（122.156 实测通过）。
// 攻击 403、正常 LLM JSON/Markdown 不误杀、15 分钟 RSS 仅 +80MB。
// 四位数 ID 9001/9002 不与 CRS 的 9xxxxx 六位 ID 段冲突。
const DEFAULT_CUSTOM_RULES = `SecRule ARGS "@rx (?i)union\\s+select" "id:9001,phase:2,deny,status:403,msg:'CUSTOM-SQLI'"
SecRule ARGS "@rx <script" "id:9002,phase:2,deny,status:403,msg:'CUSTOM-XSS'"`;

interface FormState {
  requestDetect: boolean;
  responseDetect: boolean;
  enableOwaspCrs: boolean;
  ruleEngineMode: string; // detect | block
  customRules: string;
}

const defaultFormState: FormState = {
  requestDetect: true,
  responseDetect: true,
  // CRS 在 AI 场景会误杀正常请求且内存失控，默认关闭；需要传统 Web 防护时用下方自定义规则。
  enableOwaspCrs: false,
  ruleEngineMode: 'block',
  customRules: DEFAULT_CUSTOM_RULES,
};

const AiWafPage: React.FC = () => {
  const { t } = useTranslation();
  const scope = useRouteScope(PLUGIN_NAME);
  const [enabled, setEnabled] = useState(false);
  const [form, setForm] = useState<FormState>({ ...defaultFormState });
  const [initialForm, setInitialForm] = useState<FormState>({ ...defaultFormState });
  const [pluginData, setPluginData] = useState<any>(null);
  // 回读时丢弃基线指令与旧预置规则；旧规则不再回写，避免冲突 ID 被保存回 CR。
  const splitSecRules = (arr: string[]) => {
    const isBase = (s: string) => /^(SecRuleEngine|SecRequestBodyAccess|SecResponseBodyAccess)\b/.test(s.trim());
    const custom = arr.filter((s) => !isBase(s) && !LEGACY_PRESET_ID_PREFIXES.some((p) => s.includes(p)));
    return { custom: custom.join('\n') };
  };

  const { run: loadConfig, loading } = useRequest(
    () => getGlobalPluginInstance(PLUGIN_NAME),
    {
      manual: true,
      onSuccess: (res) => {
        setPluginData(res);
        setEnabled(res?.enabled ?? false);
        if (res?.rawConfigurations) {
          try {
            const cfg = yaml.load(res.rawConfigurations) as any;
            if (cfg && Array.isArray(cfg.secRules)) {
              const sec: string[] = cfg.secRules;
              const has = (kw: string) => sec.some((s) => s.includes(kw));
              const parsed: FormState = {
                requestDetect: has('SecRequestBodyAccess On'),
                responseDetect: has('SecResponseBodyAccess On'),
                enableOwaspCrs: cfg.useCRS ?? defaultFormState.enableOwaspCrs,
                // 命中动作反推模式：action 段出现拦截动作视为拦截，否则仅检测
                ruleEngineMode: hasBlockAction(sec) ? 'block' : 'detect',
                customRules: splitSecRules(sec).custom || defaultFormState.customRules,
              };
              setForm(parsed);
              setInitialForm(parsed);
            }
          } catch {
            // 存量 YAML 解析失败：明确提示，避免用户误把默认值当作存量配置后保存覆盖
            message.error(t('aiContentSec.loadFailed'));
          }
        }
      },
      onError: () => {
        message.error(t('aiContentSec.loadFailed'));
      },
    },
  );

  useEffect(() => {
    loadConfig();
  }, []);

  const handleToggle = async (checked: boolean) => {
    try {
      const params = { ...pluginData, enabled: checked };
      delete params.configurations;
      await auditPut(params, `${checked ? '开启' : '关闭'}WAF防护`);
      setPluginData(params);
      setEnabled(checked);
      message.success(t('aiContentSec.saveSuccess'));
    } catch {
      message.error(t('aiContentSec.saveFailed'));
    }
  };

  // 编译为上游真实契约 { useCRS, secRules }
  const compileSecRules = (f: FormState): string[] => {
    const out: string[] = [BASE_ENGINE];
    if (f.requestDetect) out.push('SecRequestBodyAccess On');
    if (f.responseDetect) out.push('SecResponseBodyAccess On');
    f.customRules
      .split('\n')
      .map((l) => l.trim())
      .filter((l) => l.length > 0)
      // 仅检测模式下中和自定义规则的拦截动作（只改 action 段，不碰匹配串/msg），
      // 否则默认样例自带的 deny,status:403 会绕过 mode 真拦截；也与回读 hasBlockAction 一致。
      .forEach((l) => out.push(f.ruleEngineMode === 'detect' ? neutralizeDenyAction(l) : l));
    return out;
  };

  const buildRawConfig = () => yaml.dump({
    useCRS: form.enableOwaspCrs,
    secRules: compileSecRules(form),
  });

  const handleSave = async () => {
    try {
      const rawConfig = buildRawConfig();
      const params = { ...pluginData, enabled, rawConfigurations: rawConfig };
      delete params.configurations;
      await auditPut(params, '保存WAF防护配置');
      setPluginData(params);
      if (scope.selected.length) {
        const failed: string[] = [];
        await Promise.all(scope.selected.map(async (n) => {
          try {
            await updateRoutePluginInstance({ name: n, pluginName: PLUGIN_NAME }, { enabled: true, rawConfigurations: rawConfig });
          } catch { failed.push(n); }
        }));
        if (failed.length) message.warning(t('aiContentSec.routeScope.syncFail', { names: failed.join(', ') }));
        await scope.reload();
      }
      setInitialForm({ ...form });
      message.success(t('aiContentSec.saveSuccess'));
    } catch {
      message.error(t('aiContentSec.saveFailed'));
    }
  };

  const handleReset = () => {
    setForm({ ...initialForm });
  };

  const updateField = <K extends keyof FormState>(key: K, value: FormState[K]) => {
    setForm(prev => ({ ...prev, [key]: value }));
  };

  const handleSyntaxCheck = () => {
    if (form.customRules.includes('SecRule')) {
      message.success(t('aiContentSec.waf.syntaxCheckSuccess'));
    } else {
      message.error(t('aiContentSec.waf.syntaxCheckFailed'));
    }
  };

  const handleFormat = () => {
    const formatted = form.customRules
      .split('\n')
      .map(line => line.trim())
      .filter(line => line.length > 0)
      .join('\n');
    updateField('customRules', formatted);
    message.success(t('aiContentSec.waf.formatSuccess'));
  };

  return (
    <div style={{ padding: '0 0 24px' }}>
      {/* Zone 1: Plugin Status */}
      <Card
        title={t('aiContentSec.pluginStatus')}
        style={{ marginBottom: 16 }}
        loading={loading}
      >
        <Space size="large" align="center">
          <Switch
            checked={enabled}
            onChange={handleToggle}
            checkedChildren={t('aiContentSec.on')}
            unCheckedChildren={t('aiContentSec.off')}
          />
          <Tag color={enabled ? 'green' : 'default'}>
            {enabled ? t('aiContentSec.enabled') : t('aiContentSec.disabled')}
          </Tag>
          <Typography.Text type="secondary">
            {t('aiContentSec.routeScope.summary', { count: scope.bound.length })}
          </Typography.Text>
        </Space>
        <GlobalSwitchHint />
      </Card>

      {/* Zone 2: Route Scope */}
      <RouteScopeCard scope={scope} getRawConfig={buildRawConfig} />

      {/* Zone 3: Configuration */}
      <Card title={t('aiContentSec.config')} style={{ marginBottom: 16 }}>
        <div style={{ maxWidth: 700 }}>
          <div style={{ marginBottom: 16, display: 'flex', alignItems: 'center', gap: 8 }}>
            <span style={{ fontWeight: 500 }}>{t('aiContentSec.waf.requestDetect')}</span>
            <Switch
              checked={form.requestDetect}
              onChange={v => updateField('requestDetect', v)}
              checkedChildren={t('aiContentSec.on')}
              unCheckedChildren={t('aiContentSec.off')}
            />
          </div>

          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 4, display: 'flex', alignItems: 'center', gap: 8 }}>
              <span style={{ fontWeight: 500 }}>{t('aiContentSec.waf.responseDetect')}</span>
              <Switch
                checked={form.responseDetect}
                onChange={v => updateField('responseDetect', v)}
                checkedChildren={t('aiContentSec.on')}
                unCheckedChildren={t('aiContentSec.off')}
              />
            </div>
            <span style={{ color: '#faad14', fontSize: 12, marginLeft: 8 }}>
              {t('aiContentSec.waf.responseDetectHint')}
            </span>
          </div>

          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 4, display: 'flex', alignItems: 'center', gap: 8 }}>
              <span style={{ fontWeight: 500 }}>{t('aiContentSec.waf.enableOwaspCrs')}</span>
              <Switch
                checked={form.enableOwaspCrs}
                onChange={v => updateField('enableOwaspCrs', v)}
                checkedChildren={t('aiContentSec.on')}
                unCheckedChildren={t('aiContentSec.off')}
              />
            </div>
            <span style={{ color: '#faad14', fontSize: 12, marginLeft: 8 }}>
              {t('aiContentSec.waf.crsWarning')}
            </span>
          </div>

          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 4, fontWeight: 500 }}>{t('aiContentSec.waf.ruleEngineMode')}</div>
            <Radio.Group
              value={form.ruleEngineMode}
              onChange={e => updateField('ruleEngineMode', e.target.value)}
            >
              <Radio value="detect">{t('aiContentSec.waf.detectMode')}</Radio>
              <Radio value="block">{t('aiContentSec.waf.blockMode')}</Radio>
            </Radio.Group>
            {form.ruleEngineMode === 'detect' && (
              <div style={{ color: '#999', fontSize: 12, marginTop: 4 }}>
                {t('aiContentSec.waf.detectModeHint')}
              </div>
            )}
          </div>

        </div>
      </Card>

      {/* 预置规则集已下线：LLM 场景规则迁至提示注入防护，传统 Web 攻击用下方自定义规则 */}
      <Typography.Paragraph type="secondary" style={{ marginBottom: 16 }}>
        {t('aiContentSec.waf.presetRulesRetired', 'AI 预置规则集已下线：提示注入类规则已迁移至「提示注入防护」；传统 Web 攻击请使用下方自定义规则（OWASP CRS 在 AI 场景会误拦截且占用大量内存，不建议启用）。')}
      </Typography.Paragraph>

      {/* Zone 3.2: Custom WAF Rules */}
      <Card title={t('aiContentSec.waf.customRules')} style={{ marginBottom: 16 }}>
        <p style={{ color: '#666', marginBottom: 12 }}>
          {t('aiContentSec.waf.customRulesHint')}
        </p>
        <Input.TextArea
          value={form.customRules}
          onChange={e => updateField('customRules', e.target.value)}
          rows={6}
          style={{
            fontFamily: 'monospace',
            backgroundColor: '#1e1e2e',
            color: '#cdd6f4',
            border: '1px solid #45475a',
          }}
        />
        <div style={{ marginTop: 12, display: 'flex', justifyContent: 'flex-end' }}>
          <Space>
            <Button onClick={handleSyntaxCheck}>{t('aiContentSec.waf.syntaxCheck')}</Button>
            <Button onClick={handleFormat}>{t('aiContentSec.waf.format')}</Button>
          </Space>
        </div>
      </Card>

      {/* Zone 4: 保存动作（整页配置作用于所有卡片，置于全部内容卡之后） */}
      <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
        <Button type="primary" onClick={handleSave}>{t('aiContentSec.saveConfig')}</Button>
        <Button onClick={handleReset}>{t('aiContentSec.resetConfig')}</Button>
      </div>

    </div>
  );
};

export default AiWafPage;
