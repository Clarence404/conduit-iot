#!/usr/bin/env bash
# 生成随机口令，建成 Conduit 用的 Secret。用法：bash create-secret.sh [命名空间] [名字]，缺省 conduit conduit-secrets
# 已存在时不改动：口令在数据首次初始化后不能换。两个管理员的初始口令在最后打印一次，首次登录须修改。
# 要用自己的口令，先导出同名环境变量（大写、连字符换下划线），例如 ADMIN_PASSWORD=…；KUBECTL 可指定命令，例如 KUBECTL="k3s kubectl"
set -euo pipefail
NS=${1:-conduit}; NAME=${2:-conduit-secrets}; K=${KUBECTL:-kubectl}
if $K -n "$NS" get secret "$NAME" >/dev/null 2>&1; then echo "Secret $NS/$NAME 已存在，没有改动"; exit 0; fi
rnd() { head -c 64 /dev/urandom | base64 | tr -dc 'a-zA-Z0-9' | head -c "$1"; }
D=$(mktemp -d); trap 'rm -rf -- "$D"' EXIT; umask 077
put() { local v=$1; v=${v//-/_}; v=${v^^}; printf '%s' "${!v:-$2}" > "$D/$1"; }
put postgres-password "$(rnd 32)"
put influx-token "apiv3_$(rnd 48)"
put jwt-secret "$(rnd 48)"
put internal-token "$(rnd 40)"
put transport-mqtt-password "$(rnd 32)"
put emqx-api-key "conduit$(rnd 12)"
put emqx-api-secret "$(rnd 40)"
put emqx-dashboard-password "$(rnd 20)"
put admin-password "$(rnd 14)a1"
put platform-admin-password "$(rnd 14)a1"
# 可选：外部 Redis 或邮件服务器的密码
for k in redis-password smtp-password; do v=${k//-/_}; v=${v^^}; [ -n "${!v:-}" ] && printf '%s' "${!v}" > "$D/$k"; done
$K get namespace "$NS" >/dev/null 2>&1 || $K create namespace "$NS"
args=(); for f in "$D"/*; do args+=("$(basename "$f"): $(base64 < "$f" | tr -d '\n')"); done
{ printf 'apiVersion: v1\nkind: Secret\nmetadata: { name: %s, namespace: %s }\ndata:\n' "$NAME" "$NS"; printf '  %s\n' "${args[@]}"; } | $K create -f -
echo
echo "请另外保管这些口令（恢复到新集群时要用同一份）：$K -n $NS get secret $NAME -o yaml"
echo "租户管理员 admin 的初始口令：$(cat "$D/admin-password")"
echo "平台管理员 sysadmin 的初始口令：$(cat "$D/platform-admin-password")"
