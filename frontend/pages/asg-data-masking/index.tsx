import React, { useEffect, useState } from 'react';
import {
  Button, Card, Checkbox, Divider, Input, InputNumber, message, Modal, Popconfirm,
  Radio, Select, Space, Switch, Table, Tag, Typography,
} from 'antd';
import { useRequest } from 'ahooks';
import {
  getGlobalPluginInstance, updateGlobalPluginInstance, updateRoutePluginInstance,
} from '@/services';
import { useTranslation } from 'react-i18next';
import yaml from 'js-yaml';
import { GlobalSwitchHint, RouteScopeCard, useRouteScope } from '../_route-scope';

const PLUGIN_NAME = 'asg-data-masking';

interface ReplaceRule {
  regex: string;
  type: 'replace' | 'hash';
  restore: boolean;
  value: string;
}

interface AllowlistItem {
  tool: string;
  paths: string[];
}

interface FormState {
  denyOpenai: boolean;
  denyRaw: boolean;
  systemDeny: boolean;
  denyJsonpath: string;
  denyWords: string;
  denyCode?: number;
  denyMessage: string;
  denyRawMessage: string;
  denyContentType: string;
  rules: ReplaceRule[];
  toolCheck: boolean;
  toolRestore: boolean;
  allowlist: AllowlistItem[];
  maxCallBytes: number;
  maxBufferBytes: number;
  maxUnparsedBytes: number;
  maxCalls: number;
  toolDefCheck: boolean;
  action: string;
}

// denyCode deliberately left unset: the built-in plugin treats an absent
// deny_code as its own default (200), matching the plugin detail page.
// systemDeny defaults to true to match the bundled ai-data-masking spec
// (spec.yaml system_deny default: true); only an explicit saved false overrides it.
const defaultForm: FormState = {
  denyOpenai: true,
  denyRaw: false,
  systemDeny: true,
  denyJsonpath: '',
  denyWords: '',
  denyCode: undefined,
  denyMessage: '',
  denyRawMessage: '',
  denyContentType: 'application/json',
  rules: [],
  toolCheck: false,
  toolRestore: false,
  allowlist: [],
  maxCallBytes: 1048576,
  maxBufferBytes: 4194304,
  maxUnparsedBytes: 0,
  maxCalls: 128,
  toolDefCheck: false,
  // Only alert/block are real actions; masking is driven by replace_roles.
  action: 'alert',
};

const num = (v: any, fallback: number): number =>
  typeof v === 'number' && Number.isFinite(v) ? v : fallback;

const parseConfig = (cfg: any, defaults: Pick<FormState, 'denyMessage' | 'denyRawMessage'>): FormState => {
  const c = cfg && typeof cfg === 'object' ? cfg : {};
  const enhance = c.asg_enhance && typeof c.asg_enhance === 'object' ? c.asg_enhance : {};
  const tools = c.tool_arguments && typeof c.tool_arguments === 'object' ? c.tool_arguments : {};
  const defs = c.tool_definitions && typeof c.tool_definitions === 'object' ? c.tool_definitions : {};
  const limits = tools.limits && typeof tools.limits === 'object' ? tools.limits : {};
  const rawWords: string[] = Array.isArray(c.deny_words) ? c.deny_words.map(String) : [];
  const rawRules: ReplaceRule[] = Array.isArray(c.replace_roles)
    ? c.replace_roles.map((r: any) => ({
        regex: r?.regex ?? '',
        type: r?.type === 'hash' ? 'hash' : 'replace',
        restore: Boolean(r?.restore),
        value: r?.value ?? '',
      }))
    : [];
  return {
    denyOpenai: c.deny_openai ?? defaultForm.denyOpenai,
    denyRaw: c.deny_raw ?? defaultForm.denyRaw,
    systemDeny: c.system_deny ?? defaultForm.systemDeny,
    denyJsonpath: Array.isArray(c.deny_jsonpath) ? c.deny_jsonpath.join(', ') : '',
    denyWords: rawWords.join('\n'),
    denyCode: typeof c.deny_code === 'number' && Number.isFinite(c.deny_code) ? c.deny_code : undefined,
    denyMessage: c.deny_message ?? defaults.denyMessage,
    denyRawMessage: c.deny_raw_message ?? defaults.denyRawMessage,
    denyContentType: c.deny_content_type ?? defaultForm.denyContentType,
    rules: rawRules,
    toolCheck: Boolean(tools.check),
    toolRestore: Boolean(tools.restore),
    allowlist: Array.isArray(tools.restore_allowlist)
      ? tools.restore_allowlist.map((a: any) => ({
          tool: a?.tool ?? '',
          paths: Array.isArray(a?.paths) ? a.paths.map(String) : [],
        }))
      : [],
    maxCallBytes: num(limits.max_call_bytes, defaultForm.maxCallBytes),
    maxBufferBytes: num(limits.max_buffer_bytes, defaultForm.maxBufferBytes),
    maxUnparsedBytes: num(limits.max_unparsed_bytes, defaultForm.maxUnparsedBytes),
    maxCalls: num(limits.max_calls, defaultForm.maxCalls),
    toolDefCheck: Boolean(defs.check),
    // Legacy action='mask' only differed by returning deny_code instead of
    // continuing; map it to alert so the page never writes a non-action value.
    action: enhance.action === 'block' ? 'block' : 'alert',
  };
};

