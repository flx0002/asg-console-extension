/**
 * AI 安全事件页（菜单：日志与审计 → AI安全事件）
 *
 * 视图本体在 components/security-events-view.tsx，与「基础安全事件」页共用一份实现：
 * 同一份 MySQL 查询结果，按业务场景归组切页（AI 安全：提示注入/内容合规/PII 泄露/数据脱敏）。
 */
import React from 'react';
import SecurityEventsView from '@/components/security-events-view';

const AiSecurityEventsPage: React.FC = () => <SecurityEventsView scope="ai" />;

export default AiSecurityEventsPage;
