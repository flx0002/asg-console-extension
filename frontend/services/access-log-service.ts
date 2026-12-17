/**
 * 会话日志（全量访问留痕）service。
 * 后端把所有 Loki/LogQL 细节封装在 /v1/access-logs，前端只传筛选参数。
 */
import request from './request';

export interface AccessLogQuery {
  startMs?: number;
  endMs?: number;
  requestId?: string;
  sourceIp?: string;
  authority?: string;
  method?: string;
  path?: string;
  responseCode?: string;
  keyword?: string;
}

const clean = (params: AccessLogQuery): Record<string, any> => {
  const out: Record<string, any> = {};
  Object.keys(params).forEach((k) => {
    const v = (params as any)[k];
    if (v !== undefined && v !== null && v !== '') {
      out[k] = v;
    }
  });
  return out;
};

export const queryAccessLogs = (params: AccessLogQuery): Promise<any> => {
  return request.get('/v1/access-logs', { params: clean(params) });
};

export const exportAccessLogs = (params: AccessLogQuery, format: 'json' | 'csv' = 'csv'): void => {
  const query = new URLSearchParams();
  const cleaned = clean(params);
  Object.keys(cleaned).forEach((k) => query.append(k, String(cleaned[k])));
  query.append('format', format);
  const url = `/v1/access-logs/export?${query.toString()}`;
  const link = document.createElement('a');
  link.href = url;
  link.download = `access-logs.${format}`;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
};