// Merge on top of the original config so fields not exposed in this form are
// preserved on save. The block response reuses deny_code/deny_message so there
// is a single source of truth for the reject status and message.
const buildConfig = (form: FormState, original: any): any => {
  const cfg: any = original && typeof original === 'object' ? { ...original } : {};
  cfg.deny_openai = form.denyOpenai;
  cfg.deny_raw = form.denyRaw;
  cfg.system_deny = form.systemDeny;
  cfg.deny_jsonpath = form.denyJsonpath.split(',').map(s => s.trim()).filter(Boolean);
  cfg.deny_words = form.denyWords.split('\n').map(s => s.trim()).filter(Boolean);
  if (form.denyCode === undefined) {
    delete cfg.deny_code;
  } else {
    cfg.deny_code = form.denyCode;
  }
  cfg.deny_message = form.denyMessage;
  cfg.deny_raw_message = form.denyRawMessage;
  cfg.deny_content_type = form.denyContentType;
  cfg.replace_roles = form.rules
    .filter(r => r.regex.trim())
    .map(r => ({ regex: r.regex, type: r.type, restore: r.restore, value: r.value }));
  cfg.tool_arguments = {
    ...(cfg.tool_arguments && typeof cfg.tool_arguments === 'object' ? cfg.tool_arguments : {}),
    check: form.toolCheck,
    restore: form.toolRestore,
    restore_allowlist: form.allowlist
      .filter(a => a.tool.trim())
      .map(a => ({ tool: a.tool, paths: a.paths.filter(p => p.trim()) })),
    limits: {
      ...(cfg.tool_arguments?.limits && typeof cfg.tool_arguments.limits === 'object'
        ? cfg.tool_arguments.limits : {}),
      max_call_bytes: form.maxCallBytes,
      max_buffer_bytes: form.maxBufferBytes,
      max_calls: form.maxCalls,
    },
  };
  if (form.maxUnparsedBytes > 0) {
    cfg.tool_arguments.limits.max_unparsed_bytes = form.maxUnparsedBytes;
  } else {
    delete cfg.tool_arguments.limits.max_unparsed_bytes;
  }
  cfg.tool_definitions = {
    ...(cfg.tool_definitions && typeof cfg.tool_definitions === 'object' ? cfg.tool_definitions : {}),
    check: form.toolDefCheck,
  };
  cfg.asg_enhance = {
    ...(cfg.asg_enhance && typeof cfg.asg_enhance === 'object' ? cfg.asg_enhance : {}),
    action: form.action,
    // Keep block responses in sync with the single reject status/message above.
    // 200 is the built-in deny_code default when the field is left empty.
    block_code: form.denyCode ?? 200,
    block_message: form.denyMessage,
  };
  return cfg;
};

