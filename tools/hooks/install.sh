#!/bin/sh
# 安装 git 钩子。只用本地钩子，不依赖 husky 等外部工具。
#
# 用法：sh tools/hooks/install.sh
#
# 【为什么钩子要放在 tools/hooks/ 而不是直接写 .git/hooks/】
# .git/hooks 不受版本控制，换机器、重新 clone 就丢了，而且没人知道它曾经存在过。
# 源码放在 tools/hooks/ 里，安装脚本负责复制——这样钩子本身也能被评审、被 diff。
#
# 【注意：钩子只在本机生效】
# git 不提供"服务端强制"的免费方案（GitHub 需 Pro 才能用 push rules）。
# 因此钩子是"减少手滑"，不是"保证不泄漏"。真正的底线仍是推送前跑
# node tools/check-all.js，以及不要直接把院内地址写进文档。

set -e

REPO_ROOT=$(git rev-parse --show-toplevel) || {
    echo "install: 不在 git 仓库内" >&2
    exit 1
}
cd "$REPO_ROOT"

SRC="tools/hooks/pre-commit"
DST=".git/hooks/pre-commit"

[ -f "$SRC" ] || { echo "install: 缺少 $SRC" >&2; exit 1; }

if [ -f "$DST" ]; then
    # 已存在则先备份，避免覆盖掉别人本地自定的钩子
    cp "$DST" "$DST.bak.$(date +%Y%m%d%H%M%S)"
    echo "已有 pre-commit，已备份为 $(basename "$DST").bak.*"
fi

cp "$SRC" "$DST"
chmod +x "$DST"

echo "已安装 $DST"
echo "  验证：node tools/scan-secrets.js --staged"
echo "  跳过：PRE_COMMIT_SKIP_SECRETS=1 git commit ..."
