/* eslint-disable max-len */
/**
 * 会话日志页（菜单：日志与审计 → 会话日志）
 *
 * 全量访问留痕：每一次经过网关的请求都有一条记录，与安全事件是否命中无关。
 * 数据来自旁路采集写入 Loki 的 access log，与 agent_audit_log 安全事件链完全隔离；
 * 二者通过 request_id 关联。
 */
import React, { useState, useEffect, useCallback } from 'react';
import {
  Card, Table, Tag, Button, Space, Select, DatePicker, Input, Row, Col,
  Statistic, Tooltip, Drawer, Descriptions, Typography, message,
} from 'antd';
import { ReloadOutlined, DownloadOutlined, SearchOutlined } from '@ant-design/icons';
import moment from 'moment';
import { useTranslation } from 'react-i18next';
import { queryAccessLogs, exportAccessLogs, AccessLogQuery } from '@/services/access-log-service';

const { RangePicker } = DatePicker;
const { Text } = Typography;

type RangeKey = 'today' | 'week' | 'month' | 'custom';
const RANGE_DAYS: Record<Exclude<RangeKey, 'custom'>, number> = { today: 1, week: 7, month: 30 };

const rangeWindow = (key: Exclude<RangeKey, 'custom'>): { startMs: number; endMs: number } => {
  const endMs = Date.now();
  const start = new Date();
  start.setHours(0, 0, 0, 0);
  start.setDate(start.getDate() - (RANGE_DAYS[key] - 1));
  return { startMs: start.getTime(), endMs };
};

const fmtTime = (ms: number): string => {
  if (!ms) return '-';
  const m = moment(ms);
  return m.isValid() ? m.format('YYYY-MM-DD HH:mm:ss.SSS') : '-';
};

const statusColor = (code: string): string => {
  const n = Number(code);
  if (n >= 500) return 'red';
  if (n >= 400) return 'orange';
  if (n >= 300) return 'blue';
  if (n >= 200) return 'green';
  return 'default';
};

