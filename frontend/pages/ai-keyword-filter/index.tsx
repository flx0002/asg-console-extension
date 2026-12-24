/* eslint-disable max-len */
import React, { useState, useEffect } from 'react';
import { Card, Switch, Input, InputNumber, Table, Tag, Button, message, Space, Modal, Popconfirm, Typography } from 'antd';
import { useRequest } from 'ahooks';
import { getGlobalPluginInstance, updateRoutePluginInstance } from '@/services';
import request from '@/services/request';
import { GlobalSwitchHint, RouteScopeCard, useRouteScope } from '../_route-scope';
// 审计事件入口已统一到「AI 内容安全 → 内容安全事件」（三权分立：配置与审计分离）
import { useTranslation } from 'react-i18next';
import yaml from 'js-yaml';

const PLUGIN_NAME = 'request-block';

// JSON body 中 \ 与 " 会被强制转义（\\ / \" / \uXXXX）；request-block 按原始字节匹配，
// 含这两个字符的 Body 屏蔽词其字面形态永远不会出现 → 配了也拦不住。仅用于 block_bodies。
// 不纳入控制字符：单行 Input 无法承载换行/回车，其余控制字符用户不可键入。
const JSON_BODY_ESCAPE_RE = /[\\"]/;

const LIST_KEYS = ['block_urls', 'block_headers', 'block_bodies'] as const;
type ListKey = typeof LIST_KEYS[number];

// The fallback auditor never reads the request body; it only copies this
// user-readable summary. encodeURIComponent keeps the header ASCII-safe.
const auditPut = (params: any, summary: string) => request.put(
  `/v1/global/plugin-instances/${PLUGIN_NAME}`,
  params,
  { headers: { 'X-Asg-Audit-Summary': encodeURIComponent(summary) } },
);

interface ListItem {
  key: string;
  value: string;
}

type Lists = Record<ListKey, ListItem[]>;

interface FormState {
  blocked_code: number;
  blocked_message: string;
  case_sensitive: boolean;
}

const emptyLists = (): Lists => ({ block_urls: [], block_headers: [], block_bodies: [] });

// request-block 默认区分大小写；页面按需求默认关闭（下发 false）。
const defaultFormState: FormState = {
  blocked_code: 403,
  blocked_message: '',
  case_sensitive: false,
};

const LIST_TITLE_KEY: Record<ListKey, string> = {
  block_urls: 'aiContentSec.requestBlock.blockUrls',
  block_headers: 'aiContentSec.requestBlock.blockHeaders',
  block_bodies: 'aiContentSec.requestBlock.blockBodies',
};

const LIST_HINT_KEY: Record<ListKey, string> = {
  block_urls: 'aiContentSec.requestBlock.hintUrls',
  block_headers: 'aiContentSec.requestBlock.hintHeaders',
  block_bodies: 'aiContentSec.requestBlock.hintBodies',
};

// 插件只认三个字符串数组；列表项即规则，存在即生效，停用请删除。
const parseConfig = (raw?: string): { lists: Lists; form: FormState } => {
  const lists = emptyLists();
  const form = { ...defaultFormState };
  if (!raw) return { lists, form };
  const cfg = yaml.load(raw) as any;
  if (!cfg || typeof cfg !== 'object') return { lists, form };
  LIST_KEYS.forEach((k) => {
    const values = Array.isArray(cfg[k]) ? cfg[k].filter((v: unknown) => typeof v === 'string' && v) : [];
    lists[k] = values.map((v: string, i: number) => ({ key: `${k}-${i}`, value: v }));
  });
  // 插件对 101–599 之外的值回落 403，页面按同一口径回显，避免显示值与实际处置不一致
  if (typeof cfg.blocked_code === 'number' && Number.isFinite(cfg.blocked_code)
      && cfg.blocked_code >= 101 && cfg.blocked_code <= 599) {
    form.blocked_code = cfg.blocked_code;
  }
  if (typeof cfg.blocked_message === 'string') form.blocked_message = cfg.blocked_message;
  if (typeof cfg.case_sensitive === 'boolean') form.case_sensitive = cfg.case_sensitive;
  return { lists, form };
};

const AiKeywordFilterPage: React.FC = () => {
  const { t } = useTranslation();
  const scope = useRouteScope(PLUGIN_NAME);
  const [enabled, setEnabled] = useState(false);
  const [pluginData, setPluginData] = useState<any>(null);

  const [lists, setLists] = useState<Lists>(emptyLists);
  const [listsSnapshot, setListsSnapshot] = useState<Lists>(emptyLists);
  const [form, setForm] = useState<FormState>({ ...defaultFormState });
  const [initialForm, setInitialForm] = useState<FormState>({ ...defaultFormState });

  const [modalKey, setModalKey] = useState<ListKey | null>(null);
  const [modalIndex, setModalIndex] = useState(-1);
  const [modalValue, setModalValue] = useState('');

  const { run: loadConfig, loading } = useRequest(
    () => getGlobalPluginInstance(PLUGIN_NAME),
    {
      manual: true,
      onSuccess: (res) => {
        setPluginData(res);
        setEnabled(res?.enabled ?? false);
        try {
          const { lists: parsedLists, form: parsedForm } = parseConfig(res?.rawConfigurations);
          setLists(parsedLists);
          setListsSnapshot(parsedLists);
          setForm(parsedForm);
          setInitialForm(parsedForm);
        } catch {
          // 存量 YAML 解析失败：明确提示。保留默认表单，用户若继续保存将覆盖存量配置（提示已给出）。
          message.error(t('aiContentSec.loadFailed'));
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
      await auditPut(params, t('auditAction.toggleRequestBlock', { state: checked ? t('auditAction.on') : t('auditAction.off') }));
      setPluginData(params);
      setEnabled(checked);
      message.success(t('aiContentSec.saveSuccess'));
    } catch {
      message.error(t('aiContentSec.saveFailed'));
    }
  };

  const buildRawConfig = () => {
    const config: Record<string, unknown> = {};
    LIST_KEYS.forEach((k) => {
      config[k] = lists[k].filter(it => it.value).map(it => it.value);
    });
    config.blocked_code = form.blocked_code;
    config.blocked_message = form.blocked_message;
    config.case_sensitive = form.case_sensitive;
    return yaml.dump(config);
  };

  const handleSave = async () => {
    try {
      const invalidBodies = lists.block_bodies
        .map(it => it.value)
        .filter(v => v && JSON_BODY_ESCAPE_RE.test(v));
      if (invalidBodies.length) {
        message.warning(t('aiContentSec.requestBlock.invalidEscapeChar', { word: invalidBodies.slice(0, 3).join('、') }));
        return;
      }
      const rawConfig = buildRawConfig();
      const params = { ...pluginData, enabled, rawConfigurations: rawConfig };
      delete params.configurations;
      await auditPut(params, t('auditAction.saveRequestBlock'));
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
      setListsSnapshot(Object.keys(lists).reduce((acc, k) => {
        const key = k as ListKey;
        acc[key] = lists[key].map(it => ({ ...it }));
        return acc;
      }, emptyLists()));
      message.success(t('aiContentSec.saveSuccess'));
    } catch {
      message.error(t('aiContentSec.saveFailed'));
    }
  };

  const handleReset = () => {
    setForm({ ...initialForm });
    setLists(Object.keys(listsSnapshot).reduce((acc, k) => {
      const key = k as ListKey;
      acc[key] = listsSnapshot[key].map(it => ({ ...it }));
      return acc;
    }, emptyLists()));
  };

  const updateField = <K extends keyof FormState>(key: K, value: FormState[K]) => {
    setForm((prev) => {
      const next = { ...prev };
      next[key] = value;
      return next;
    });
  };

  // --- 列表项 CRUD ---
  const openAdd = (k: ListKey) => {
    setModalKey(k);
    setModalIndex(-1);
    setModalValue('');
  };

  const openEdit = (k: ListKey, index: number) => {
    setModalKey(k);
    setModalIndex(index);
    setModalValue(lists[k][index].value);
  };

  const saveItem = () => {
    const key = modalKey;
    if (!key) return;
    const value = modalValue.trim();
    if (!value) {
      message.warning(t('aiContentSec.requestBlock.itemRequired'));
      return;
    }
    if (key === 'block_bodies' && JSON_BODY_ESCAPE_RE.test(value)) {
      message.warning(t('aiContentSec.requestBlock.invalidEscapeChar', { word: value }));
      return;
    }
    setLists((prev) => {
      const next = { ...prev };
      const arr = [...next[key]];
      if (modalIndex === -1) arr.push({ key: `${key}-${Date.now()}`, value });
      else arr[modalIndex] = { ...arr[modalIndex], value };
      next[key] = arr;
      return next;
    });
    setModalKey(null);
  };

  const deleteItem = (k: ListKey, index: number) => {
    setLists((prev) => {
      const next = { ...prev };
      next[k] = next[k].filter((_, i) => i !== index);
      return next;
    });
  };

  const makeColumns = (k: ListKey) => [
    {
      title: t('aiContentSec.requestBlock.item'),
      dataIndex: 'value',
      key: 'value',
      render: (value: string) => <Tag>{value}</Tag>,
    },
    {
      title: t('aiContentSec.requestBlock.operation'),
      key: 'operation',
      width: 160,
      render: (_: any, __: ListItem, index: number) => (
        <Space>
          <a onClick={() => openEdit(k, index)}>{t('aiContentSec.requestBlock.edit')}</a>
          <Popconfirm
            title={t('aiContentSec.requestBlock.deleteConfirm')}
            onConfirm={() => deleteItem(k, index)}
            cancelText={t('aiContentSec.cancel')}
          >
            <a style={{ color: '#ff4d4f' }}>{t('aiContentSec.requestBlock.delete')}</a>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div style={{ padding: '0 0 24px' }}>
      {/* Zone 1: 功能状态 */}
      <Card
        title={t('aiContentSec.requestBlock.functionStatus')}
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

      {/* Zone 2: 作用路由（复用现有组件，不重写） */}
      <RouteScopeCard scope={scope} getRawConfig={buildRawConfig} />

      {/* Zone 3: 匹配规则（三项屏蔽列表，沿用现有表格风格） */}
      <Card title={t('aiContentSec.requestBlock.matchRules')} style={{ marginBottom: 16 }}>
        {LIST_KEYS.map(k => (
          <Card
            key={k}
            type="inner"
            title={
              <span>
                {t(LIST_TITLE_KEY[k])}
                <code style={{ marginLeft: 8, fontSize: 12, color: '#8c8c8c' }}>{k}</code>
              </span>
            }
            extra={<Button type="primary" size="small" onClick={() => openAdd(k)}>{t('aiContentSec.requestBlock.add')}</Button>}
            style={{ marginBottom: 12 }}
          >
            <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12, marginBottom: 8 }}>
              {t(LIST_HINT_KEY[k])}
            </Typography.Text>
            <Table
              dataSource={lists[k]}
              columns={makeColumns(k)}
              rowKey="key"
              pagination={false}
              size="small"
              tableLayout="fixed"
              locale={{ emptyText: t('aiContentSec.requestBlock.empty') }}
            />
          </Card>
        ))}
      </Card>

      {/* Zone 4: 屏蔽处置 */}
      <Card title={t('aiContentSec.requestBlock.disposal')} style={{ marginBottom: 16 }}>
        <div style={{ maxWidth: 600 }}>
          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 6, fontWeight: 500 }}>{t('aiContentSec.requestBlock.blockedCode')}</div>
            <InputNumber
              value={form.blocked_code}
              onChange={v => updateField('blocked_code', v ?? defaultFormState.blocked_code)}
              min={101}
              max={599}
              style={{ width: '100%' }}
            />
            <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12, marginTop: 4 }}>
              {t('aiContentSec.requestBlock.blockedCodeHint')}
            </Typography.Text>
          </div>
          <div style={{ marginBottom: 16 }}>
            <div style={{ marginBottom: 6, fontWeight: 500 }}>{t('aiContentSec.requestBlock.blockedMessage')}</div>
            <Input
              value={form.blocked_message}
              onChange={e => updateField('blocked_message', e.target.value)}
              placeholder={t('aiContentSec.requestBlock.blockedMessagePlaceholder')}
            />
          </div>
        </div>
      </Card>

      {/* Zone 5: 匹配选项 */}
      <Card title={t('aiContentSec.requestBlock.matchOptions')} style={{ marginBottom: 16 }}>
        <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', gap: 8 }}>
          <span style={{ fontWeight: 500 }}>{t('aiContentSec.requestBlock.caseSensitive')}</span>
          <Switch
            checked={form.case_sensitive}
            onChange={v => updateField('case_sensitive', v)}
            checkedChildren={t('aiContentSec.on')}
            unCheckedChildren={t('aiContentSec.off')}
          />
        </div>
        <Typography.Text type="secondary" style={{ display: 'block', fontSize: 12 }}>
          {t('aiContentSec.requestBlock.caseSensitiveHint')}
        </Typography.Text>
      </Card>

      {/* Zone 6: 保存动作（整页配置作用于所有卡片，置于全部内容卡之后） */}
      <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
        <Button type="primary" onClick={handleSave}>{t('aiContentSec.saveConfig')}</Button>
        <Button onClick={handleReset}>{t('aiContentSec.resetConfig')}</Button>
      </div>

      {/* Modal for Add/Edit list item */}
      <Modal
        open={modalKey !== null}
        title={modalIndex === -1 ? t('aiContentSec.requestBlock.add') : t('aiContentSec.requestBlock.edit')}
        onOk={saveItem}
        onCancel={() => setModalKey(null)}
        okText={t('aiContentSec.saveConfig')}
        cancelText={t('aiContentSec.cancel')}
      >
        <div>
          <div style={{ marginBottom: 6, fontWeight: 500 }}>{t('aiContentSec.requestBlock.item')}</div>
          <Input
            value={modalValue}
            onChange={e => setModalValue(e.target.value)}
            onPressEnter={saveItem}
            placeholder={t('aiContentSec.requestBlock.itemPlaceholder')}
          />
        </div>
      </Modal>
    </div>
  );
};

export default AiKeywordFilterPage;
