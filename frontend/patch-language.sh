#!/bin/bash
# patch-language.sh：post-brand 语言切换按钮重做（在 patch-topbar.sh 之后执行，幂等）
# 作用：顶栏 / 登录页 / init 页共用的 LanguageDropdown 目前只剩裸文字（brand.patch 改坏了类名），
#       这里整体替换为「语言拨片」按钮：描边胶囊与 .asg-topbar-entry 同族，轨道滑块指示当前语言，
#       实底 #23244c + 灰白高亮（无彩色强调），三种宿主背景均可读。
# 用法: bash patch-language.sh [console 仓库目录]
set -euo pipefail
CON=${1:-/home/wnt/ASG/AISecGw-console}
DIR=$CON/frontend/src/components/LanguageDropdown
TSX=$DIR/index.tsx
CSS=$DIR/index.module.css

if [ ! -f "$TSX" ] || [ ! -f "$CSS" ]; then
    echo "!! LanguageDropdown component not found under $DIR" >&2
    exit 1
fi

if grep -q 'asg-lang-switch' "$TSX" && grep -q 'asg-lang-switch.asg-lang-switch.asg-lang-switch:hover' "$CSS"; then
    echo "  SKIP: language switch already patched"
else
    cat > "$TSX" <<'TSXEOF'
import { GlobalOutlined } from '@ant-design/icons';
import React, { useCallback } from 'react';
import { useTranslation } from 'react-i18next';
import styles from './index.module.css';

// eslint-disable-next-line @typescript-eslint/no-empty-interface
interface LanguageDropdownProps {}

const LANGUAGE_OPTIONS = [
  { key: 'zh', code: 'zh-CN', label: '中' },
  { key: 'en', code: 'en-US', label: 'EN' },
];

const LanguageDropdown: React.FC<LanguageDropdownProps> = () => {
  const { t, i18n } = useTranslation();
  const isEnglish = (i18n.language || '').toLowerCase().startsWith('en');
  const currentKey = isEnglish ? 'en' : 'zh';

  const handleSwitchLanguage = useCallback(() => {
    const target = LANGUAGE_OPTIONS.find((opt) => opt.key !== currentKey) || LANGUAGE_OPTIONS[0];
    i18n.changeLanguage(target.code);
    localStorage.setItem('i18nextLng', target.code);
  }, [currentKey, i18n]);

  return (
    <button
      type="button"
      className={styles['asg-lang-switch']}
      data-lang={currentKey}
      aria-label={t('asgTopbar.languageSwitch', '切换中英文')}
      title={t('asgTopbar.languageSwitch', '切换中英文')}
      onClick={handleSwitchLanguage}
    >
      <GlobalOutlined className={styles['lang-icon']} />
      <span className={styles.track} aria-hidden="true">
        <span className={styles.thumb} />
        {LANGUAGE_OPTIONS.map((opt) => (
          <span
            key={opt.key}
            className={`${styles.option} ${opt.key === currentKey ? styles.active : ''}`}
          >
            {opt.label}
          </span>
        ))}
      </span>
    </button>
  );
};

export default LanguageDropdown;
TSXEOF

    cat > "$CSS" <<'CSSEOF'
/* 语言切换按钮：顶栏「语言拨片」，与 .asg-topbar-entry 同族描边胶囊。
   实底 #23244c 保证在顶栏深蓝、登录页深色渐变、init 浅色页三种宿主背景上都可读；
   当前语言由浅灰滑块 + 白色文字指示，不用彩色强调，点击整枚按钮切到另一语言。 */
.asg-lang-switch {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 30px;
  padding: 0 5px 0 8px;
  margin: 0;
  box-sizing: border-box;
  border: 1px solid rgba(205, 208, 226, 0.35);
  border-radius: 15px;
  background-color: #23244c;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.28);
  color: #cdd0e2;
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  cursor: pointer;
  user-select: none;
  appearance: none;
  -webkit-appearance: none;
  transition: color 0.2s, border-color 0.2s, background-color 0.2s, box-shadow 0.2s,
    transform 0.12s;
}

.asg-lang-switch:hover,
.asg-lang-switch:focus-visible {
  border-color: rgba(205, 208, 226, 0.7);
  color: #ffffff;
}

.asg-lang-switch:focus-visible {
  outline: 2px solid #cdd0e2;
  outline-offset: 2px;
}

.asg-lang-switch:active {
  transform: scale(0.97);
}

.asg-lang-switch .lang-icon {
  font-size: 13px;
  color: #cdd0e2;
  transition: color 0.2s;
}

/* 覆盖 layout.module.css 对 .ant-pro-global-header .anticon / :hover 的 !important 规则（该规则与语言按钮 CSS 同为 4 级特异性且更靠后，需提到 5 级） */
.asg-lang-switch.asg-lang-switch.asg-lang-switch:hover .lang-icon,
.asg-lang-switch.asg-lang-switch.asg-lang-switch:focus-visible .lang-icon {
  color: #ffffff !important;
}

.asg-lang-switch .track {
  position: relative;
  display: inline-flex;
  align-items: center;
  height: 22px;
  border-radius: 11px;
  background-color: rgba(205, 208, 226, 0.12);
}

.asg-lang-switch .thumb {
  position: absolute;
  top: 0;
  left: 0;
  width: 30px;
  height: 22px;
  border-radius: 11px;
  background-color: rgba(205, 208, 226, 0.22);
  box-shadow: inset 0 0 0 1px rgba(205, 208, 226, 0.45);
  transition: transform 0.22s cubic-bezier(0.4, 0, 0.2, 1);
}

.asg-lang-switch[data-lang='en'] .thumb {
  transform: translateX(30px);
}

.asg-lang-switch .option {
  position: relative;
  z-index: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 22px;
  font-size: 13px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: rgba(205, 208, 226, 0.55);
  transition: color 0.2s;
}

.asg-lang-switch .option.active {
  color: #ffffff;
}

@media (prefers-reduced-motion: reduce) {
  .asg-lang-switch,
  .asg-lang-switch .lang-icon,
  .asg-lang-switch .thumb,
  .asg-lang-switch .option {
    transition: none;
  }
}
CSSEOF

    echo "  [ok] rewrite LanguageDropdown to asg-lang-switch pill"
fi

echo "===== patch-language.sh DONE ====="
