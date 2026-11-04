#!/usr/bin/env bash
# 下载内置运行时（Linux x86-64 JRE 21）到 vendor/jre/，供 pack.js 打进交付包。
#
# 【为什么需要这个脚本】
# 交付现场可能是：无外网 + 本机所有镜像的 Java 都是 1.8 + 宿主机没装 JDK 21。
# 那种机器上容器模式（要拉基础镜像）与直连模式（要 Java 21）会同时堵死。
# 把一份 JRE 打进包（+50 MB）是唯一能让它装起来的办法。
#
# 打包机需要外网才能下载；下载一次后缓存复用，后续打包不再联网。
#
# 用法：
#   bash tools/fetch-jre.sh           # 没有就下载
#   bash tools/fetch-jre.sh --force   # 强制重下
set -eu
cd "$(dirname "${BASH_SOURCE[0]}")/.."

JRE_VER="21.0.13"
JRE_NAME="OpenJDK21U-jre_x64_linux_hotspot_21.0.13_9.tar.gz"
# 官方 SHA256（取自 Adoptium API），用于确认下到的是真东西而不是半截文件
JRE_SHA="a535a1df9c6284d9618872984e026ae0352d1f7e9e0605425c0e6114f47351dd"
DEST="vendor/jre"
OUT="$DEST/$JRE_NAME"

FORCE="no"
[ "${1:-}" = "--force" ] && FORCE="yes"

mkdir -p "$DEST"

if [ -f "$OUT" ] && [ "$FORCE" = "no" ]; then
  echo "已存在：$OUT（要重下加 --force）"
  exit 0
fi

# 多个源按顺序试：清华镜像在国内最快；GitHub 与 java.net 兜底。
URLS="
https://mirrors.tuna.tsinghua.edu.cn/Adoptium/21/jre/x64/linux/$JRE_NAME
https://mirrors.huaweicloud.com/adoptium/21/jre/x64/linux/$JRE_NAME
https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13%2B9/$JRE_NAME
"

downloader=""
if command -v curl >/dev/null 2>&1; then
  downloader="curl"
elif command -v wget >/dev/null 2>&1; then
  downloader="wget"
else
  echo "缺少 curl / wget，无法下载。请在能联网的机器上下载后放到 $OUT" >&2
  echo "  $JRE_NAME" >&2
  exit 1
fi

tmp="$OUT.part"
for u in $URLS; do
  echo "尝试：$u"
  rm -f "$tmp"
  if [ "$downloader" = "curl" ]; then
    curl -fL --connect-timeout 20 --max-time 600 -o "$tmp" "$u" 2>/dev/null || continue
  else
    wget -q -T 20 -t 2 -O "$tmp" "$u" || continue
  fi
  # 大小先粗筛：官方 52181297 字节，差太多就是下错了（比如拿成了 HTML 错误页）
  sz="$(wc -c < "$tmp" 2>/dev/null | tr -d ' ')"
  if [ "${sz:-0}" -lt 40000000 ]; then
    echo "  文件只有 ${sz:-0} 字节，明显不对，换下一个源"
    continue
  fi
  got="$(sha256sum "$tmp" 2>/dev/null | cut -d' ' -f1)"
  if [ "$got" != "$JRE_SHA" ]; then
    echo "  sha256 不符（期望 $JRE_SHA，实际 ${got:-空}），换下一个源"
    continue
  fi
  mv -f "$tmp" "$OUT"
  echo "下载完成：$OUT"
  echo "sha256 校验通过"
  echo
  echo "接着打包即可：node tools/pack.js（会自动把 jre/ 放进交付包）"
  exit 0
done

rm -f "$tmp"
echo "所有源都失败。请在能联网的机器上下载后手工放到：$OUT" >&2
echo "  文件名：$JRE_NAME" >&2
echo "  期望 sha256：$JRE_SHA" >&2
exit 1