// Mirrors pointer_tokens() in the plugin's tool_config.rs. A restore path must
// be a raw JSON Pointer, and "~" may only introduce "~0" or "~1".
const pointerTokens = (
  pointer: string,
): { tokens?: string[]; error?: 'prefix' | 'escape' } => {
  if (!pointer) return { tokens: [] };
  if (!pointer.startsWith('/')) return { error: 'prefix' };
  const tokens: string[] = [];
  for (const part of pointer.slice(1).split('/')) {
    let token = '';
    for (let i = 0; i < part.length; i++) {
      if (part[i] !== '~') { token += part[i]; continue; }
      const next = part[i + 1];
      if (next === '0') { token += '~'; i++; }
      else if (next === '1') { token += '/'; i++; }
      else return { error: 'escape' };
    }
    tokens.push(token);
  }
  return { tokens };
};

const fillName = (template: string, value: string) => template.replace('{name}', value);

// The plugin rejects the whole config (Envoy NACK, plugin not loaded at all)
// when the tool restore block cannot be deserialized, so every rule from
// ToolArgumentsConfig::deserialize is checked here before saving.
const validateRestore = (form: FormState, tr: (key: string) => string): string | null => {
  const entries = form.allowlist.filter(a => a.tool.trim());
  // 只有"还原开着却没有白名单"才算错；但已录入的条目一律校验，
  // 因为它们会写进配置，开关一开插件就会按同一套规则校验并拒绝整份配置。
  if (entries.length === 0) return form.toolRestore ? tr('restoreNeedsAllowlist') : null;
  const seenTools = new Set<string>();
  for (const entry of entries) {
    if (seenTools.has(entry.tool)) return fillName(tr('restoreDuplicateTool'), entry.tool);
    seenTools.add(entry.tool);
    const paths = entry.paths.filter(p => p.trim());
    if (paths.length === 0) return fillName(tr('restoreEmptyPaths'), entry.tool);
    const seenPaths = new Set<string>();
    for (const path of paths) {
      const parsed = pointerTokens(path);
      if (parsed.error === 'prefix') return fillName(tr('restoreBadPointer'), entry.tool);
      if (parsed.error === 'escape') return fillName(tr('restoreBadEscape'), path);
      const key = JSON.stringify(parsed.tokens);
      if (seenPaths.has(key)) return fillName(tr('restoreDuplicatePath'), entry.tool);
      seenPaths.add(key);
    }
  }
  return null;
};

// ToolLimits (tool_config.rs) rejects any non-positive value once tool
// processing is enabled, so an InputNumber cleared to 0 would make the whole
// plugin config fail to load.
const validateLimits = (form: FormState, tr: (key: string) => string): string | null => {
  if (!form.toolCheck && !form.toolRestore && !form.toolDefCheck) return null;
  const positive = (v: number) => typeof v === 'number' && Number.isFinite(v) && v > 0;
  for (const [value, labelKey] of [
    [form.maxCallBytes, 'maxCallBytes'],
    [form.maxBufferBytes, 'maxBufferBytes'],
    [form.maxCalls, 'maxCalls'],
  ] as [number, string][]) {
    if (!positive(value)) return fillName(tr('limitPositive'), tr(labelKey));
  }
  return null;
};

const validateForm = (form: FormState, tr: (key: string) => string): string | null =>
  validateLimits(form, tr) ?? validateRestore(form, tr);

