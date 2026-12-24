/* eslint-disable max-len, no-nested-ternary */
/**
 * 安全事件 · 统一审计视图（供两个菜单项复用：AI 安全事件 / 基础安全事件）
 *
 * 设计原则：
 *  - 一份视图两条路由：同一张 MySQL 查询（audit-chain-service.getSecurityEvents，直查
 *    agent_audit_log 的 security_event 记录），按「业务场景归组」在前端切成两页，后端零改动。
 *  - 分组：AI 安全 = 提示注入 / 内容合规 / PII 泄露 / 数据脱敏；基础安全 = WAF 攻击 / 请求拦截。
 *    未登记的事件类型（业务场景解析不出来）一律留在 AI 安全页，宁可多显示也不静默丢事件。
 *  - 筛选维度：按业务而非插件；业务下拉只列出本页所属的场景。
 *  - 展示：表格里"业务场景"列显示中文 Tag，与筛选项一致；不再暴露英文插件名（运维视角在"详情"里保留）
 *  - 排序：时间列显式声明 sortDirections，并在 useMemo 里做一次默认倒序（避免 antd 排序图标视觉被 scroll 遮挡导致看似"点了不排序"）
 */
import React, { useState, useEffect, useMemo, useCallback } from 'react';
import {
  Card, Table, Tag, Button, Space, Select, DatePicker, Input, Row, Col, Statistic, Segmented,
  Tooltip, message, Typography, Popconfirm, Drawer, Descriptions,
} from 'antd';
import {
  ReloadOutlined, DownloadOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useRequest } from 'ahooks';
import { useTranslation } from 'react-i18next';
import moment from 'moment';
import { getSecurityEvents } from '@/services/audit-chain-service';
import { formatEventTime, formatRuleName, normalizeDisposition, redactContent, renderEventDetail, fieldText, fieldColor } from '@/components/audit-event-format';

const { RangePicker } = DatePicker;

type RangeKey = 'today' | 'week' | 'month' | 'custom';
const RANGE_DAYS: Record<Exclude<RangeKey, 'custom'>, number> = { today: 1, week: 7, month: 30 };

// 与影子AI 事件页同一套窗口算法：起点对齐浏览器本地零点，终点 = now（滚动窗口）。
const rangeWindow = (key: Exclude<RangeKey, 'custom'>): { startTime: number; endTime: number } => {
  const endTime = Date.now();
  const start = new Date();
  start.setHours(0, 0, 0, 0);
  start.setDate(start.getDate() - (RANGE_DAYS[key] - 1));
  return { startTime: start.getTime(), endTime };
};
const startOfDay = (ms: number): number => new Date(ms).setHours(0, 0, 0, 0);
const endOfDay = (ms: number): number => new Date(ms).setHours(23, 59, 59, 999);

export type SecurityEventsScope = 'ai' | 'basic';

/**
 * 业务场景登记表，scope 决定事件归哪一页：
 *   AI 安全：提示注入 / 内容合规 / PII 泄露 / 数据脱敏
 *   基础安全：WAF 攻击 / 请求拦截（request-block 插件）
 * 未登记的业务（agent-shadow 等历史记录）默认落 AI 安全页，宁可多显示也不静默丢事件。
 */
const BUSINESS_META: Record<string, { labelKey: string; color: string; scope: SecurityEventsScope }> = {
  'prompt-injection': { labelKey: 'securityEvents.business.promptInjection', color: 'magenta', scope: 'ai' },
  'content-compliance': { labelKey: 'securityEvents.business.contentCompliance', color: 'red', scope: 'ai' },
  'pii-leak': { labelKey: 'securityEvents.business.piiLeak', color: 'geekblue', scope: 'ai' },
  'data-masking': { labelKey: 'securityEvents.business.dataMasking', color: 'purple', scope: 'ai' },
  'waf-attack': { labelKey: 'securityEvents.business.wafAttack', color: 'volcano', scope: 'basic' },
  'keyword-filter': { labelKey: 'securityEvents.business.keywordFilter', color: 'orange', scope: 'basic' },
};

