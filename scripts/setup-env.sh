#!/usr/bin/env bash
# OWC 开发环境定位脚本（Linux/macOS，bash）
# 用法: source scripts/setup-env.sh
# 探测顺序: OWC_JAVA_HOME → JAVA_HOME(需 21) → 工作区 .owc-tools → sdkman → 常见安装路径
set -u

WS_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

is_java21() {
  [ -x "$1/bin/java" ] && "$1/bin/java" -version 2>&1 | grep -q '"21\.'
}

detect_jdk() {
  if [ -n "${OWC_JAVA_HOME:-}" ] && is_java21 "$OWC_JAVA_HOME"; then
    JAVA_HOME="$OWC_JAVA_HOME"; return 0
  fi
  if [ -n "${JAVA_HOME:-}" ] && is_java21 "$JAVA_HOME"; then
    return 0
  fi
  local d
  for d in "$WS_ROOT"/../.owc-tools/jdk-21*/Contents/Home "$WS_ROOT"/../.owc-tools/jdk-21* \
           "$WS_ROOT"/.owc-tools/jdk-21*/Contents/Home "$WS_ROOT"/.owc-tools/jdk-21*; do
    if is_java21 "$d"; then JAVA_HOME="$d"; return 0; fi
  done
  if [ -d "$HOME/.sdkman/candidates/java" ]; then
    for d in "$HOME"/.sdkman/candidates/java/21*; do
      if is_java21 "$d"; then JAVA_HOME="$d"; return 0; fi
    done
  fi
  for d in /usr/lib/jvm/java-21* /Library/Java/JavaVirtualMachines/*21*/Contents/Home; do
    if is_java21 "$d"; then JAVA_HOME="$d"; return 0; fi
  done
  return 1
}

detect_maven() {
  if [ -n "${OWC_MAVEN_HOME:-}" ] && [ -x "$OWC_MAVEN_HOME/bin/mvn" ]; then
    MAVEN_HOME="$OWC_MAVEN_HOME"; return 0
  fi
  if [ -n "${MAVEN_HOME:-}" ] && [ -x "$MAVEN_HOME/bin/mvn" ]; then
    return 0
  fi
  local d
  for d in "$WS_ROOT"/../.owc-tools/apache-maven-* "$WS_ROOT"/.owc-tools/apache-maven-*; do
    if [ -x "$d/bin/mvn" ]; then MAVEN_HOME="$d"; return 0; fi
  done
  for d in /usr/share/maven /opt/maven "$HOME"/apache-maven-*; do
    if [ -x "$d/bin/mvn" ]; then MAVEN_HOME="$d"; return 0; fi
  done
  return 1
}

if ! detect_jdk; then
  echo "ERROR: 未找到 JDK 21。请安装 Temurin 21 并设置 OWC_JAVA_HOME 或 JAVA_HOME。" >&2
  echo "       下载: https://adoptium.net/temurin/releases/?version=21" >&2
  return 1 2>/dev/null || exit 1
fi
if ! detect_maven; then
  echo "ERROR: 未找到 Maven 3.9+。请安装并设置 OWC_MAVEN_HOME 或 MAVEN_HOME。" >&2
  echo "       下载: https://maven.apache.org/download.cgi" >&2
  return 1 2>/dev/null || exit 1
fi

export JAVA_HOME
export MAVEN_HOME
export PATH="$JAVA_HOME/bin:$MAVEN_HOME/bin:$PATH"
echo "OWC env ready: JAVA_HOME=$JAVA_HOME"
echo "                MAVEN_HOME=$MAVEN_HOME"
