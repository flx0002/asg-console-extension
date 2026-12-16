#!/bin/bash
# patch-footer.sh：页脚布局与登录页页脚可见性修复（在 patch-language.sh 之后执行，幂等）
# 作用：
#   1) console global.css：ProLayout 容器改 flex 列 + min-height:100vh，内容区 flex:1 0 auto
#      替换硬编码 calc(100vh - 56px - 124px)；短页页脚贴底、长页页脚在内容末尾（Sticky Footer）
#   2) login/index.module.css：.login-footer 块补 color:#d9d9d9（原为默认黑字叠 #000 背景不可见）
# 用法: bash patch-footer.sh [console 仓库目录]
set -euo pipefail
CON=${1:-/home/wnt/ASG/AISecGw-console}
G="$CON/frontend/src/global.css"
L="$CON/frontend/src/pages/login/index.module.css"
[ -f "$G" ] || { echo "FATAL: $G 不存在"; exit 1; }
[ -f "$L" ] || { echo "FATAL: $L 不存在"; exit 1; }

python3 - "$G" <<'PYEOF'
import sys
p = sys.argv[1]
s = open(p, encoding='utf-8').read()

container_rule = (
    ".ant-pro .ant-pro-layout .ant-pro-layout-container {\n"
    "  display: flex;\n"
    "  flex-direction: column;\n"
    "  min-height: 100vh;\n"
    "}\n"
)
if container_rule in s:
    print('  SKIP: global.css footer layout already patched')
    sys.exit(0)

old = (
    ".ant-pro .ant-pro-layout .ant-pro-layout-container .ant-pro-layout-content {\n"
    "  background: #f0f2f5;\n"
    "  min-height: calc(100vh - 56px - 124px);\n"
    "}\n"
)
new = (
    container_rule +
    ".ant-pro .ant-pro-layout .ant-pro-layout-container .ant-pro-layout-content {\n"
    "  background: #f0f2f5;\n"
    "  flex: 1 0 auto;\n"
    "  min-height: 0;\n"
    "}\n"
)
if s.count(old) != 1:
    raise SystemExit('FATAL: global.css anchor not found or not unique '
                     '(expect content rule with min-height: calc(100vh - 56px - 124px))')
s = s.replace(old, new, 1)
open(p, 'w', encoding='utf-8').write(s)
print('  OK patched global.css (container flex column + content flex:1 0 auto)')
PYEOF

python3 - "$L" <<'PYEOF2'
import re
import sys
p = sys.argv[1]
s = open(p, encoding='utf-8').read()

marker = 'ASG_FOOTER_COLOR'
if marker in s:
    print('  SKIP: login footer color already patched')
    sys.exit(0)

start = s.find('.login-footer {')
if start == -1:
    raise SystemExit('FATAL: .login-footer block not found in login/index.module.css')
end = s.find('\n}', start)
if end == -1:
    raise SystemExit('FATAL: .login-footer block end not found in login/index.module.css')
block = s[start:end]
# 按行首独立 color 属性判断（不能直接搜 'color:'，会被 background-color: 误命中）
if re.search(r'(?m)^\s*color\s*:', block):
    print('  SKIP: .login-footer already has color')
    sys.exit(0)

nl = s.find('\n', start) + 1
insert = '  color: #d9d9d9; /* %s: login footer 文字色（黑底不可见修复） */\n' % marker
s = s[:nl] + insert + s[nl:]
open(p, 'w', encoding='utf-8').write(s)
print('  OK patched login/index.module.css (.login-footer color: #d9d9d9)')
PYEOF2

echo "===== patch-footer.sh DONE ====="