const AccessLogsPage: React.FC = () => {
  const { t } = useTranslation();
  const [rangeKey, setRangeKey] = useState<RangeKey>('today');
  const [customRange, setCustomRange] = useState<[moment.Moment, moment.Moment] | null>(null);
  const [sourceIp, setSourceIp] = useState('');
  const [authority, setAuthority] = useState('');
  const [method, setMethod] = useState<string | undefined>(undefined);
  const [path, setPath] = useState('');
  const [responseCode, setResponseCode] = useState<string | undefined>(undefined);
  const [keyword, setKeyword] = useState('');
  const [records, setRecords] = useState<any[]>([]);
  const [loading, setLoading] = useState(false);
  const [detail, setDetail] = useState<any | null>(null);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(50);

  const buildParams = useCallback((): AccessLogQuery => {
    let startMs: number;
    let endMs: number;
    if (rangeKey === 'custom' && customRange) {
      startMs = customRange[0].valueOf();
      endMs = customRange[1].valueOf();
    } else {
      const w = rangeWindow(rangeKey === 'custom' ? 'today' : rangeKey);
      startMs = w.startMs;
      endMs = w.endMs;
    }
    return {
      startMs, endMs, sourceIp: sourceIp || undefined, authority: authority || undefined,
      method, path: path || undefined, responseCode, keyword: keyword || undefined,
    };
  }, [rangeKey, customRange, sourceIp, authority, method, path, responseCode, keyword]);

  const load = useCallback(() => {
    setLoading(true);
    queryAccessLogs(buildParams())
      .then((resp: any) => {
        const data = resp?.data ?? resp ?? {};
        const list = Array.isArray(data) ? data : (data.records || []);
        setRecords(list);
        setPage(1);
      })
      .catch(() => message.error(t('accessLogs.loadFailed')))
      .finally(() => setLoading(false));
  }, [buildParams]);

  useEffect(() => { load(); }, []); // eslint-disable-line react-hooks/exhaustive-deps

  const statusCounts = (() => {
    let ok = 0; let clientErr = 0; let serverErr = 0; let redirect = 0;
    records.forEach((r) => {
      const n = Number(r.response_code);
      if (n >= 500) serverErr++;
      else if (n >= 400) clientErr++;
      else if (n >= 300) redirect++;
      else if (n >= 200) ok++;
    });
    return { ok, clientErr, serverErr, redirect };
  })();

  const columns: any[] = [
    {
      title: t('accessLogs.time'), dataIndex: 'timestamp_ms', key: 'timestamp_ms', width: 180,
      defaultSortOrder: 'descend', sorter: (a: any, b: any) => a.timestamp_ms - b.timestamp_ms,
      render: (v: number) => fmtTime(v),
    },
    {
      title: t('accessLogs.sourceIp'), dataIndex: 'source_ip', key: 'source_ip', width: 140,
      render: (v: string) => v ? <Text code>{v}</Text> : '-',
    },
    {
      title: t('accessLogs.method'), dataIndex: 'method', key: 'method', width: 80,
      render: (v: string) => v ? <Tag>{v}</Tag> : '-',
    },
    {
      title: t('accessLogs.authority'), dataIndex: 'authority', key: 'authority', width: 180,
      ellipsis: true, render: (v: string) => v || '-',
    },
    {
      title: t('accessLogs.path'), dataIndex: 'path', key: 'path', ellipsis: true,
      render: (v: string) => v || '-',
    },
    {
      title: t('accessLogs.status'), dataIndex: 'response_code', key: 'response_code', width: 90,
      render: (v: string) => v ? <Tag color={statusColor(v)}>{v}</Tag> : '-',
    },
    {
      title: t('accessLogs.duration'), dataIndex: 'duration_ms', key: 'duration_ms', width: 100,
      render: (v: number) => (v || v === 0) ? `${v} ms` : '-',
    },
    {
      title: t('accessLogs.requestId'), dataIndex: 'request_id', key: 'request_id', width: 180, ellipsis: true,
      render: (v: string) => v ? <Tooltip title={v}><Text copyable style={{ fontSize: 12 }}>{v}</Text></Tooltip> : '-',
    },
    {
      title: t('accessLogs.action'), key: 'action', width: 80,
      render: (_: any, rec: any) => <Button type="link" size="small" onClick={() => setDetail(rec)}>{t('accessLogs.detail')}</Button>,
    },
  ];

  return (
    <div style={{ padding: 16 }}>
      <Row gutter={[12, 12]} style={{ marginBottom: 12 }}>
        <Col span={6}><Card size="small"><Statistic title={t('accessLogs.total')} value={records.length} /></Card></Col>
        <Col span={6}><Card size="small"><Statistic title={t('accessLogs.ok2xx')} value={statusCounts.ok} valueStyle={{ color: '#3f8600' }} /></Card></Col>
        <Col span={6}><Card size="small"><Statistic title={t('accessLogs.client4xx')} value={statusCounts.clientErr} valueStyle={{ color: '#cf1322' }} /></Card></Col>
        <Col span={6}><Card size="small"><Statistic title={t('accessLogs.server5xx')} value={statusCounts.serverErr} valueStyle={{ color: '#a8071a' }} /></Card></Col>
      </Row>

      <Card size="small" style={{ marginBottom: 12 }}>
        <Space wrap>
          <Select
            value={rangeKey}
            onChange={(v) => { setRangeKey(v); }}
            style={{ width: 120 }}
            options={[
              { value: 'today', label: t('accessLogs.today') },
              { value: 'week', label: t('accessLogs.week') },
              { value: 'month', label: t('accessLogs.month') },
              { value: 'custom', label: t('accessLogs.custom') },
            ]}
          />
          {rangeKey === 'custom' && (
            <RangePicker
              value={customRange}
              onChange={(v: any) => setCustomRange(v)}
              showTime
              format="YYYY-MM-DD HH:mm:ss"
            />
          )}
          <Input allowClear prefix={<SearchOutlined />} placeholder={t('accessLogs.sourceIpPh')} style={{ width: 150 }} value={sourceIp} onChange={(e) => setSourceIp(e.target.value)} />
          <Input allowClear placeholder={t('accessLogs.authorityPh')} style={{ width: 170 }} value={authority} onChange={(e) => setAuthority(e.target.value)} />
          <Select allowClear placeholder={t('accessLogs.method')} style={{ width: 90 }} value={method} onChange={setMethod}
            options={['GET', 'POST', 'PUT', 'DELETE', 'PATCH'].map((m) => ({ value: m, label: m }))} />
          <Input allowClear placeholder={t('accessLogs.pathPh')} style={{ width: 170 }} value={path} onChange={(e) => setPath(e.target.value)} />
          <Select allowClear placeholder={t('accessLogs.status')} style={{ width: 110 }} value={responseCode} onChange={setResponseCode}
            options={['200', '201', '204', '301', '302', '400', '401', '403', '404', '429', '500', '502', '503'].map((c) => ({ value: c, label: c }))} />
          <Input allowClear placeholder={t('accessLogs.keywordPh')} style={{ width: 170 }} value={keyword} onChange={(e) => setKeyword(e.target.value)} />
          <Button type="primary" icon={<SearchOutlined />} onClick={load}>{t('accessLogs.search')}</Button>
          <Button icon={<ReloadOutlined />} onClick={load}>{t('accessLogs.refresh')}</Button>
          <Button icon={<DownloadOutlined />} onClick={() => exportAccessLogs(buildParams(), 'csv')}>{t('accessLogs.exportCsv')}</Button>
          <Button icon={<DownloadOutlined />} onClick={() => exportAccessLogs(buildParams(), 'json')}>{t('accessLogs.exportJson')}</Button>
        </Space>
      </Card>

      <Table
        rowKey={(r: any) => `${r.request_id || ''}_${r.timestamp_ms || ''}`}
        columns={columns}
        dataSource={records}
        loading={loading}
        size="middle"
        pagination={{ current: page, pageSize, onChange: (p, ps) => { setPage(p); setPageSize(ps); }, showSizeChanger: true, showTotal: (tot) => `${t('accessLogs.totalPrefix')} ${tot} ${t('accessLogs.records')}` }}
        scroll={{ x: 1300 }}
      />

      <Drawer
        title={t('accessLogs.detailTitle')}
        width={640}
        open={!!detail}
        onClose={() => setDetail(null)}
      >
        {detail && (
          <Descriptions bordered column={1} size="small">
            <Descriptions.Item label={t('accessLogs.time')}>{fmtTime(detail.timestamp_ms)}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.requestId')}>{detail.request_id || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.sourceIp')}>{detail.downstream_remote_address || detail.source_ip || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.authority')}>{detail.authority || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.method')}>{detail.method || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.path')}>{detail.path || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.protocol')}>{detail.protocol || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.status')}>
              {detail.response_code ? <Tag color={statusColor(detail.response_code)}>{detail.response_code}</Tag> : '-'}
              {detail.response_code_details ? <Text type="secondary" style={{ marginLeft: 8 }}>{detail.response_code_details}</Text> : null}
            </Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.duration')}>{detail.duration_ms ?? '-'} ms</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.upstreamCluster')}>{detail.upstream_cluster || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.upstreamHost')}>{detail.upstream_host || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.routeName')}>{detail.route_name || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.xForwardedFor')}>{detail.x_forwarded_for || '-'}</Descriptions.Item>
            <Descriptions.Item label={t('accessLogs.userAgent')}>{detail.user_agent || '-'}</Descriptions.Item>
          </Descriptions>
        )}
      </Drawer>
    </div>
  );
};

export default AccessLogsPage;