const DataMaskingPage: React.FC = () => {
  const { t } = useTranslation();
  const tr = (key: string) => t(`aiDataMasking.${key}`);
  const denyDefaults = {
    denyMessage: t('aiDataMasking.defaultDenyMessage'),
    denyRawMessage: t('aiDataMasking.defaultDenyRawMessage'),
  };
  // Route-level instances (two-layer model, same as the other AI security pages)
  const scope = useRouteScope(PLUGIN_NAME);

  const [enabled, setEnabled] = useState(false);
  const [form, setForm] = useState<FormState>({ ...defaultForm, ...denyDefaults });
  const [initialForm, setInitialForm] = useState<FormState>({ ...defaultForm, ...denyDefaults });
  const [originalCfg, setOriginalCfg] = useState<any>({});
  const [pluginData, setPluginData] = useState<any>(null);

  // Modal state for custom deny words
  const [wordModalVisible, setWordModalVisible] = useState(false);
  const [editingWord, setEditingWord] = useState<string | null>(null);
  const [wordValue, setWordValue] = useState('');

  // Modal state for replacement rules
  const [modalVisible, setModalVisible] = useState(false);
  const [editingIndex, setEditingIndex] = useState(-1);
  const [ruleRegex, setRuleRegex] = useState('');
  const [ruleType, setRuleType] = useState<'replace' | 'hash'>('replace');
  const [ruleRestore, setRuleRestore] = useState(false);
  const [ruleValue, setRuleValue] = useState('');

  // Modal state for tool restore allowlist
  const [allowModalVisible, setAllowModalVisible] = useState(false);
  const [editingAllowIndex, setEditingAllowIndex] = useState(-1);
  const [allowTool, setAllowTool] = useState('');
  const [allowPaths, setAllowPaths] = useState('');

  const { run: loadConfig, loading } = useRequest(
    () => getGlobalPluginInstance(PLUGIN_NAME),
    {
      manual: true,
      onSuccess: res => {
        setPluginData(res);
        setEnabled(Boolean(res?.enabled));
        let cfg: any = {};
        if (res?.rawConfigurations) {
          try { cfg = yaml.load(res.rawConfigurations) || {}; } catch { cfg = {}; }
        }
        const parsed = parseConfig(cfg, denyDefaults);
        setOriginalCfg(cfg);
        setForm(parsed);
        setInitialForm({ ...parsed });
      },
      onError: () => message.error(tr('loadFailed')),
    },
  );

  useEffect(() => { loadConfig(); }, []);

  const updateField = <K extends keyof FormState>(key: K, value: FormState[K]) =>
    setForm(prev => ({ ...prev, [key]: value }));

  // Raw config of the current form, shared by toggle / save / route-scope so the
  // three writers can never drift apart.
  const buildRaw = () => yaml.dump(buildConfig(form, originalCfg));

  const handleToggle = async (v: boolean) => {
    // Enabling writes the current form too, so the same guard applies.
    if (v) {
      const invalid = validateForm(form, tr);
      if (invalid) { message.warning(invalid); return; }
    }
    setEnabled(v);
    if (!pluginData) return;
    const params = {
      ...pluginData, enabled: v,
      rawConfigurations: buildRaw(),
    };
    delete params.configurations;
    try {
      await updateGlobalPluginInstance(PLUGIN_NAME, params);
      message.success(tr('saveSuccess'));
    } catch {
      setEnabled(!v);
      message.error(tr('saveFailed'));
    }
  };

  const handleSave = async () => {
    if (!pluginData) { message.error(tr('loadFailed')); return; }
    const invalid = validateForm(form, tr);
    if (invalid) { message.warning(invalid); return; }
    const raw = buildRaw();
    const params = { ...pluginData, enabled, rawConfigurations: raw };
    delete params.configurations;
    try {
      await updateGlobalPluginInstance(PLUGIN_NAME, params);
      // Route-level instances carry their own copy of the config; push the saved
      // parameters to every selected route so one "save" means the same thing.
      if (scope.selected.length) {
        const failed: string[] = [];
        await Promise.all(scope.selected.map(async (n: string) => {
          try {
            await updateRoutePluginInstance(
              { name: n, pluginName: PLUGIN_NAME },
              { enabled: true, rawConfigurations: raw },
            );
          } catch { failed.push(n); }
        }));
        if (failed.length) {
          message.warning(t('aiContentSec.routeScope.syncFail', { names: failed.join(', ') }));
        }
        await scope.reload();
      }
      setOriginalCfg(yaml.load(raw) || {});
      setInitialForm({ ...form });
      message.success(tr('saveSuccess'));
    } catch {
      message.error(tr('saveFailed'));
    }
  };

  const handleReset = () => setForm({ ...initialForm });

  // Custom deny word CRUD
  const wordList = form.denyWords.split('\n').map(s => s.trim()).filter(Boolean);
  const handleAddWord = () => { setEditingWord(null); setWordValue(''); setWordModalVisible(true); };
  const handleEditWord = (word: string) => { setEditingWord(word); setWordValue(word); setWordModalVisible(true); };
  const handleDeleteWord = (word: string) => {
    updateField('denyWords', wordList.filter(w => w !== word).join('\n'));
  };
  const handleWordOk = () => {
    const value = wordValue.trim();
    if (!value) { message.warning(tr('wordRequired')); return; }
    const next = [...wordList];
    if (editingWord === null) {
      if (!next.includes(value)) next.push(value);
    } else {
      next[next.indexOf(editingWord)] = value;
    }
    updateField('denyWords', next.join('\n'));
    setWordModalVisible(false);
  };

  // Replacement rule modal
  const handleAddRule = () => {
    setEditingIndex(-1); setRuleRegex(''); setRuleType('replace'); setRuleRestore(false); setRuleValue('');
    setModalVisible(true);
  };
  const handleEditRule = (record: ReplaceRule, index: number) => {
    setEditingIndex(index); setRuleRegex(record.regex); setRuleType(record.type);
    setRuleRestore(record.restore); setRuleValue(record.value); setModalVisible(true);
  };
  const handleDeleteRule = (index: number) => {
    updateField('rules', form.rules.filter((_, i) => i !== index));
  };
  const handleModalOk = () => {
    if (!ruleRegex.trim()) { message.warning(tr('regexRequired')); return; }
    const next = [...form.rules];
    const item: ReplaceRule = { regex: ruleRegex, type: ruleType, restore: ruleRestore, value: ruleValue };
    if (editingIndex === -1) next.push(item); else next[editingIndex] = item;
    updateField('rules', next);
    setModalVisible(false);
  };

  // Allowlist modal
  const handleAddAllow = () => {
    setEditingAllowIndex(-1); setAllowTool(''); setAllowPaths(''); setAllowModalVisible(true);
  };
  const handleEditAllow = (record: AllowlistItem, index: number) => {
    setEditingAllowIndex(index); setAllowTool(record.tool); setAllowPaths(record.paths.join(', '));
    setAllowModalVisible(true);
  };
  const handleDeleteAllow = (index: number) => {
    updateField('allowlist', form.allowlist.filter((_, i) => i !== index));
  };
  const handleAllowOk = () => {
    if (!allowTool.trim()) { message.warning(tr('toolRequired')); return; }
    const next = [...form.allowlist];
    const item: AllowlistItem = {
      // 工具名原样写入配置，插件按原样匹配；带空格会让"看起来同名"却不重复。
      tool: allowTool.trim(),
      paths: allowPaths.split(',').map(s => s.trim()).filter(Boolean),
    };
    // 同一条目的空路径/非法指针/重复路径，以及工具名是否与已有条目重复，
    // 在这里就拦下来，不等保存（开关关着时也要拦，因为条目会被写进配置）。
    const entryError = validateRestore({ ...form, toolRestore: true, allowlist: [item] }, tr);
    if (entryError) { message.warning(entryError); return; }
    if (form.allowlist.some((a, i) => i !== editingAllowIndex && a.tool === item.tool)) {
      message.warning(fillName(tr('restoreDuplicateTool'), item.tool));
      return;
    }
    if (editingAllowIndex === -1) next.push(item); else next[editingAllowIndex] = item;
    updateField('allowlist', next);
    setAllowModalVisible(false);
  };

  const wordColumns = [
    // dataSource 是 string[]，记录本身就是词，取不到 dataIndex 字段
    { title: tr('denyWord'), key: 'word', render: (_: any, word: string) => <code>{word}</code> },
    { title: tr('operation'), key: 'operation', width: 160,
      render: (_: any, word: string) => (
        <Space size="small">
          <a onClick={() => handleEditWord(word)}>{tr('edit')}</a>
          <Popconfirm title={tr('deleteConfirm')} onConfirm={() => handleDeleteWord(word)}
            cancelText={tr('cancel')}>
            <a style={{ color: '#ff4d4f' }}>{tr('delete')}</a>
          </Popconfirm>
        </Space>
      ) },
  ];

  const ruleColumns = [
    { title: tr('regex'), dataIndex: 'regex', key: 'regex', render: (v: string) => <code>{v}</code> },
    { title: tr('replaceType'), dataIndex: 'type', key: 'type',
      render: (v: string) => <Tag>{tr(v === 'hash' ? 'replaceTypeHash' : 'replaceTypeReplace')}</Tag> },
    { title: tr('restore'), dataIndex: 'restore', key: 'restore',
      render: (v: boolean) => (v ? tr('yes') : tr('no')) },
    { title: tr('value'), dataIndex: 'value', key: 'value' },
    { title: tr('operation'), key: 'operation', width: 160,
      render: (_: any, __: ReplaceRule, index: number) => (
        <Space size="small">
          <a onClick={() => handleEditRule(form.rules[index], index)}>{tr('edit')}</a>
          <Popconfirm title={tr('deleteConfirm')} onConfirm={() => handleDeleteRule(index)}
            cancelText={tr('cancel')}>
            <a style={{ color: '#ff4d4f' }}>{tr('delete')}</a>
          </Popconfirm>
        </Space>
      ) },
  ];

  const allowColumns = [
    { title: tr('toolName'), dataIndex: 'tool', key: 'tool' },
    { title: tr('paths'), dataIndex: 'paths', key: 'paths',
      render: (v: string[]) => <code>{v.join(', ')}</code> },
    { title: tr('operation'), key: 'operation', width: 160,
      render: (_: any, __: AllowlistItem, index: number) => (
        <Space size="small">
          <a onClick={() => handleEditAllow(form.allowlist[index], index)}>{tr('edit')}</a>
          <Popconfirm title={tr('deleteConfirm')} onConfirm={() => handleDeleteAllow(index)}
            cancelText={tr('cancel')}>
            <a style={{ color: '#ff4d4f' }}>{tr('delete')}</a>
          </Popconfirm>
        </Space>
      ) },
  ];

  return (
    <div style={{ padding: '0 0 24px' }}>
      {/* Zone 1: 插件状态（全局层开关） */}
      <Card title={tr('pluginStatus')} style={{ marginBottom: 16 }} loading={loading}>
        <Space size="large" align="center">
          <Switch checked={enabled} onChange={handleToggle}
            checkedChildren={tr('on')} unCheckedChildren={tr('off')} />
          <Tag color={enabled ? 'green' : 'default'}>{enabled ? tr('enabled') : tr('disabled')}</Tag>
          <Typography.Text type="secondary">
            {t('aiContentSec.routeScope.summary', { count: scope.bound.length })}
          </Typography.Text>
        </Space>
        <GlobalSwitchHint />
      </Card>

      {/* Zone 2: 作用路由（路由层，位置与其他 AI 安全页保持一致：紧跟插件状态） */}
      <RouteScopeCard
        scope={scope}
        getRawConfig={buildRaw}
        validate={() => {
          const invalid = validateForm(form, tr);
          if (invalid) { message.warning(invalid); return false; }
          return true;
        }}
      />

      {/* Zone 3: 配置项 */}
      <Card title={tr('config')} style={{ marginBottom: 16 }}>
        <div style={{ maxWidth: 700 }}>
          <div style={{ marginBottom: 16, display: 'flex', alignItems: 'center', gap: 8 }}>
            <span style={{ fontWeight: 500 }}>{tr('denyOpenai')}</span>
            <Switch checked={form.denyOpenai} onChange={v => updateField('denyOpenai', v)}
              checkedChildren={tr('on')} unCheckedChildren={tr('off')} />
          </div>
          <div style={{ marginBottom: 16, display: 'flex', alignItems: 'center', gap: 8 }}>
            <span style={{ fontWeight: 500 }}>{tr('denyRaw')}</span>
            <Switch checked={form.denyRaw} onChange={v => updateField('denyRaw', v)}
              checkedChildren={tr('on')} unCheckedChildren={tr('off')} />
          </div>
          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 8, fontWeight: 500 }}>{tr('jsonpathHint')}</div>
            <Input value={form.denyJsonpath} onChange={e => updateField('denyJsonpath', e.target.value)} />
          </div>

          <Divider />

          <div style={{ marginBottom: 16, display: 'flex', alignItems: 'center', gap: 8 }}>
            <span style={{ fontWeight: 500 }}>{tr('systemDeny')}</span>
            <Switch checked={form.systemDeny} onChange={v => updateField('systemDeny', v)}
              checkedChildren={tr('on')} unCheckedChildren={tr('off')} />
          </div>
          <div style={{ marginBottom: 16, color: '#999' }}>{tr('systemDenyHint')}</div>

        </div>

        <Divider />

        <Card type="inner" size="small" title={tr('denyWords')}
          extra={<Button type="primary" size="small" onClick={handleAddWord}>{tr('addDenyWord')}</Button>}>
          <Table dataSource={wordList} columns={wordColumns as any} rowKey={(w: string) => w}
            pagination={false} size="small" tableLayout="fixed" locale={{ emptyText: tr('noDenyWords') }} />
        </Card>

        <Card type="inner" size="small" title={tr('replaceRules')} style={{ marginTop: 16 }}
          extra={<Button type="primary" size="small" onClick={handleAddRule}>{tr('addRule')}</Button>}>
          <Table dataSource={form.rules} columns={ruleColumns as any} rowKey={(_, i) => String(i)}
            pagination={false} size="small" tableLayout="fixed" locale={{ emptyText: tr('noReplaceRules') }} />
        </Card>

        <Divider />

        <div style={{ maxWidth: 700 }}>
          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 8, fontWeight: 500 }}>{tr('detectMode')}</div>
            <Radio.Group value={form.action} onChange={e => updateField('action', e.target.value)}>
              <Radio value="block">{tr('detectModeBlock')}</Radio>
              <Radio value="alert">{tr('detectModeAlert')}</Radio>
            </Radio.Group>
            <div style={{ marginTop: 8, color: '#999' }}>{tr('detectModeHint')}</div>
          </div>

          <Divider />
          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 8, fontWeight: 500 }}>{tr('rejectResponse')}</div>
            <div style={{ marginTop: 8, display: 'flex', alignItems: 'center', gap: 8 }}>
              <span style={{ fontWeight: 500 }}>{tr('denyCode')}</span>
              <InputNumber min={100} max={599} value={form.denyCode} placeholder={tr('denyCodeHint')}
                onChange={v => updateField('denyCode', v === null ? undefined : Number(v))} />
            </div>
            <div style={{ marginTop: 8 }}>
              <div style={{ marginBottom: 4 }}>{tr('denyMessage')}</div>
              <Input value={form.denyMessage} onChange={e => updateField('denyMessage', e.target.value)} />
            </div>
            <div style={{ marginTop: 8 }}>
              <div style={{ marginBottom: 4 }}>{tr('denyRawMessage')}</div>
              <Input value={form.denyRawMessage} onChange={e => updateField('denyRawMessage', e.target.value)} />
            </div>
            <div style={{ marginTop: 8 }}>
              <div style={{ marginBottom: 4 }}>{tr('denyContentType')}</div>
              <Input value={form.denyContentType} onChange={e => updateField('denyContentType', e.target.value)} />
            </div>
          </div>

          <Divider />

          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 8, fontWeight: 500 }}>{tr('toolArguments')}</div>
            <Checkbox checked={form.toolCheck} onChange={e => updateField('toolCheck', e.target.checked)}>
              {tr('toolCheck')}
            </Checkbox>
            <div style={{ marginTop: 8 }}>
              <Checkbox checked={form.toolRestore} onChange={e => updateField('toolRestore', e.target.checked)}>
                {tr('toolRestore')}
              </Checkbox>
            </div>
            <div style={{ marginTop: 8 }}>
              <Checkbox checked={form.toolDefCheck} onChange={e => updateField('toolDefCheck', e.target.checked)}>
                {tr('toolDefCheck')}
              </Checkbox>
            </div>
          </div>
        </div>

        <Card type="inner" size="small" title={tr('restoreAllowlist')} style={{ marginTop: 12 }}
          extra={<Button type="primary" size="small" onClick={handleAddAllow}>{tr('addAllowlist')}</Button>}>
          <Table dataSource={form.allowlist} columns={allowColumns as any} rowKey={(_, i) => String(i)}
            pagination={false} size="small" tableLayout="fixed" locale={{ emptyText: tr('allowlistHint') }} />
        </Card>

        <div style={{ maxWidth: 700 }}>
          <div style={{ marginTop: 16, fontWeight: 500, marginBottom: 8 }}>{tr('limits')}</div>
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(2, minmax(0, 1fr))', gap: '12px 16px' }}>
            <div>
              <div style={{ marginBottom: 4 }}>{tr('maxCallBytes')}</div>
              <InputNumber min={1} style={{ width: '100%' }} value={form.maxCallBytes}
                onChange={v => updateField('maxCallBytes', Number(v))} />
            </div>
            <div>
              <div style={{ marginBottom: 4 }}>{tr('maxBufferBytes')}</div>
              <InputNumber min={1} style={{ width: '100%' }} value={form.maxBufferBytes}
                onChange={v => updateField('maxBufferBytes', Number(v))} />
            </div>
            <div>
              <div style={{ marginBottom: 4 }}>{tr('maxUnparsedBytes')}</div>
              <InputNumber min={0} style={{ width: '100%' }} value={form.maxUnparsedBytes}
                onChange={v => updateField('maxUnparsedBytes', Number(v))} />
            </div>
            <div>
              <div style={{ marginBottom: 4 }}>{tr('maxCalls')}</div>
              <InputNumber min={1} style={{ width: '100%' }} value={form.maxCalls}
                onChange={v => updateField('maxCalls', Number(v))} />
            </div>
          </div>
        </div>
      </Card>

      {/* Zone 4: 保存动作（整页配置作用于所有卡片，置于全部内容卡之后） */}
      <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
        <Button type="primary" onClick={handleSave}>{tr('saveConfig')}</Button>
        <Button onClick={handleReset}>{tr('resetConfig')}</Button>
      </div>

      <Modal title={editingWord === null ? tr('addDenyWord') : tr('edit')}
        open={wordModalVisible} onOk={handleWordOk} onCancel={() => setWordModalVisible(false)}>
        <div style={{ marginBottom: 4 }}>{tr('denyWord')}</div>
        <Input value={wordValue} onChange={e => setWordValue(e.target.value)} />
      </Modal>

      <Modal title={editingIndex === -1 ? tr('addRule') : tr('edit')}
        open={modalVisible} onOk={handleModalOk} onCancel={() => setModalVisible(false)}>
        <div style={{ marginBottom: 16 }}>
          <div style={{ marginBottom: 4 }}>{tr('regex')}</div>
          <Input value={ruleRegex} onChange={e => setRuleRegex(e.target.value)} />
        </div>
        <div style={{ marginBottom: 16 }}>
          <div style={{ marginBottom: 4 }}>{tr('replaceType')}</div>
          <Select style={{ width: '100%' }} value={ruleType} onChange={setRuleType}
            options={[
              { value: 'replace', label: tr('replaceTypeReplace') },
              { value: 'hash', label: tr('replaceTypeHash') },
            ]} />
        </div>
        <div style={{ marginBottom: 16 }}>
          <div style={{ marginBottom: 4 }}>{tr('value')}</div>
          <Input value={ruleValue} onChange={e => setRuleValue(e.target.value)} />
        </div>
        <Checkbox checked={ruleRestore} onChange={e => setRuleRestore(e.target.checked)}>{tr('restore')}</Checkbox>
      </Modal>

      <Modal title={tr('addAllowlist')} open={allowModalVisible} onOk={handleAllowOk}
        onCancel={() => setAllowModalVisible(false)}>
        <div style={{ marginBottom: 16 }}>
          <div style={{ marginBottom: 4 }}>{tr('toolName')}</div>
          <Input value={allowTool} onChange={e => setAllowTool(e.target.value)} />
        </div>
        <div>
          <div style={{ marginBottom: 4 }}>{tr('paths')}</div>
          <Input.TextArea rows={3} value={allowPaths} onChange={e => setAllowPaths(e.target.value)}
            placeholder="/email, /contacts/0/email" />
        </div>
      </Modal>
    </div>
  );
};

export default DataMaskingPage;
