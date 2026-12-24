/* eslint-disable max-len, no-nested-ternary */
/**
 * AI 内容安全事件 · 独立审计页
 *
 * 设计原则（三权分立）：
 *  - 配置页只配置：ai-prompt-guard / ai-security-guard / ai-waf / ai-pii-guard / ai-keyword-filter
 *    五页均已移除"最近检测日志"区块。
 *  - 审计页只审计：本页统一聚合五类插件产生的 security_event，支持 KPI/筛选/排序/分页/导出。
 *  - 数据源：audit-chain-service.getAuditSessions + getAuditLogs(recordType='security_event')。
 */
import React, { useState, useEffect, useMemo, useCallback } from 'react';
import {
  Card, Table, Tag, Button, Space, Select, DatePicker, Input, Row, Col, Statistic,
  Tooltip, message, Typography, Popconfirm,
} from 'antd';
import {
  ReloadOutlined, DownloadOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useRequest } from 'ahooks';
import { useTranslation } from 'react-i18next';
import { getAuditSessions, getAuditLogs } from '@/services/audit-chain-service';
import { formatEventTime, formatRuleName, normalizeDisposition } from '@/components/audit-event-format';

const { RangePicker } = DatePicker;

// 事件来源插件（与配置页一一对应）+ 事件类型登记
const EVENT_TYPE_META: Record<string, { plugin: string; color: string }> = {
  prompt_injection: { plugin: 'ai-prompt-guard', color: 'magenta' },
  prompt_deny: { plugin: 'ai-prompt-guard', color: 'magenta' },
  keyword_filter: { plugin: 'request-block', color: 'orange' },
  keyword_block: { plugin: 'request-block', color: 'orange' },
  compliance_hit: { plugin: 'ai-prompt-guard', color: 'red' },
  compliance_advisory: { plugin: 'ai-prompt-guard', color: 'gold' },
  waf_block: { plugin: 'waf', color: 'volcano' },
  waf_detect: { plugin: 'waf', color: 'volcano' },
  pii_hit: { plugin: 'ai-pii-guard', color: 'geekblue' },
  pii_masked: { plugin: 'ai-pii-guard', color: 'geekblue' },
  shadow_ai: { plugin: 'ai-agent-guard', color: 'purple' },
};

const pluginFilters = (t: (key: string) => string) => [
  { value: 'all', label: t('aiContentSec.events.filter.allPlugins') },
  { value: 'ai-prompt-guard', label: t('aiContentSec.events.filter.promptGuard') },
  { value: 'request-block', label: t('aiContentSec.events.filter.keyword') },
  { value: 'waf', label: 'AI WAF' },
  { value: 'ai-pii-guard', label: t('aiContentSec.events.filter.pii') },
  { value: 'ai-agent-guard', label: t('aiContentSec.events.filter.shadowAi') },
];

const directionFilters = (t: (key: string) => string) => [
  { value: 'all', label: t('aiContentSec.events.filter.allDirection') },
  { value: 'request', label: t('aiContentSec.events.filter.request') },
  { value: 'response', label: t('aiContentSec.events.filter.response') },
];

const actionFilters = (t: (key: string) => string) => [
  { value: 'all', label: t('aiContentSec.events.filter.allAction') },
  { value: 'blocked', label: t('aiContentSec.events.filter.blocked') },
  { value: 'alerted', label: t('aiContentSec.events.filter.alerted') },
  { value: 'passed', label: t('aiContentSec.events.filter.passed') },
];

interface EventRow {
  key: string;
  tsMs: number;                // 原始时间戳，用于排序
  time: string;                // 展示时间
  sessionId: string;
  plugin: string;              // 归属插件（用于筛选）
  eventType: string;           // 事件类型（原样保留）
  direction: 'request' | 'response' | '-';
  rule: string;                // 命中规则名或 id
  snippet: string;             // 命中内容摘要
  sourceIp: string;
  action: 'blocked' | 'alerted' | 'passed';
  detail: any;                 // 原始事件对象，用于详情弹窗
}

