/* eslint-disable max-len */
/**
 * 监控看板共享组件（全量复刻原 Grafana 面板事项，全部中文，无第三方品牌字样）。
 * 纯前端渲染：通过 ai-dashboard service 查询 Prometheus。
 * mode='overview'：通用网关全部事项（原 main 面板：概览/负载/请求/WAF/XDS/服务排行）
 * mode='full'：在通用全部事项之上，追加 Token 与模型用量（原 AI 面板）
 */
import React, { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Card, Col, Row, Statistic, Table, Tag, Alert, Spin, Empty, Segmented, Select, Tooltip } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import { Line, Column } from '@ant-design/charts';
import { queryProm, queryPromRange } from '@/services/ai-dashboard';

// 与 Prometheus --storage.tsdb.retention=24h 对齐，看板可选范围不得超过留存期
type RangeKey = '1h' | '6h' | '24h';

const RANGE_SECONDS: Record<RangeKey, number> = {
  '1h': 3600,
  '6h': 21600,
  '24h': 86400,
};

type RefreshMode = 'auto' | 'off' | '30' | '60' | '300';


// 图表统一配色
const SERIES_COLORS = ['#1668dc', '#52c41a', '#fa8c16', '#722ed1', '#13c2c2', '#eb2f96', '#faad14'];

// 展示名映射：数据面容器/工作负载实名仍是 higress-gateway（PromQL 查询条件保持不变，否则查不到数据），
// 仅在前端渲染层把名字显示成产品名 wntasg-gateway。切勿改动下方 PromQL 里的 container 标签值。
const GATEWAY_SOURCE_LABEL = 'higress-gateway';
const GATEWAY_DISPLAY_LABEL = 'wntasg-gateway';
const displayContainerName = (name: string): string =>
  name.split(GATEWAY_SOURCE_LABEL).join(GATEWAY_DISPLAY_LABEL);

// WAF 展示开关：当前环境未启用 WAF、指标无数据，先隐藏整节；
// 后续环境启用 WAF 后，把此处改为 true 即可原样恢复，无需改动其它代码。
const SHOW_WAF = false;

const fmtNum = (v: number, zh: boolean): string => {
  if (!isFinite(v)) return '-';
  if (zh) {
    if (Math.abs(v) >= 100000000) return `${(v / 100000000).toFixed(2)}亿`;
    if (Math.abs(v) >= 10000) return `${(v / 10000).toFixed(2)}万`;
  } else {
    if (Math.abs(v) >= 1000000000) return `${(v / 1000000000).toFixed(2)}B`;
    if (Math.abs(v) >= 1000000) return `${(v / 1000000).toFixed(2)}M`;
    if (Math.abs(v) >= 1000) return `${(v / 1000).toFixed(2)}K`;
  }
  if (Math.abs(v) >= 100) return v.toFixed(0);
  if (Math.abs(v) >= 1) return v.toFixed(2);
  return v.toFixed(3);
};

