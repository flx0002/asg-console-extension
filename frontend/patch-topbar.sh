#!/bin/bash
# patch-topbar.sh：post-brand 顶栏改造（在 brand-apply.sh 之后执行，幂等，支持旧「保存」按钮升级）
# 作用：右上角隐藏 Navbar（官网/文档/企业版/开发者/博客/下载/Github），改为「备份与恢复」入口跳转 /config-versions
# 用法: bash patch-topbar.sh [console 仓库目录]
set -euo pipefail
CON=${1:-/home/wnt/ASG/AISecGw-console}
L=$CON/frontend/src/pages/layout.tsx
CSS=$CON/frontend/src/pages/layout.module.css
python3 - "$L" "$CSS" <<'PYEOF'
import sys
p, css_p = sys.argv[1], sys.argv[2]
s = open(p, encoding='utf-8').read()

if 'asgTopbar.backupRestore' in s:
    print('  SKIP: topbar already patched (backupRestore)')
else:
    changed = False

    # 1) antd import：新入口为 Link(a) 本身，不再用 Button；移除旧补丁加的 Button
    old_imp = "import { Button, ConfigProvider, Result } from 'antd';"
    if old_imp in s:
        s = s.replace(old_imp, "import { ConfigProvider, Result } from 'antd';", 1)
        changed = True
        print('  [ok] drop unused Button import')

    # 2) 移除 Navbar import（顶栏整体隐藏后不再引用）
    nav_imp = "import Navbar from '@/components/Navbar';\n"
    if nav_imp in s:
        s = s.replace(nav_imp, '', 1)
        changed = True
        print('  [ok] remove Navbar import')

    # 3) 入口图标 HistoryOutlined
    icons_imp = "import { HistoryOutlined } from '@ant-design/icons';\n"
    if icons_imp not in s:
        anchor = "import { useTranslation } from 'react-i18next';\n"
        if anchor not in s:
            raise SystemExit('!! react-i18next import not found — layout.tsx structure changed?')
        s = s.replace(anchor, anchor + icons_imp, 1)
        changed = True
        print('  [ok] add HistoryOutlined import')

    # 4) rightContentRender 入口：旧「保存」按钮升级 / 干净 fork 的 <Navbar /> 替换
    #    旧按钮行按特征匹配（历史构建里先后出现过 '保存' / '保 存' 两种写法）
    entry_lines = [
        "            <Link to=\"/config-versions\" className=\"asg-topbar-entry\">\n",
        "              <HistoryOutlined />\n",
        "              <span>{t('asgTopbar.backupRestore', '备份与恢复')}</span>\n",
        "            </Link>\n",
    ]
    old_block = (
        "          <div style={{ display: 'flex', alignItems: 'center' }}>\n"
        "            <Navbar />\n"
    )
    lines = s.splitlines(keepends=True)
    save_idx = None
    for i, line in enumerate(lines):
        if 'to="/config-versions"' in line and 'asgTopbar.saveSnapshot' in line:
            save_idx = i
            break
    if save_idx is not None:
        lines[save_idx:save_idx + 1] = entry_lines
        s = ''.join(lines)
        changed = True
        print('  [ok] upgrade save button to backup-restore entry')
    elif old_block in s:
        entry_block = (
            "          <div style={{ display: 'flex', alignItems: 'center' }}>\n"
            + ''.join(entry_lines)
        )
        s = s.replace(old_block, entry_block, 1)
        changed = True
        print('  [ok] replace Navbar with backup-restore entry')
    else:
        raise SystemExit('!! rightContentRender block not found — layout.tsx structure changed?')

    if changed:
        open(p, 'w', encoding='utf-8').write(s)
        print('  topbar patched')

# 5) 入口样式：顶栏唯一描边胶囊入口，配色取顶栏既有 token（#cdd0e2，无彩色强调）
css = open(css_p, encoding='utf-8').read()
block = (
    "\n"
    "  .asg-topbar-entry {\n"
    "    display: inline-flex;\n"
    "    align-items: center;\n"
    "    gap: 6px;\n"
    "    height: 28px;\n"
    "    padding: 0 12px;\n"
    "    margin-right: 6px;\n"
    "    border: 1px solid rgba(205, 208, 226, 0.35);\n"
    "    border-radius: 14px;\n"
    "    color: #cdd0e2;\n"
    "    font-size: 13px;\n"
    "    font-weight: 500;\n"
    "    line-height: 1;\n"
    "    white-space: nowrap;\n"
    "    text-decoration: none;\n"
    "    transition: color 0.2s, border-color 0.2s, background-color 0.2s;\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:hover,\n"
    "  .asg-topbar-entry:focus-visible {\n"
    "    color: #ffffff;\n"
    "    border-color: rgba(205, 208, 226, 0.7);\n"
    "    background-color: rgba(205, 208, 226, 0.12);\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:hover .anticon,\n"
    "  .asg-topbar-entry:focus-visible .anticon {\n"
    "    color: #ffffff !important;\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:focus-visible {\n"
    "    outline: 2px solid #cdd0e2;\n"
    "    outline-offset: 2px;\n"
    "  }\n"
)
old_block = (
    "\n"
    "  .asg-topbar-entry {\n"
    "    display: inline-flex;\n"
    "    align-items: center;\n"
    "    gap: 6px;\n"
    "    height: 28px;\n"
    "    padding: 0 12px;\n"
    "    margin-right: 6px;\n"
    "    border: 1px solid rgba(205, 208, 226, 0.35);\n"
    "    border-radius: 14px;\n"
    "    color: #cdd0e2;\n"
    "    font-size: 13px;\n"
    "    font-weight: 500;\n"
    "    line-height: 1;\n"
    "    white-space: nowrap;\n"
    "    text-decoration: none;\n"
    "    transition: color 0.2s, border-color 0.2s, background-color 0.2s;\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:hover,\n"
    "  .asg-topbar-entry:focus-visible {\n"
    "    color: #00fbf9;\n"
    "    border-color: #00fbf9;\n"
    "    background-color: rgba(0, 251, 249, 0.08);\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:hover .anticon,\n"
    "  .asg-topbar-entry:focus-visible .anticon {\n"
    "    color: #00fbf9 !important;\n"
    "  }\n"
    "\n"
    "  .asg-topbar-entry:focus-visible {\n"
    "    outline: 2px solid #00fbf9;\n"
    "    outline-offset: 2px;\n"
    "  }\n"
)
if '.asg-topbar-entry' not in css:
    idx = css.rfind('}')
    if idx == -1:
        raise SystemExit('!! layout.module.css has no closing brace — structure changed?')
    css = css[:idx] + block + css[idx:]
    open(css_p, 'w', encoding='utf-8').write(css)
    print('  [ok] inject .asg-topbar-entry style')
elif old_block in css:
    css = css.replace(old_block, block, 1)
    open(css_p, 'w', encoding='utf-8').write(css)
    print('  [ok] restyle .asg-topbar-entry hover to neutral (no cyan)')
else:
    print('  SKIP: topbar entry style already present')
PYEOF
echo "===== patch-topbar.sh DONE ====="