const AiContentSecurityEventsPage: React.FC = () => {
  const { t, i18n } = useTranslation();
  const zh = (i18n.language || 'zh').startsWith('zh');

  // 筛选态
  const [pluginFilter, setPluginFilter] = useState<string>('all');
  const [directionFilter, setDirectionFilter] = useState<string>('all');
  const [actionFilter, setActionFilter] = useState<string>('all');
  const [range, setRange] = useState<[any, any] | null>(null);
  const [keyword, setKeyword] = useState<string>('');

  // 全量数据（前端过滤+排序+分页，避免多次回源；数据量大时改后端分页）
  const [rows, setRows] = useState<EventRow[]>([]);

  const { run: loadEvents, loading } = useRequest(
    async () => {
      const sessionsRes: any = await getAuditSessions();
      const sessions = sessionsRes?.list || sessionsRes?.data?.list || sessionsRes || [];
      if (!Array.isArray(sessions) || sessions.length === 0) return [] as EventRow[];
      const validSessions = sessions.filter(
        (s: any) => s?.sessionId && /^[a-zA-Z0-9_-]{1,128}$/.test(s.sessionId),
      );
      const results = await Promise.all(
        validSessions.map((s: any) =>
          getAuditLogs({
            sessionId: s.sessionId,
            recordType: 'security_event',
            pageSize: 100,
          }).catch(() => null)),
      );
      const out: EventRow[] = [];
      results.forEach((res: any, sIdx: number) => {
        if (!res) return;
        const records = res?.list || res?.data?.list || [];
        const sid = validSessions[sIdx]?.sessionId || '-';
        records.forEach((r: any, rIdx: number) => {
          const events = r.events || [];
          const { tsMs, time } = formatEventTime(r);
          const rid = r.event_id || r.id || `${sid}-${rIdx}`;
          const direction: EventRow['direction'] = r.step_type === 'user_input' ? 'request'
            : r.step_type === 'assistant_output' ? 'response' : '-';
          const disposition = normalizeDisposition(r);
          const action: EventRow['action'] = disposition === 'blocked' ? 'blocked'
            : disposition === 'passed' ? 'passed' : 'alerted';
          events.forEach((e: any, eIdx: number) => {
            const meta = EVENT_TYPE_META[e.type] || { plugin: 'unknown', color: 'default' };
            out.push({
              key: `${rid}-${eIdx}`,
              tsMs,
              time,
              sessionId: sid,
              plugin: meta.plugin,
              eventType: e.type || '-',
              direction,
              rule: e.rule_name || e.rule_group || e.rule || e.rule_id || e.name || '-',
              snippet: (e.hit_content || e.detail || e.snippet || '').toString(),
              sourceIp: r.source_ip || '-',
              action,
              detail: e,
            });
          });
        });
      });
      return out;
    },
    {
      manual: true,
      onSuccess: (list) => setRows(list || []),
      onError: () => message.error(t('aiContentSec.loadFailed')),
    },
  );

  useEffect(() => { loadEvents(); }, []);

  // 派生：过滤后集合（用于 KPI 与表）
  const filtered = useMemo(() => {
    return rows.filter((r) => {
      if (pluginFilter !== 'all' && r.plugin !== pluginFilter) return false;
      if (directionFilter !== 'all' && r.direction !== directionFilter) return false;
      if (actionFilter !== 'all' && r.action !== actionFilter) return false;
      if (range && range[0] && range[1]) {
        const start = range[0].valueOf();
        const end = range[1].valueOf();
        if (r.tsMs < start || r.tsMs > end) return false;
      }
      if (keyword) {
        const kw = keyword.toLowerCase();
        const hit = [r.sessionId, r.eventType, r.rule, r.snippet, r.sourceIp]
          .some((v) => String(v).toLowerCase().includes(kw));
        if (!hit) return false;
      }
      return true;
    });
  }, [rows, pluginFilter, directionFilter, actionFilter, range, keyword]);

  const kpi = useMemo(() => {
    let blocked = 0;
    let alerted = 0;
    let passed = 0;
    let inbound = 0;
    filtered.forEach((r) => {
      if (r.action === 'blocked') blocked += 1;
      else if (r.action === 'alerted') alerted += 1;
      else passed += 1;
      if (r.direction === 'request') inbound += 1;
    });
    return {
      total: filtered.length,
      blocked,
      alerted,
      passed,
      inbound,
      outbound: filtered.length - inbound,
    };
  }, [filtered]);

  const handleExport = useCallback(() => {
    if (!filtered.length) {
      message.warning(t('aiContentSec.noLogData'));
      return;
    }
    const header = ['time', 'sessionId', 'plugin', 'eventType', 'direction', 'rule', 'action', 'sourceIp', 'snippet'];
    const lines = [header.join(',')];
    filtered.forEach((r) => {
      const cells = [r.time, r.sessionId, r.plugin, r.eventType, r.direction, r.rule, r.action, r.sourceIp, r.snippet]
        .map((c) => `"${String(c).replace(/"/g, '""')}"`);
      lines.push(cells.join(','));
    });
    const blob = new Blob(['\uFEFF' + lines.join('\n')], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `asg-content-security-events-${new Date().toISOString().slice(0, 10)}.csv`;
    a.click();
    URL.revokeObjectURL(url);
    message.success(t('aiContentSec.exportSuccess'));
  }, [filtered, t]);

  const columns = [
    {
      title: t('aiContentSec.events.col.time'),
      dataIndex: 'time',
      key: 'time',
      width: 180,
      defaultSortOrder: 'descend' as const,
      sorter: (a: EventRow, b: EventRow) => a.tsMs - b.tsMs,
    },
    {
      title: t('aiContentSec.events.col.plugin'),
      dataIndex: 'plugin',
      key: 'plugin',
      width: 160,
      render: (v: string, r: EventRow) => {
        const color = EVENT_TYPE_META[r.eventType]?.color || 'default';
        return <Tag color={color}>{v}</Tag>;
      },
    },
    {
      title: t('aiContentSec.events.col.eventType'),
      dataIndex: 'eventType',
      key: 'eventType',
      width: 150,
      render: (v: string) => <Typography.Text code>{v}</Typography.Text>,
    },
    {
      title: t('aiContentSec.events.col.direction'),
      dataIndex: 'direction',
      key: 'direction',
      width: 110,
      render: (v: string) => (v === 'request'
        ? <Tag color="blue">{t('aiContentSec.events.tag.request')}</Tag>
        : v === 'response' ? <Tag color="cyan">{t('aiContentSec.events.tag.response')}</Tag> : <Tag>-</Tag>),
    },
    {
      title: t('aiContentSec.events.col.rule'),
      dataIndex: 'rule',
      key: 'rule',
      width: 200,
      ellipsis: true,
      render: (v: string) => formatRuleName(v, t),
    },
    {
      title: t('aiContentSec.events.col.snippet'),
      dataIndex: 'snippet',
      key: 'snippet',
      ellipsis: true,
      render: (v: string, r: EventRow) => {
        const text = !zh && r.detail?.detail_code === 'request_block.content_blocked'
          ? t('auditEvent.code.requestBlockContentBlocked')
          : v;
        return (<Tooltip title={text}><span>{text || '-'}</span></Tooltip>);
      },
    },
    {
      title: t('aiContentSec.events.col.sourceIp'),
      dataIndex: 'sourceIp',
      key: 'sourceIp',
      width: 130,
    },
    {
      title: t('aiContentSec.events.col.action'),
      dataIndex: 'action',
      key: 'action',
      width: 110,
      filters: [
        { text: t('aiContentSec.events.filter.blocked'), value: 'blocked' },
        { text: t('aiContentSec.events.filter.alerted'), value: 'alerted' },
        { text: t('aiContentSec.events.filter.passed'), value: 'passed' },
      ],
      onFilter: (value: any, r: EventRow) => r.action === value,
      render: (v: string) => (v === 'blocked'
        ? <Tag color="red">{t('aiContentSec.events.tag.blocked')}</Tag>
        : v === 'alerted' ? <Tag color="orange">{t('aiContentSec.events.tag.alerted')}</Tag> : <Tag color="green">{t('aiContentSec.events.tag.passed')}</Tag>),
    },
    {
      title: t('aiContentSec.events.col.session'),
      dataIndex: 'sessionId',
      key: 'sessionId',
      width: 200,
      ellipsis: true,
      render: (v: string) => <Typography.Text copyable>{v}</Typography.Text>,
    },
  ];

  return (
    <div style={{ padding: '0 0 24px' }}>
      {/* Zone 1: KPI 总览 */}
      <Card
        title={t('aiContentSec.events.title')}
        style={{ marginBottom: 16 }}
        extra={(
          <Space>
            <Popconfirm
              title={t('aiContentSec.events.refreshConfirm')}
              onConfirm={loadEvents}
              okText={t('aiContentSec.confirm')}
              cancelText={t('aiContentSec.cancel')}
            >
              <Button icon={<ReloadOutlined />} loading={loading}>
                {t('aiContentSec.events.refresh')}
              </Button>
            </Popconfirm>
            <Button icon={<DownloadOutlined />} onClick={handleExport}>
              {t('aiContentSec.events.export')}
            </Button>
            <Button type="link" onClick={() => window.location.assign('/config-versions')}>
              {t('configVersion.entry')}
            </Button>
          </Space>
        )}
      >
        <Row gutter={16}>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.kpi.total')} value={kpi.total} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.filter.blocked')} value={kpi.blocked} valueStyle={{ color: '#cf1322' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.filter.alerted')} value={kpi.alerted} valueStyle={{ color: '#fa8c16' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.filter.passed')} value={kpi.passed} valueStyle={{ color: '#389e0d' }} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.kpi.inbound')} value={kpi.inbound} /></Card></Col>
          <Col span={4}><Card size="small"><Statistic title={t('aiContentSec.events.kpi.outbound')} value={kpi.outbound} /></Card></Col>
        </Row>
        <Typography.Text type="secondary" style={{ display: 'block', marginTop: 12, fontSize: 12 }}>
          {t('aiContentSec.events.hint')}
        </Typography.Text>
      </Card>

      {/* Zone 2: 筛选面板 */}
      <Card style={{ marginBottom: 16 }}>
        <Space wrap size="middle">
          <Select
            value={pluginFilter}
            onChange={setPluginFilter}
            style={{ width: 240 }}
            options={pluginFilters(t)}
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
          <RangePicker showTime onChange={(v) => setRange(v as any)} />
          <Input
            placeholder={t('aiContentSec.events.search')}
            prefix={<SearchOutlined />}
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            allowClear
            style={{ width: 280 }}
          />
          <Button
            onClick={() => {
              setPluginFilter('all');
              setDirectionFilter('all');
              setActionFilter('all');
              setRange(null);
              setKeyword('');
            }}
          >
            {t('aiContentSec.events.clearFilters')}
          </Button>
        </Space>
      </Card>

      {/* Zone 3: 事件表 · 分页 · 排序 */}
      <Card>
        <Table
          rowKey="key"
          dataSource={filtered}
          columns={columns as any}
          loading={loading}
          size="small"
          scroll={{ x: 1400 }}
          pagination={{
            defaultPageSize: 20,
            showSizeChanger: true,
            pageSizeOptions: ['20', '50', '100', '200'],
            showQuickJumper: true,
            showTotal: (total, range2) =>
              `${t('aiContentSec.events.total')} ${total} ${t('aiContentSec.events.records')} · ${t(
                'aiContentSec.events.current',
              )} ${range2[0]}-${range2[1]} ${t('aiContentSec.events.range')}`,
          }}
          locale={{ emptyText: t('aiContentSec.noLogData') }}
        />
      </Card>
    </div>
  );
};

export default AiContentSecurityEventsPage;
