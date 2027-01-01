#!/bin/sh
# OWC 容器入口：准备运行目录 → exec owc。
# 用法：
#   （无参数）               → owc run（默认；Dockerfile CMD ["run"] 等价）
#   owc run --port 8080 ...  → 去掉前缀 owc 后透传
#   run --port 8080 ...      → 透传
#   --port 8080 ...          → 隐式 run（直接给 bootstrap 参数）
#   start|stop|status|...    → 透传给 bin/owc（容器内一般只用 run）
set -eu

OWC_HOME="${OWC_HOME:-/opt/owc}"
export OWC_HOME

# 可写目录（挂载卷后可能是空卷）
mkdir -p "$OWC_HOME/logs" "$OWC_HOME/work" "$OWC_HOME/temp" "$OWC_HOME/apps" 2>/dev/null || true

# 首次运行提示：管理面用户未初始化（健康检查仍可用；管理 API 需要 token）
if [ ! -f "$OWC_HOME/conf/mgmt-users" ] && [ "${OWC_SKIP_ADMIN_HINT:-0}" != "1" ]; then
  echo "[owc] note: management users not initialised. Create one with:" >&2
  echo "[owc]   docker exec -it <container> /opt/owc/bin/owc-cli user-add --name admin --roles admin" >&2
  echo "[owc] (or mount a pre-generated conf/mgmt-users; see docs/deployment/docker.md)" >&2
fi

# 归一化参数：无参数 → run；`owc ...` 去前缀；直接以 `-` 开头的 bootstrap 参数 → 补 run。
case "${1:-}" in
  "")
    set -- run
    ;;
  owc)
    shift
    if [ "$#" -eq 0 ]; then
      set -- run
    elif [ "${1#-}" != "$1" ]; then
      set -- run "$@"
    fi
    ;;
  -*)
    set -- run "$@"
    ;;
esac

exec "$OWC_HOME/bin/owc" "$@"
