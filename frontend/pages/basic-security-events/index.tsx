/**
 * 基础安全事件页（菜单：日志与审计 → 基础安全事件）
 *
 * 收「基础安全」菜单下两个插件产生的事件：WAF 攻击（waf_block / waf_detect）、
 * 请求拦截（keyword_block / keyword_filter）。视图与 AI 安全事件共用。
 */
import React from 'react';
import SecurityEventsView from '@/components/security-events-view';

const BasicSecurityEventsPage: React.FC = () => <SecurityEventsView scope="basic" />;

export default BasicSecurityEventsPage;
