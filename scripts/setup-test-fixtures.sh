#!/usr/bin/env bash
# 获取并校验基准对照夹具（Apache Tomcat 发行包）——仅测试/基准环境使用，不进入依赖树与发行包。
# 用法：cd owc && bash scripts/setup-test-fixtures.sh
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="$ROOT/test-fixtures/tomcat"
mkdir -p "$DIR"

sha512() {
  if command -v sha512sum >/dev/null 2>&1; then
    sha512sum "$1" | awk '{print $1}'
  else
    shasum -a 512 "$1" | awk '{print $1}'
  fi
}

# path 相对 https://archive.apache.org/dist/
FIXTURES=(
  "tomcat-10/v10.1.63/apache-tomcat-10.1.63.tar.gz"
  "tomcat-11/v11.0.30/apache-tomcat-11.0.30.tar.gz"
)

for rel in "${FIXTURES[@]}"; do
  file="$(basename "$rel")"
  base="${file%.tar.gz}"
  url="https://archive.apache.org/dist/$rel"
  if [ ! -f "$DIR/$file.sha512" ]; then
    echo "[fixture] fetch checksum: $file.sha512"
    curl -fsSL --max-time 120 -o "$DIR/$file.sha512" "$url.sha512"
  fi
  expected="$(awk '{print $1}' "$DIR/$file.sha512")"
  if [ ! -f "$DIR/$file" ] || [ "$(sha512 "$DIR/$file")" != "$expected" ]; then
    echo "[fixture] download (resume if partial): $file"
    curl -fSL -C - --retry 3 --max-time 3600 -o "$DIR/$file" "$url"
  fi
  actual="$(sha512 "$DIR/$file")"
  if [ "$actual" != "$expected" ]; then
    echo "[fixture] SHA-512 MISMATCH for $file: expected=$expected actual=$actual" >&2
    exit 1
  fi
  echo "[fixture] $file sha512 OK"
  if [ ! -d "$DIR/$base" ]; then
    tar xzf "$DIR/$file" -C "$DIR"
    echo "[fixture] extracted $base"
  fi
done

echo "[fixture] Tomcat fixtures ready under $DIR"