/** 事件类型 → 业务场景 + 归属插件（保留 plugin 供详情面板/CSV 导出使用） */
const EVENT_TYPE_META: Record<string, { business: string; plugin: string }> = {
  prompt_injection: { business: 'prompt-injection', plugin: 'ai-prompt-guard' },
  prompt_deny: { business: 'prompt-injection', plugin: 'ai-prompt-guard' },
  keyword_filter: { business: 'keyword-filter', plugin: 'request-block' },
  keyword_block: { business: 'keyword-filter', plugin: 'request-block' },
  compliance_hit: { business: 'content-compliance', plugin: 'ai-prompt-guard' },
  compliance_advisory: { business: 'content-compliance', plugin: 'ai-prompt-guard' },
  // 数据面 ai-prompt-guard 对附录 A.1-A.4 命中实际写入的 type（见 main.go eventFor），
  // 缺失该映射会让合规事件落到 unknown 业务场景/归属插件。
  content_violation: { business: 'content-compliance', plugin: 'ai-prompt-guard' },
  // 数据脱敏插件（asg-data-masking）写入 asg_data_masking_event，type 固定 data_masking_leak。
  // 缺这条映射时事件会落到 unknown 业务场景/归属插件（用户实测反馈的正是这个）。
  data_masking_leak: { business: 'data-masking', plugin: 'asg-data-masking' },
  waf_block: { business: 'waf-attack', plugin: 'waf' },
  waf_detect: { business: 'waf-attack', plugin: 'waf' },
  pii_hit: { business: 'pii-leak', plugin: 'ai-pii-guard' },
  pii_masked: { business: 'pii-leak', plugin: 'ai-pii-guard' },
  pii_leak: { business: 'pii-leak', plugin: 'ai-pii-guard' },
  secret_exfil: { business: 'pii-leak', plugin: 'ai-pii-guard' },
  code_exfil: { business: 'pii-leak', plugin: 'ai-pii-guard' },
  shadow_ai: { business: 'agent-shadow', plugin: 'ai-agent-guard' },
  agent_anomaly: { business: 'agent-shadow', plugin: 'ai-agent-guard' },
};

/** 业务下拉只列本页所属场景；标签跟界面语言走（原来是写死中文）。 */
const businessOptions = (scope: SecurityEventsScope, t: (key: string) => string) => [
  { value: 'all', label: t('securityEvents.filter.allBusiness') },
  ...Object.entries(BUSINESS_META)
    .filter(([, meta]) => meta.scope === scope)
    .map(([key, meta]) => ({ value: key, label: t(meta.labelKey) })),
];

/** 该业务是否属于本页；未登记业务归 AI 安全页。 */
const inScope = (business: string, scope: SecurityEventsScope) =>
  (BUSINESS_META[business]?.scope ?? 'ai') === scope;

const directionFilters = (t: (key: string) => string) => [
  { value: 'all', label: t('securityEvents.filter.allDirection') },
  { value: 'request', label: t('securityEvents.filter.request') },
  { value: 'response', label: t('securityEvents.filter.response') },
];

const actionFilters = (t: (key: string) => string) => [
  { value: 'all', label: t('securityEvents.filter.allAction') },
  { value: 'blocked', label: t('securityEvents.filter.blocked') },
  { value: 'alerted', label: t('securityEvents.filter.alerted') },
  { value: 'passed', label: t('securityEvents.filter.passed') },
];

interface EventRow {
  key: string;
  tsMs: number;
  time: string;
  sessionId: string;
  business: string;             // 业务场景 key
  plugin: string;               // 归属插件（详情/导出用）
  eventType: string;
  direction: 'request' | 'response' | '-';
  rule: string;
  severity: string;
  score: string;
  snippet: string;
  sourceIp: string;
  action: 'blocked' | 'alerted' | 'passed';
  detail: any;
}

