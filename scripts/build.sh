#!/usr/bin/env bash
# OWC 统一构建脚本（Linux/macOS）：定位环境 + mvn clean verify
set -euo pipefail
WS_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$WS_ROOT/scripts/setup-env.sh"
cd "$WS_ROOT"
echo "== OWC build: mvn clean verify $* =="
exec mvn clean verify "$@"
