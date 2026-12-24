/* eslint-disable max-len */
import React, { useEffect, useState } from 'react';
import {
  Card, Input, Button, Space, message,
} from 'antd';
import { InfoCircleOutlined } from '@ant-design/icons';
import { useRequest } from 'ahooks';
import { getGlobalPluginInstance } from '@/services';
import request from '@/services/request';
import { useTranslation } from 'react-i18next';
import yaml from 'js-yaml';

// 全局配置暂由 ai-agent-guard 的全局插件实例承载：proxy-wasm 插件只能读取自身的
// WasmPlugin 配置，插件之间无法共享配置源，因此这里写的是该插件的 defaultConfig(global) 层，
// 页面文案必须如实说明生效范围，不能宣称“网关级全局”。
const PLUGIN_NAME = 'ai-agent-guard';

const auditPut = (params: any, summary: string) => request.put(
  `/v1/global/plugin-instances/${PLUGIN_NAME}`,
  params,
  { headers: { 'X-Asg-Audit-Summary': encodeURIComponent(summary) } },
);

// 插件侧对无法解析的条目一律按“不可信”处理（fail-safe 忽略），落库后没有回执，
// 用户会误以为已生效。前端先拦一次，避免“配了没效果”的静默失败。
const isValidAddress = (value: string): boolean => {
  const matched = value.match(/^([^/]+)(?:\/(\d{1,3}))?$/);
  if (!matched) return false;
  const ip = matched[1];
  const prefix = matched[2] === undefined ? undefined : Number(matched[2]);
  const v4Parts = ip.split('.');
  const isV4 = v4Parts.length === 4
    && v4Parts.every(part => /^\d{1,3}$/.test(part) && Number(part) <= 255);
  const isV6 = ip.includes(':') && /^[0-9a-fA-F:.]+$/.test(ip) && ip.split(':').length <= 9;
  if (!isV4 && !isV6) return false;
  if (prefix === undefined) return true;
  return prefix <= (isV4 ? 32 : 128);
};

const GlobalConfigPage: React.FC = () => {
  const { t } = useTranslation();
  const [pluginData, setPluginData] = useState<any>(null);
  const [rawConfig, setRawConfig] = useState<string>('');
  const [trustedProxies, setTrustedProxies] = useState<string>('');
  const [initialProxies, setInitialProxies] = useState<string>('');

  const { run: loadConfig, loading } = useRequest(
    () => getGlobalPluginInstance(PLUGIN_NAME),
    {
      manual: true,
      onSuccess: (res) => {
        setPluginData(res);
        const raw = res?.rawConfigurations || '';
        setRawConfig(raw);
        let list: string[] = [];
        if (raw) {
          try {
            const cfg = yaml.load(raw) as any;
            const value = cfg?.identity_trust?.trusted_proxies;
            list = Array.isArray(value) ? value : [];
          } catch {
            // 配置解析失败时保持空列表，保存会基于原始串做增量修改
          }
        }
        const text = list.join('\n');
        setTrustedProxies(text);
        setInitialProxies(text);
      },
      onError: () => {
        message.error(t('globalConfig.loadFailed'));
      },
    },
  );

  useEffect(() => {
    loadConfig();
  }, []);

  const handleSave = async () => {
    try {
      const list = trustedProxies
        .split(/[\n,]/)
        .map(s => s.trim())
        .filter(s => s.length > 0);
      const invalid = list.filter(item => !isValidAddress(item));
      if (invalid.length > 0) {
        message.error(`${t('globalConfig.invalidCidr')}${invalid.join(', ')}`);
        return;
      }
      // 基于原始 YAML 增量修改，保留 session_limits 等其他字段，避免整份覆盖丢配置
      let cfg: any = {};
      if (rawConfig) {
        try {
          cfg = (yaml.load(rawConfig) as any) || {};
        } catch {
          cfg = {};
        }
      }
      cfg.identity_trust = {
        ...(cfg.identity_trust || {}),
        trusted_proxies: list,
      };
      const nextRaw = yaml.dump(cfg);
      const params = { ...pluginData, rawConfigurations: nextRaw };
      delete params.configurations;
      await auditPut(params, t('auditAction.saveGlobalConfigTrustedProxies'));
      setRawConfig(nextRaw);
      setInitialProxies(trustedProxies);
      message.success(t('globalConfig.saveSuccess'));
    } catch {
      message.error(t('globalConfig.saveFailed'));
    }
  };

  return (
    <div style={{ padding: '0 0 24px' }}>
      <Card loading={loading}>
        <div style={{ maxWidth: 700 }}>
          <h4>{t('globalConfig.trustedProxiesTitle')}</h4>
          <div style={{ marginBottom: 6, fontWeight: 500 }}>{t('globalConfig.trustedProxiesLabel')}</div>
          <Input.TextArea
            value={trustedProxies}
            onChange={e => setTrustedProxies(e.target.value)}
            placeholder={t('globalConfig.trustedProxiesPlaceholder')}
            autoSize={{ minRows: 4, maxRows: 10 }}
            disabled={!pluginData}
          />
          <div style={{ marginTop: 6, color: '#999', fontSize: 12 }}>{t('globalConfig.trustedProxiesHint')}</div>

          <div style={{ marginTop: 12, color: '#999', fontSize: 12, display: 'flex', alignItems: 'flex-start', gap: 6 }}>
            <InfoCircleOutlined style={{ marginTop: 3 }} />
            <span>{t('globalConfig.scopeNotice')}</span>
          </div>

          <div style={{ marginTop: 20 }}>
            <Space>
              <Button
                type="primary"
                onClick={handleSave}
                disabled={!pluginData || trustedProxies === initialProxies}
              >
                {t('globalConfig.save')}
              </Button>
            </Space>
          </div>
        </div>
      </Card>
    </div>
  );
};

export default GlobalConfigPage;
