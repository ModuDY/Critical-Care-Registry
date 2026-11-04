#!/bin/sh
# 扫本机所有 JVM，找出 Java 21（或记录各版本）。
#
# 为什么单独成脚本：
#   现场常有多个 JDK —— 系统自带 8/11，而 21 装在某台机器上却没进 PATH，
#   于是 `java -version` 永远显示 8，看起来像「本机没有 21」。
#   实际只需把这个路径指给 install.sh 即可走直连，不必装 Docker 镜像。
#
# 用法：
#   sh find-java21.sh              # 列出所有 JVM 及其版本
#   sh find-java21.sh --path       # 只输出那个 Java 21 的绝对路径（供脚本取值）
#
# 退出码：0 找到 21；1 没找到
set -u

ONLY_PATH="no"
[ "${1:-}" = "--path" ] && ONLY_PATH="yes"

# 版本判定必须认得 "1.8.0_202" 这种老格式：主版本号在第二段。
java_major() {
  _raw="$("$1" -version 2>&1 | head -1)"
  _ver="$(printf '%s' "$_raw" | sed -n 's/.*"\([^"]*\)".*/\1/p')"
  [ -n "$_ver" ] || { printf ''; return 1; }
  _first="${_ver%%.*}"
  if [ "$_first" = "1" ]; then
    _rest="${_ver#*.}"; _first="${_rest%%.*}"
  fi
  case "$_first" in ''|*[!0-9]*) printf ''; return 1 ;; esac
  printf '%s' "$_first"
}

found=""
# 候选来源：PATH 上的 java + 常见安装目录 + JAVA_HOME
{
  command -v java 2>/dev/null
  [ -n "${JAVA_HOME:-}" ] && printf '%s/bin/java\n' "$JAVA_HOME"
  # 通配符不匹配时字面量会保留，故逐个判 -x
  for p in /usr/lib/jvm/*/bin/java /usr/java/*/bin/java /opt/*/bin/java \
           /opt/*/*/bin/java /usr/local/*/bin/java /data/*/bin/java \
           /home/*/*/bin/java /root/*/bin/java; do
    [ -x "$p" ] && printf '%s\n' "$p"
  done
} 2>/dev/null | while IFS= read -r j; do
  [ -n "$j" ] || continue
  [ -x "$j" ] || continue
  major="$(java_major "$j" 2>/dev/null)"
  [ -n "$major" ] || continue
  # 按「设备号:inode」去重：同一份 JVM 常被多个路径/软链指到
  # （/usr/bin/java、/etc/alternatives/java、JAVA_HOME/bin/java 三者实为同一文件），
  # 只按字符串去重会输出三遍。
  key="$(ls -ln "$j" 2>/dev/null | awk '{print $5"-"$6}')"
  printf '%s\t%s\t%s\n' "$major" "${key:-$j}" "$j"
done | sort -u -k1,2 > /tmp/.ccr_javm_list.$$

if [ "$ONLY_PATH" = "yes" ]; then
  hit="$(awk -F'\t' '$1>=21 {print $3; exit}' /tmp/.ccr_javm_list.$$ 2>/dev/null)"
  rm -f /tmp/.ccr_javm_list.$$ 2>/dev/null || true
  if [ -n "$hit" ]; then
    printf '%s\n' "$hit"
    exit 0
  fi
  exit 1
fi

if [ ! -s /tmp/.ccr_javm_list.$$ ]; then
  rm -f /tmp/.ccr_javm_list.$$ 2>/dev/null || true
  echo "未发现任何可执行的 JVM。若确实没装 JDK，就只能在别的机器上构建镜像"
  echo "（或把 JDK 21 的 tar 拷进来解压，再用 JAVA_CMD 指过去）。"
  exit 1
fi

echo "本机发现的 JVM（版本 -> 路径）："
awk -F'\t' '{printf "  Java %-3s %s\n", $1, $3}' /tmp/.ccr_javm_list.$$

hit="$(awk -F'\t' '$1>=21 {print $3; exit}' /tmp/.ccr_javm_list.$$ 2>/dev/null)"
rm -f /tmp/.ccr_javm_list.$$ 2>/dev/null || true

echo
if [ -n "$hit" ]; then
  echo "找到满足要求的 Java：$hit"
  echo
  echo "可以直接走直连（不需要任何 Docker 镜像）："
  echo "  bash install.sh --direct JAVA_CMD=$hit"
  exit 0
fi

echo "本机没有任何 Java 21 或更高版本。"
echo "两条路："
echo "  a) 把 JDK 21 的 tar.gz 拷进来，解压后用它，不必装到系统路径："
echo "       tar -xzf jdk-21*.tar.gz -C /opt"
echo "       bash install.sh --direct JAVA_CMD=/opt/jdk-21*/bin/java"
echo "  b) 在有外网的机器上导出基础镜像，docker load 进来后 bash build-image.sh"
exit 1