const fmtTime = (ts: number): string => {
  const d = new Date(ts * 1000);
  return `${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
};

const fmtClock = (d: Date): string =>
  `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}`;

/**
 * 把 envoy cluster 名整理成可读形式。
 * 兼容两种输入：ai_cluster 直接给 cluster 名；cluster_name 经 service 层拼接后带 `cluster_name=` 前缀。
 *   outbound|443||llm-x.internal.dns          -> llm-x.internal.dns:443
 *   cluster_name=outbound|443||llm-x...dns    -> llm-x...dns:443
 */
const prettyName = (name: string): string => {
  const m = name.match(/(?:^|[,\s])(?:cluster_name=)?outbound\|(\d+)\|\|([^,]*)/);
  return m ? `${m[2]}:${m[1]}` : name;
};

// 服务排行排除的内部 cluster
const CLUSTER_EXCLUDE =
  'cluster_name!="xds-grpc",cluster_name!="prometheus_stats",cluster_name!="agent",cluster_name!="BlackHoleCluster",cluster_name!="sds-grpc"';

interface StatCardProps {
  title: string;
  expr: string;
  suffix?: string;
  tip?: string;
  refreshKey?: number;
}

/** 单值统计卡：自取数，一个指标失败不影响整页；刷新由父组件统一调度 */
const StatCard: React.FC<StatCardProps> = ({ title, expr, suffix, tip, refreshKey = 0 }) => {
  const { t, i18n } = useTranslation();
  const zh = (i18n.language || 'zh').startsWith('zh');
  const [value, setValue] = useState<number | null>(null);
  const [error, setError] = useState<string>('');
  const [noData, setNoData] = useState<boolean>(false);
  useEffect(() => {
    let cancelled = false;
    const controller = new AbortController();
    queryProm(expr, controller.signal)
      .then((series) => {
        if (cancelled) return;
        const v = series.length ? series[0].points[0]?.value : undefined;
        if (typeof v === 'number' && isFinite(v)) {
          setValue(v);
          setNoData(false);
        } else {
          setValue(null);
          setNoData(true);
        }
        setError('');
      })
      .catch((e) => {
        if (!cancelled) setError(e.message || t('aiDashboard.queryFailed'));
      });
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [expr, refreshKey]);
  const body = error ? (
    <Tooltip title={error}><span style={{ color: '#ff4d4f' }}>{t('aiDashboard.queryFailed')}</span></Tooltip>
  ) : noData ? (
    <Tooltip title={t('aiDashboard.noDataHint')}><span style={{ color: '#999' }}>-</span></Tooltip>
  ) : value === null ? (
    <Spin size="small" />
  ) : (
    <Statistic value={fmtNum(value, zh)} suffix={suffix} />
  );
  return (
    <Card size="small" title={tip ? <Tooltip title={tip}>{title}</Tooltip> : title}>
      {body}
    </Card>
  );
};

interface TrendChartProps {
  title: string;
  exprs: { label: string; expr: string }[];
  range: RangeKey;
  refreshKey: number;
  suffix?: string;
  chartType?: 'line' | 'column';
  emptyDesc?: string;
}

/** 时序趋势图：可叠多条序列，每个序列独立查询 */
const TrendChart: React.FC<TrendChartProps> = ({
  title,
  exprs,
  range,
  refreshKey,
  suffix,
  chartType = 'line',
  emptyDesc,
}) => {
  const { t, i18n } = useTranslation();
  const zh = (i18n.language || 'zh').startsWith('zh');
  const desc = emptyDesc || t('aiDashboard.noDataHint');
  const [series, setSeries] = useState<{ label: string; points: { time: number; value: number }[] }[]>([]);
  const [error, setError] = useState<string>('');
  const [loading, setLoading] = useState<boolean>(false);
  // 用内容签名而非数组引用做依赖，内联数组内容不变就不重复请求。
  const exprsKey = exprs.map((e) => `${e.label}|${e.expr}`).join('||');
  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    const end = Math.floor(Date.now() / 1000);
    const start = end - RANGE_SECONDS[range];
    const step = range === '24h' ? 300 : range === '6h' ? 120 : 60;
    const controller = new AbortController();
    Promise.all(
      exprs.map((e) =>
        queryPromRange(e.expr, start, end, step, controller.signal).then((res) => ({ label: e.label, res })),
      ),
    )
      .then((all) => {
        if (cancelled) return;
        const merged: { label: string; points: { time: number; value: number }[] }[] = [];
        all.forEach(({ label, res }) => {
          if (!res.length) {
            merged.push({ label, points: [] });
            return;
          }
          if (res.length === 1) {
            merged.push({ label, points: res[0].points });
          } else {
            res.forEach((s) => merged.push({ label: `${label}·${displayContainerName(s.name)}`, points: s.points }));
          }
        });
        setSeries(merged);
        setError('');
      })
      .catch((e) => !cancelled && setError(e.message || t('aiDashboard.queryFailed')))
      .finally(() => !cancelled && setLoading(false));
    return () => {
      cancelled = true;
      controller.abort();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [exprsKey, range, refreshKey]);

  const data = useMemo(() => {
    const rows: { time: string; series: string; value: number }[] = [];
    series.forEach((s) => {
      s.points.forEach((p) => rows.push({ time: fmtTime(p.time), series: s.label, value: p.value }));
    });
    return rows;
  }, [series]);

  const config = {
    data,
    xField: 'time',
    yField: 'value',
    seriesField: 'series',
    color: SERIES_COLORS,
    smooth: true,
    autoFit: true,
    height: 240,
    legend: { position: 'top' as const },
    yAxis: { label: { formatter: (v: string) => fmtNum(Number(v), zh) } },
    tooltip: {
      customContent: (_title: string, items: any[]) =>
        items
          .map((it) => `<div>${it.name || it.data?.series}: <b>${fmtNum(Number(it.value), zh)}${suffix || ''}</b></div>`)
          .join(''),
    },
  };

  return (
    <Card
      size="small"
      title={title}
      loading={loading}
      extra={<span style={{ fontSize: 12, color: '#999' }}>{data.length ? t('aiDashboard.points', { count: data.length }) : t('aiDashboard.noData')}</span>}
    >
      {error ? (
        <Alert type="error" showIcon message={t('aiDashboard.queryFailed')} description={error} />
      ) : data.length === 0 ? (
        <Empty description={desc} image={Empty.PRESENTED_IMAGE_SIMPLE} />
      ) : chartType === 'column' ? (
        <Column {...config} />
      ) : (
        <Line {...config} />
      )}
    </Card>
  );
};

interface TableCardProps {
  title: string;
  expr: string;
  nameLabel: string;
  valueLabel: string;
  refreshKey: number;
  suffix?: string;
}

/** 排行表：按向量值降序取前 10 */
const TableCard: React.FC<TableCardProps> = ({ title, expr, nameLabel, valueLabel, suffix, refreshKey = 0 }) => {
  const { t, i18n } = useTranslation();
  const zh = (i18n.language || 'zh').startsWith('zh');
  const [rows, setRows] = useState<{ key: string; name: string; value: number }[]>([]);
  const [error, setError] = useState<string>('');
  useEffect(() => {
    let cancelled = false;
    const controller = new AbortController();
    queryProm(expr, controller.signal)
      .then((series) => {
        if (cancelled) return;
        const mapped = series
          .filter((s) => {
            const v = s.points[0]?.value;
            return typeof v === 'number' && isFinite(v);
          })
          .map((s) => ({ key: s.name, name: prettyName(s.name), value: Number(s.points[0].value) }))
          .sort((a, b) => b.value - a.value)
          .slice(0, 10);
        setRows(mapped);
        setError('');
      })
      .catch((e) => !cancelled && setError(e.message || t('aiDashboard.queryFailed')));
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [expr, refreshKey]);
  const columns = [
    { title: nameLabel, dataIndex: 'name', key: 'name' },
    {
      title: valueLabel,
      dataIndex: 'value',
      key: 'value',
      render: (v: number) => <Tag color="blue">{fmtNum(v, zh)}{suffix || ''}</Tag>,
    },
  ];
  return (
    <Card size="small" title={title}>
      {error ? (
        <Alert type="error" showIcon message={error} />
      ) : (
        <Table
          dataSource={rows}
          columns={columns}
          size="small"
          pagination={false}
          locale={{ emptyText: t('aiDashboard.noData') }}
        />
      )}
    </Card>
  );
};

/** 分组标题 */
const SectionTitle: React.FC<{ title: string; subtitle?: string }> = ({ title, subtitle }) => (
  <div style={{ margin: '24px 0 12px', borderLeft: '3px solid #1668dc', paddingLeft: 10 }}>
    <span style={{ fontSize: 16, fontWeight: 600 }}>{title}</span>
    {subtitle && <span style={{ fontSize: 12, color: '#999', marginLeft: 10 }}>{subtitle}</span>}
  </div>
);

interface TrendDef {
  title: string;
  exprs: { label: string; expr: string }[];
  suffix?: string;
  chartType?: 'line' | 'column';
  emptyDesc?: string;
  span?: number;
}

export type DashboardMode = 'overview' | 'full';

const AiMetricsDashboard: React.FC<{ mode: DashboardMode }> = ({ mode }) => {
  const { t } = useTranslation();
  const refreshOptions = useMemo(() => [
    { label: t('aiDashboard.refresh.auto'), value: 'auto' },
    { label: t('aiDashboard.refresh.off'), value: 'off' },
    { label: t('aiDashboard.refresh.30s'), value: '30' },
    { label: t('aiDashboard.refresh.1m'), value: '60' },
    { label: t('aiDashboard.refresh.5m'), value: '300' },
  ], [t]);
  const [range, setRange] = useState<RangeKey>('1h');
  const [refreshMode, setRefreshMode] = useState<RefreshMode>('auto');
  const [refreshKey, setRefreshKey] = useState(0);
  const [lastUpdated, setLastUpdated] = useState<Date | null>(null);
  const full = mode === 'full';

  // 对齐 Grafana：整页统一调度、可关闭；"自动"按时间范围选最慢合适间隔，长范围降频
  const refreshSeconds = useMemo(() => {
    if (refreshMode === 'off') return 0;
    if (refreshMode === 'auto') return range === '24h' ? 600 : range === '6h' ? 300 : 60;
    return Number(refreshMode);
  }, [refreshMode, range]);

  useEffect(() => {
    setLastUpdated(new Date());
  }, []);

  useEffect(() => {
    if (!refreshSeconds) return;
    const timer = window.setInterval(() => {
      setRefreshKey((k) => k + 1);
      setLastUpdated(new Date());
    }, refreshSeconds * 1000);
    return () => window.clearInterval(timer);
  }, [refreshSeconds]);

  const refreshNow = () => {
    setRefreshKey((k) => k + 1);
    setLastUpdated(new Date());
  };

  // ---------- 总体概览 ----------
  const generalStats: StatCardProps[] = [
    { title: t('aiDashboard.stat.downstreamRate'), expr: 'round(sum(irate(envoy_http_downstream_rq_total[5m])),0.001)', suffix: ' req/s', tip: t('aiDashboard.tip.perSecond5m') },
    { title: t('aiDashboard.stat.downstreamSuccess'), expr: 'sum(irate(envoy_http_downstream_rq{response_code_class!="5xx"}[5m])) / sum(irate(envoy_http_downstream_rq[5m])) * 100', suffix: '%', tip: t('aiDashboard.tip.non5xx') },
    { title: t('aiDashboard.stat.rxBytesRate'), expr: 'sum(irate(envoy_http_downstream_cx_rx_bytes_total[1m]))', suffix: ' B/s' },
    { title: t('aiDashboard.stat.upstreamRate'), expr: 'round(sum(irate(envoy_cluster_upstream_rq_total[5m])),0.001)', suffix: ' req/s', tip: t('aiDashboard.tip.perSecond5m') },
    { title: t('aiDashboard.stat.upstreamSuccess'), expr: 'sum(irate(envoy_cluster_upstream_rq{response_code_class!="5xx"}[5m])) / sum(irate(envoy_cluster_upstream_rq[5m])) * 100', suffix: '%', tip: t('aiDashboard.tip.non5xx') },
    { title: t('aiDashboard.stat.txBytesRate'), expr: 'sum(irate(envoy_http_downstream_cx_tx_bytes_total[1m]))', suffix: ' B/s' },
  ];

  const generalTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.downstreamLatency'), exprs: [{ label: t('aiDashboard.label.requestLatency'), expr: 'histogram_quantile(0.50, sum(irate(envoy_http_downstream_rq_time_bucket[1m])) by (le))' }], suffix: ' ms' },
    { title: t('aiDashboard.trend.upstreamLatency'), exprs: [{ label: t('aiDashboard.label.requestLatency'), expr: 'histogram_quantile(0.50, sum(irate(envoy_cluster_upstream_rq_time_bucket[1m])) by (le))' }], suffix: ' ms' },
  ];

  // ---------- 负载 ----------
  const workloadTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.cpuUsage'), exprs: [{ label: 'CPU', expr: '100 * sum(irate(container_cpu_usage_seconds_total{container="higress-gateway"}[1m])) by (pod)' }], suffix: '%' },
    { title: t('aiDashboard.trend.memoryUsage'), exprs: [{ label: t('aiDashboard.label.memory'), expr: 'max(container_memory_working_set_bytes{container="higress-gateway"}) by (pod)' }], suffix: ' B' },
  ];

  // ---------- 请求速率 ----------
  const requestTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.downstreamQps'), exprs: [{ label: 'QPS', expr: 'sum(irate(envoy_http_downstream_rq[1m])) by (response_code_class)' }], suffix: ' req/s' },
    { title: t('aiDashboard.trend.upstreamQps'), exprs: [{ label: 'QPS', expr: 'sum(irate(envoy_cluster_upstream_rq{cluster_name=~"outbound.*"}[1m])) by (response_code_class)' }], suffix: ' req/s' },
  ];

  // ---------- WAF ----------
  const wafEmpty = t('aiDashboard.wafEmpty');
  const wafTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.wafVolume'), exprs: [{ label: t('aiDashboard.label.processed'), expr: 'sum(irate(waf_filter_tx_total[1m]))' }], emptyDesc: wafEmpty, span: 8 },
    { title: t('aiDashboard.trend.wafByPhase'), exprs: [{ label: t('aiDashboard.label.rejections'), expr: 'sum(irate(waf_filter_tx_interruptions[1m])) by (phase)' }], emptyDesc: wafEmpty, span: 8 },
    { title: t('aiDashboard.trend.wafByRule'), exprs: [{ label: t('aiDashboard.label.rejections'), expr: 'sum(irate(waf_filter_tx_interruptions[1m])) by (ruleid)' }], emptyDesc: wafEmpty, span: 8 },
  ];

  // ---------- XDS ----------
  const xdsTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.xdsConnectRate'), exprs: [{ label: t('aiDashboard.label.connectRate'), expr: 'sum(irate(envoy_cluster_upstream_cx_total{cluster_name="xds-grpc"}[1m]))' }], span: 8 },
    { title: t('aiDashboard.trend.xdsActive'), exprs: [{ label: t('aiDashboard.label.connections'), expr: 'sum(envoy_cluster_upstream_cx_active{cluster_name="xds-grpc"})' }], span: 8 },
    { title: t('aiDashboard.trend.xdsBytesRate'), exprs: [{ label: t('aiDashboard.label.bytesRate'), expr: 'max(rate(envoy_cluster_upstream_cx_rx_bytes_total{cluster_name="xds-grpc"}[1m]))' }], suffix: ' B/s', span: 8 },
  ];

  // ---------- 服务排行 ----------
  const topTables = [
    { title: t('aiDashboard.top.qps'), expr: `topk(10, sum(irate(envoy_cluster_upstream_rq_total{${CLUSTER_EXCLUDE}}[5m])) by (cluster_name))`, nameLabel: t('aiDashboard.label.service'), valueLabel: 'QPS', suffix: ' req/s' },
    { title: t('aiDashboard.top.failed'), expr: `topk(10, sum(irate(envoy_cluster_upstream_rq{response_code_class=~"(4|5)xx",${CLUSTER_EXCLUDE}}[5m])) by (cluster_name))`, nameLabel: t('aiDashboard.label.service'), valueLabel: t('aiDashboard.label.requestRate'), suffix: ' req/s' },
    { title: t('aiDashboard.top.active'), expr: `topk(10, sum(envoy_cluster_upstream_cx_active{${CLUSTER_EXCLUDE}}) by (cluster_name))`, nameLabel: t('aiDashboard.label.service'), valueLabel: t('aiDashboard.label.connections') },
    { title: t('aiDashboard.top.slowest'), expr: `topk(10, sum(irate(envoy_cluster_upstream_rq_time_sum{${CLUSTER_EXCLUDE}}[5m])) by (cluster_name) / sum(irate(envoy_cluster_upstream_rq_time_count{${CLUSTER_EXCLUDE}}[5m])) by (cluster_name))`, nameLabel: t('aiDashboard.label.service'), valueLabel: t('aiDashboard.label.latency'), suffix: ' ms' },
  ];

  // ---------- Token 与模型用量（仅完整页） ----------
  const tokenStats: StatCardProps[] = [
    { title: t('aiDashboard.stat.inputTokenRate'), expr: 'sum(irate(route_upstream_model_consumer_metric_input_token{}[2m]))', suffix: ' tok/s' },
    { title: t('aiDashboard.stat.outputTokenRate'), expr: 'sum(irate(route_upstream_model_consumer_metric_output_token{}[2m]))', suffix: ' tok/s' },
  ];

  const tokenTrends: TrendDef[] = [
    { title: t('aiDashboard.trend.tokenRate'), exprs: [
      { label: t('aiDashboard.label.inputToken'), expr: 'sum(irate(route_upstream_model_consumer_metric_input_token{}[2m]))' },
      { label: t('aiDashboard.label.outputToken'), expr: 'sum(irate(route_upstream_model_consumer_metric_output_token{}[2m]))' },
    ], suffix: ' tok/s' },
    { title: t('aiDashboard.trend.modelInputTokenRate'), exprs: [{ label: t('aiDashboard.label.inputToken'), expr: 'sum(irate(route_upstream_model_consumer_metric_input_token{}[2m])) by (ai_model)' }], suffix: ' tok/s' },
    { title: t('aiDashboard.trend.modelOutputTokenRate'), exprs: [{ label: t('aiDashboard.label.outputToken'), expr: 'sum(irate(route_upstream_model_consumer_metric_output_token{}[2m])) by (ai_model)' }], suffix: ' tok/s' },
    { title: t('aiDashboard.trend.modelFirstTokenLatency'), exprs: [{ label: t('aiDashboard.label.firstTokenLatency'), expr: 'sum(irate(route_upstream_model_consumer_metric_llm_first_token_duration[2m])) by (ai_model) / sum(irate(route_upstream_model_consumer_metric_llm_stream_duration_count[2m])) by (ai_model)' }], suffix: ' ms' },
    { title: t('aiDashboard.trend.modelServiceDuration'), exprs: [{ label: t('aiDashboard.label.processingDuration'), expr: 'sum(irate(route_upstream_model_consumer_metric_llm_service_duration[2m])) by (ai_model) / sum(irate(route_upstream_model_consumer_metric_llm_duration_count[2m])) by (ai_model)' }], suffix: ' ms' },
  ];

  const tokenTables = [
    { title: t('aiDashboard.top.providerUsage'), expr: 'sum by(ai_cluster) (increase(route_upstream_model_consumer_metric_input_token{}[1h]))', nameLabel: t('aiDashboard.label.providerCluster'), valueLabel: t('aiDashboard.label.tokenCount') },
    { title: t('aiDashboard.top.modelUsage'), expr: 'sum by(ai_model) (increase(route_upstream_model_consumer_metric_input_token{}[1h]))', nameLabel: t('aiDashboard.label.model'), valueLabel: t('aiDashboard.label.tokenCount') },
    { title: t('aiDashboard.top.consumerUsage'), expr: 'sum by(ai_consumer) (increase(route_upstream_model_consumer_metric_input_token{}[1h]))', nameLabel: t('aiDashboard.label.consumer'), valueLabel: t('aiDashboard.label.tokenCount') },
  ];

  // ---------- 通用渲染器 ----------
  const renderStats = (defs: StatCardProps[], span: number) => (
    <Row gutter={[16, 16]}>
      {defs.map((c) => (
        <Col key={c.title} xs={24} sm={12} lg={span}>
          <StatCard {...c} refreshKey={refreshKey} />
        </Col>
      ))}
    </Row>
  );

  const renderTrends = (defs: TrendDef[]) => (
    <Row gutter={[16, 16]}>
      {defs.map((d) => (
        <Col key={d.title} xs={24} lg={d.span || 12}>
          <TrendChart
            title={d.title}
            exprs={d.exprs}
            range={range}
            refreshKey={refreshKey}
            suffix={d.suffix}
            chartType={d.chartType}
            emptyDesc={d.emptyDesc}
          />
        </Col>
      ))}
    </Row>
  );

  return (
    <div style={{ padding: 16 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
        <div>
          <h2 style={{ margin: 0 }}>{full ? t('aiDashboard.title.ai') : t('aiDashboard.title.gateway')}</h2>
          <span style={{ color: '#999', fontSize: 12 }}>
            {full ? t('aiDashboard.subtitle.ai') : t('aiDashboard.subtitle.gateway')} · {t('aiDashboard.retentionHint')} {lastUpdated ? fmtClock(lastUpdated) : '-'}
          </span>
        </div>
        <div>
          <Segmented
            value={range}
            onChange={(v) => setRange(v as RangeKey)}
            options={[
              { label: t('aiDashboard.range.1h'), value: '1h' },
              { label: t('aiDashboard.range.6h'), value: '6h' },
              { label: t('aiDashboard.range.24h'), value: '24h' },
            ]}
          />
          <Tooltip title={t('aiDashboard.refreshTip')}>
            <Select
              value={refreshMode}
              onChange={setRefreshMode}
              options={refreshOptions}
              size="small"
              style={{ marginLeft: 12, width: 88 }}
            />
          </Tooltip>
          <Tooltip title={t('aiDashboard.refreshNow')}>
            <ReloadOutlined
              style={{ marginLeft: 12, cursor: 'pointer', fontSize: 16 }}
              onClick={refreshNow}
            />
          </Tooltip>
        </div>
      </div>

      <SectionTitle title={t('aiDashboard.section.overview')} subtitle={t('aiDashboard.section.overviewSub')} />
      {renderStats(generalStats, 4)}
      <div style={{ marginTop: 16 }}>{renderTrends(generalTrends)}</div>

      <SectionTitle title={t('aiDashboard.section.load')} subtitle={t('aiDashboard.section.loadSub')} />
      {renderTrends(workloadTrends)}

      <SectionTitle title={t('aiDashboard.section.requestRate')} subtitle={t('aiDashboard.section.requestRateSub')} />
      {renderTrends(requestTrends)}

      {/* WAF 暂隐藏：本版本环境未启用、无数据；文件顶部 SHOW_WAF 改为 true 即可恢复整节 */}
      {SHOW_WAF && (
        <>
          <SectionTitle title={t('aiDashboard.section.waf')} subtitle={t('aiDashboard.section.wafSub')} />
          <Alert
            type="info"
            showIcon
            message={t('aiDashboard.wafDisabledAlert')}
            style={{ marginBottom: 16 }}
          />
          {renderTrends(wafTrends)}
        </>
      )}

      <SectionTitle title={t('aiDashboard.section.xds')} subtitle={t('aiDashboard.section.xdsSub')} />
      {renderTrends(xdsTrends)}

      <SectionTitle title={t('aiDashboard.section.top')} subtitle={t('aiDashboard.section.topSub')} />
      <Row gutter={[16, 16]}>
        {topTables.map((t) => (
          <Col key={t.title} xs={24} lg={12}>
            <TableCard
              title={t.title}
              expr={t.expr}
              nameLabel={t.nameLabel}
              valueLabel={t.valueLabel}
              suffix={t.suffix}
              refreshKey={refreshKey}
            />
          </Col>
        ))}
      </Row>

      {full && (
        <>
          <SectionTitle title={t('aiDashboard.section.tokenRate')} subtitle={t('aiDashboard.section.tokenRateSub')} />
          {renderStats(tokenStats, 12)}
          <div style={{ marginTop: 16 }}>{renderTrends(tokenTrends)}</div>

          <SectionTitle title={t('aiDashboard.section.usageTop')} subtitle={t('aiDashboard.section.usageTopSub')} />
          <Row gutter={[16, 16]}>
            {tokenTables.map((t) => (
              <Col key={t.title} xs={24} lg={8}>
                <TableCard
                  title={t.title}
                  expr={t.expr}
                  nameLabel={t.nameLabel}
                  valueLabel={t.valueLabel}
                  refreshKey={refreshKey}
                />
              </Col>
            ))}
          </Row>
        </>
      )}
    </div>
  );
};

export default AiMetricsDashboard;