const SecurityEventsView: React.FC<{ scope: SecurityEventsScope }> = ({ scope }) => {
  const { t, i18n } = useTranslation();
  const zh = (i18n.language || 'zh').startsWith('zh');
  const businessFilterOptions = useMemo(() => businessOptions(scope, t), [scope, t]);

  const [businessFilter, setBusinessFilter] = useState<string>('all');
  const [directionFilter, setDirectionFilter] = useState<string>('all');
  const [actionFilter, setActionFilter] = useState<string>('all');
  const [rangeKey, setRangeKey] = useState<RangeKey>('today');
  const [customRange, setCustomRange] = useState<[number, number] | null>(null);
  // 已确定的查询窗口：今天/本周/本月是滚动窗口（终点=now），自定义区间是固定值。
  // 刚切到「自定义」还没确定日期时保持上一个窗口不动。
  const [appliedWindow, setAppliedWindow] = useState<{ key: RangeKey; startTime: number; endTime: number }>(
    () => ({ key: 'today', ...rangeWindow('today') }),
  );
  const [keyword, setKeyword] = useState<string>('');
  const [sortOrder, setSortOrder] = useState<'ascend' | 'descend'>('descend');
  const [drawer, setDrawer] = useState<{ open: boolean; row: EventRow | null }>({ open: false, row: null });

  const [rows, setRows] = useState<EventRow[]>([]);

  const { run: loadEvents, loading } = useRequest(
    async () => {
      // 直查 MySQL：不再依赖 Redis 会话列表（该列表最多 1000 条，新会话占满后
      // 旧事件会被挤出，导致「最近一周 / 一个月」查不到内容）。一次取最近 90 天，
      // 覆盖内置窗口与常见的自定义范围；页面内仍按所选窗口二次过滤。
      // 已知上限：单次最多 2000 条（按时间倒序），超出时更早的事件不在此页展示。
      const res: any = await getSecurityEvents({
        startMs: Date.now() - 90 * 24 * 3600 * 1000,
        endMs: Date.now(),
        pageSize: 2000,
      });
      const records = res?.list || res?.data?.list || [];
      if (!Array.isArray(records) || records.length === 0) return [] as EventRow[];
      const out: EventRow[] = [];
      records.forEach((r: any, rIdx: number) => {
        const events = r.events || [];
        // 时间统一走共用入口：后端已输出数值 timestamp_ms + 带偏移的 display_time，
        // 兼容历史 UTC ISO 串；排序/筛选只用 tsMs，显示只用 time。
        const { tsMs, time } = formatEventTime(r);
        const sid = r.sessionId || r.session_id || '-';
        const rid = r.event_id || r.id || `${sid}-${rIdx}`;
        // 记录级方向兑底（事件未带 direction 时）：旧数据用 step_type。
        const recDir: EventRow['direction'] = r.step_type === 'user_input' ? 'request'
          : r.step_type === 'assistant_output' ? 'response' : '-';
        const disposition = normalizeDisposition(r);
        const action: EventRow['action'] = disposition === 'blocked' ? 'blocked'
          : disposition === 'passed' ? 'passed' : 'alerted';
        events.forEach((e: any, eIdx: number) => {
          const meta = EVENT_TYPE_META[e.type] || { business: 'unknown', plugin: 'unknown' };
          // 方向：优先取后端事件级 direction=request|response（围栏插件按命中阶段写入），
          // 回退记录级 step_type，仍无则“-”。
          const dir: EventRow['direction'] = (e.direction === 'request' || e.direction === 'response')
            ? e.direction : recDir;
          out.push({
            key: `${rid}-${eIdx}`,
            tsMs,
            time,
            sessionId: sid,
            business: meta.business,
            plugin: meta.plugin,
            eventType: e.type || '-',
            direction: dir,
            rule: e.rule_name || e.rule_group || e.rule || e.rule_id || e.name || '-',
            severity: e.severity != null ? String(e.severity) : '-',
            score: e.score != null ? String(e.score) : '-',
            snippet: redactContent(e.hit_content || e.detail || e.snippet),
            sourceIp: r.source_ip || '-',
            action,
            detail: { event: e, record: r },
          });
        });
      });
      return out;
    },
    {
      manual: true,
      onSuccess: (list) => setRows(list || []),
      onError: () => message.error(t('securityEvents.loadFailed')),
    },
  );

  useEffect(() => { loadEvents(); }, []);

  const currentWindow = useCallback((): { startTime: number; endTime: number } => {
    if (appliedWindow.key === 'custom') {
      return { startTime: appliedWindow.startTime, endTime: appliedWindow.endTime };
    }
    return rangeWindow(appliedWindow.key);
  }, [appliedWindow]);

  const switchTo = useCallback((key: Exclude<RangeKey, 'custom'>) => {
    setRangeKey(key);
    setAppliedWindow({ key, ...rangeWindow(key) });
  }, []);

  // 每次渲染现算（滚动窗口），与影子AI 事件页一致
  const rangeSummary = `${moment(currentWindow().startTime).format('YYYY-MM-DD HH:mm')} ~ ${moment(currentWindow().endTime).format('YYYY-MM-DD HH:mm')}`;

  const filteredSorted = useMemo(() => {
    const kw = keyword.toLowerCase();
    const win = currentWindow();
    const list = rows.filter((r) => {
      if (!inScope(r.business, scope)) return false;
      if (businessFilter !== 'all' && r.business !== businessFilter) return false;
      if (directionFilter !== 'all' && r.direction !== directionFilter) return false;
      if (actionFilter !== 'all' && r.action !== actionFilter) return false;
      if (r.tsMs < win.startTime || r.tsMs > win.endTime) return false;
      if (kw) {
        const hit = [r.sessionId, r.eventType, r.rule, r.snippet, r.sourceIp]
          .some((v) => String(v).toLowerCase().includes(kw));
        if (!hit) return false;
      }
      return true;
    });
    list.sort((a, b) => (sortOrder === 'descend' ? b.tsMs - a.tsMs : a.tsMs - b.tsMs));
    return list;
  }, [rows, scope, businessFilter, directionFilter, actionFilter, currentWindow, keyword, sortOrder]);

  const kpi = useMemo(() => {
    let blocked = 0; let alerted = 0; let passed = 0; let inbound = 0; let outbound = 0;
    filteredSorted.forEach((r) => {
      if (r.action === 'blocked') blocked += 1;
      else if (r.action === 'alerted') alerted += 1;
      else passed += 1;
      // 请求/响应命中只统计真实带方向的事件；旧代码把 inbound 以外全归 outbound，
      // 导致无方向（“-”）事件被误计为“响应方向命中”。
      if (r.direction === 'request') inbound += 1;
      else if (r.direction === 'response') outbound += 1;
    });
    return {
      total: filteredSorted.length,
      blocked, alerted, passed, inbound, outbound,
    };
  }, [filteredSorted]);

  const handleExport = useCallback(() => {
    if (!filteredSorted.length) {
      message.warning(t('securityEvents.noData'));
      return;
    }
    const header = ['time', 'business', 'plugin', 'eventType', 'direction', 'rule', 'action', 'sourceIp', 'sessionId', 'snippet', 'severity', 'score'];
    const lines = [header.join(',')];
    filteredSorted.forEach((r) => {
      const bizLabel = BUSINESS_META[r.business] ? t(BUSINESS_META[r.business].labelKey) : r.business;
      const cells = [r.time, bizLabel, r.plugin, r.eventType, fieldText('direction', r.direction, zh), r.rule, fieldText('action', r.action, zh), r.sourceIp, r.sessionId, r.snippet, fieldText('severity', r.severity, zh), r.score]
        .map((c) => `"${String(c).replace(/"/g, '""')}"`);
      lines.push(cells.join(','));
    });
    const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `asg-${scope}-security-events-${new Date().toISOString().slice(0, 10)}.csv`;
    a.click();
    URL.revokeObjectURL(url);
    message.success(t('securityEvents.exportSuccess'));
  }, [filteredSorted, t, zh, scope]);

  const columns = [
    {
      title: t('securityEvents.col.time'),
      dataIndex: 'time',
      key: 'time',
      width: 180,
      sorter: (a: EventRow, b: EventRow) => a.tsMs - b.tsMs,
      sortDirections: ['descend', 'ascend'] as any,
      sortOrder,
    },
    {
      title: t('securityEvents.col.business'),
      dataIndex: 'business',
      key: 'business',
      width: 140,
      render: (v: string) => {
        const meta = BUSINESS_META[v];
        if (!meta) return <Tag>{v}</Tag>;
        return <Tag color={meta.color}>{t(meta.labelKey)}</Tag>;
      },
    },
    {
      title: t('securityEvents.col.eventType'),
      dataIndex: 'eventType',
      key: 'eventType',
      width: 150,
      render: (v: string) => <Typography.Text code>{v}</Typography.Text>,
    },
    {
      title: t('securityEvents.col.direction'),
      dataIndex: 'direction',
      key: 'direction',
      width: 110,
      render: (v: string) => (v === '-'
        ? <Tag>-</Tag>
        : <Tag color={fieldColor('direction', v)}>{fieldText('direction', v, zh)}</Tag>),
    },
    {
      title: t('securityEvents.col.rule'),
      dataIndex: 'rule',
      key: 'rule',
      width: 200,
      ellipsis: true,
      render: (v: string) => formatRuleName(v, t),
    },
    {
      title: t('securityEvents.col.snippet'),
      dataIndex: 'snippet',
      key: 'snippet',
      ellipsis: true,
      render: (v: string, r: EventRow) => {
        const ev = r.detail?.event || {};
        const text = !zh && ev.detail_code === 'request_block.content_blocked'
          ? t('auditEvent.code.requestBlockContentBlocked')
          : v;
        return (<Tooltip title={text}><span>{text || '-'}</span></Tooltip>);
      },
    },
    {
      title: t('securityEvents.col.sourceIp'),
      dataIndex: 'sourceIp',
      key: 'sourceIp',
      width: 130,
    },
    {
      title: t('securityEvents.col.action'),
      dataIndex: 'action',
      key: 'action',
      width: 110,
      render: (v: string) => (v === '-'
        ? <Tag>-</Tag>
        : <Tag color={fieldColor('action', v)}>{fieldText('action', v, zh)}</Tag>),
    },
    {
      title: t('securityEvents.col.severity'),
      dataIndex: 'severity',
      key: 'severity',
      width: 90,
      render: (v: string) => (v === '-'
        ? <Tag>-</Tag>
        : <Tag color={fieldColor('severity', v)}>{fieldText('severity', v, zh)}</Tag>),
    },
    {
      title: t('securityEvents.col.confidence'),
      dataIndex: 'score',
      key: 'score',
      width: 90,
      render: (v: string) => <Typography.Text code>{v || '-'}</Typography.Text>,
    },
    {
      title: t('securityEvents.col.session'),
      dataIndex: 'sessionId',
      key: 'sessionId',
      width: 200,
      ellipsis: true,
      render: (v: string) => <Typography.Text copyable>{v}</Typography.Text>,
    },
    {
      title: t('securityEvents.col.detail'),
      key: 'detail',
      width: 80,
      fixed: 'right' as const,
      render: (_: any, r: EventRow) => (
        <Button type="link" size="small" onClick={() => setDrawer({ open: true, row: r })}>
          {t('securityEvents.view')}
        </Button>
      ),
    },
  ];

  return (
    <div style={{ padding: '0 0 24px' }}>
      {/* Zone 1: KPI 总览 */}
      <Card
        title={scope === 'ai'
          ? t('securityEvents.title')
          : t('securityEvents.titleBasic')}
        style={{ marginBottom: 16 }}
        extra={(
          <Space wrap>
            <Segmented
              value={rangeKey}
              onChange={(value) => {
                const key = value as RangeKey;
                if (key !== 'custom') {
                  switchTo(key);
                  return;
                }
                setRangeKey('custom');
                // 自定义：确定日期前保持上一个窗口；此前已确定过就继续按该区间
                if (customRange) {
                  setAppliedWindow({ key: 'custom', startTime: customRange[0], endTime: customRange[1] });
                }
              }}
              options={[
                { value: 'today', label: t('securityEvents.rangeToday') },
                { value: 'week', label: t('securityEvents.rangeWeek') },
                { value: 'month', label: t('securityEvents.rangeMonth') },
                { value: 'custom', label: t('securityEvents.rangeCustom') },
              ]}
            />
            {rangeKey === 'custom' ? (
              <RangePicker
                allowClear={false}
                style={{ width: 250 }}
                value={customRange ? ([moment(customRange[0]), moment(customRange[1])] as any) : null}
                disabledDate={(d: any) => !!d && startOfDay(d.valueOf()) > startOfDay(Date.now())}
                onChange={(v: any) => {
                  if (!v || !v[0] || !v[1]) return;
                  const start = startOfDay(v[0].valueOf());
                  const end = endOfDay(v[1].valueOf());
                  setCustomRange([start, end] as [number, number]);
                  setAppliedWindow({ key: 'custom', startTime: start, endTime: end });
                }}
              />
            ) : null}
            <Popconfirm
              title={t('securityEvents.refreshConfirm')}
              onConfirm={loadEvents}
              okText={t('securityEvents.confirm')}
              cancelText={t('securityEvents.cancel')}
            >
              <Button icon={<ReloadOutlined />} loading={loading}>
                {t('securityEvents.refresh')}
              </Button>
            </Popconfirm>
            <Button icon={<DownloadOutlined />} onClick={handleExport}>
              {t('securityEvents.export')}
            </Button>
          </Space>
        )}
      >
        <Row gutter={16}>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.total')} value={kpi.total} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.blocked')} value={kpi.blocked} valueStyle={{ color: '#cf1322' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.alerted')} value={kpi.alerted} valueStyle={{ color: '#fa8c16' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.passed')} value={kpi.passed} valueStyle={{ color: '#389e0d' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.inbound')} value={kpi.inbound} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('securityEvents.kpi.outbound')} value={kpi.outbound} /></Card></Col>
        </Row>
        <div style={{ marginTop: 12 }}>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('securityEvents.rangeWindowHint', { range: rangeSummary,
            })}
          </Typography.Text>
        </div>
      </Card>

      {/* Zone 2: 筛选面板 */}
      <Card style={{ marginBottom: 16 }}>
        <Space wrap size="middle">
          <Select
            value={businessFilter}
            onChange={setBusinessFilter}
            style={{ width: 200 }}
            options={businessFilterOptions}
          />
          <Select
            value={directionFilter}
            onChange={setDirectionFilter}
            style={{ width: 160 }}
            options={directionFilters(t)}
          />
          <Select
            value={actionFilter}
            onChange={setActionFilter}
            style={{ width: 140 }}
            options={actionFilters(t)}
          />
          <Input
            placeholder={t('securityEvents.search')}
            prefix={<SearchOutlined />}
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            allowClear
            style={{ width: 280 }}
          />
          <Button
            onClick={() => {
              setBusinessFilter('all');
              setDirectionFilter('all');
              setActionFilter('all');
              switchTo('today');
              setCustomRange(null);
              setKeyword('');
              setSortOrder('descend');
            }}
          >
            {t('securityEvents.clearFilters')}
          </Button>
        </Space>
      </Card>

      {/* Zone 3: 事件表 · 分页 · 排序 */}
      <Card>
        <Table
          rowKey="key"
          dataSource={filteredSorted}
          columns={columns as any}
          loading={loading}
          size="small"
          scroll={{ x: 1500 }}
          onChange={(_p: any, _f: any, sorter: any) => {
            if (sorter && sorter.field === 'time' && sorter.order) {
              setSortOrder(sorter.order);
            } else if (sorter && sorter.field === 'time' && !sorter.order) {
              setSortOrder('descend');
            }
          }}
          pagination={{
            defaultPageSize: 20,
            showSizeChanger: true,
            pageSizeOptions: ['20', '50', '100', '200'],
            showQuickJumper: true,
            showTotal: (total, range2) =>
              `${t('securityEvents.total')} ${total} ${t('securityEvents.records')} · ${t(
                'securityEvents.current',
              )} ${range2[0]}-${range2[1]} ${t('securityEvents.range')}`,
          }}
          locale={{ emptyText: t('securityEvents.noData') }}
        />
      </Card>

      {/* 详情抽屉：完整事件对象 + 归属插件（英文原值，运维回溯用） */}
      <Drawer
        open={drawer.open}
        title={t('securityEvents.detailTitle')}
        width={600}
        onClose={() => setDrawer({ open: false, row: null })}
      >
        {drawer.row && (
          <Descriptions bordered size="small" column={1}>
            <Descriptions.Item label={t('securityEvents.col.time')}>{drawer.row.time}</Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.business')}>
              <Tag color={BUSINESS_META[drawer.row.business]?.color}>
                {BUSINESS_META[drawer.row.business] ? t(BUSINESS_META[drawer.row.business].labelKey) : drawer.row.business}
              </Tag>
            </Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.plugin')}>
              <Typography.Text code>{drawer.row.plugin}</Typography.Text>
            </Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.eventType')}>
              <Typography.Text code>{drawer.row.eventType}</Typography.Text>
            </Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.direction')}>{fieldText('direction', drawer.row.direction, zh)}</Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.rule')}>{drawer.row.rule}</Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.action')}>{fieldText('action', drawer.row.action, zh)}</Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.sourceIp')}>{drawer.row.sourceIp}</Descriptions.Item>
            <Descriptions.Item label={t('securityEvents.col.session')}>
              <Typography.Text copyable>{drawer.row.sessionId}</Typography.Text>
            </Descriptions.Item>
          </Descriptions>
        )}
        {/* 命中原文、判断原因、规则名、匹配方式、检测模式与记录级请求正文 */}
        {drawer.row && drawer.row.detail && renderEventDetail(drawer.row.detail.record, drawer.row.detail.event, zh)}
      </Drawer>
    </div>
  );
};

export default SecurityEventsView;
