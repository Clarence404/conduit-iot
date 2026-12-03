#!/bin/sh
# 分布式部署包的模板渲染入口：在容器启动时把只读挂载的模板渲染成实际配置，再 exec 组件本身（与 dev 包 EMQX 相同的 sed 做法）。
# 用法：sh /conduit/render.sh [--keep] 模板 输出 [模板 输出 ...] -- 组件命令 [参数...]
#   模板中的 __NAME__ 替换为同名环境变量 NAME 的值；模板用到而环境中没有的变量直接报错退出，不渲染出半成品。
#   --keep：输出文件已存在时不覆盖（Redis / 哨兵会把运行中的主从状态写回配置文件，重启时要保留）。
#   输出文件权限 600（可能含口令或令牌，只给容器内运行组件的用户读）。
# 派生变量（容器有 NODE_ADDR 时计算，供模板使用）：
#   PEER_A / PEER_B  另外两台节点的地址（keepalived 单播对端）
#   REPLICAOF        节点 1 为空，其余为 "replicaof <节点 1 地址> <REDIS_PORT>"（Redis 初始角色）
# 并校验 NODE_ADDR 与 NODE<NODE_ID>_ADDR 一致、三台地址互不相同，防止 .env 填错导致节点自认为别的节点。
set -eu

die() { echo "render: $*" >&2; exit 1; }

keep=0
if [ "${1:-}" = "--keep" ]; then keep=1; shift; fi

if [ -n "${NODE_ADDR:-}" ]; then
  : "${NODE_ID:?render: 缺少 NODE_ID}"
  case "$NODE_ID" in 1|2|3) ;; *) die "NODE_ID 只能是 1、2、3（实际 $NODE_ID）" ;; esac
  expect="$(printenv "NODE${NODE_ID}_ADDR" || true)"
  [ "$expect" = "$NODE_ADDR" ] || die "NODE_ADDR（$NODE_ADDR）与 NODE${NODE_ID}_ADDR（$expect）不一致"
  peers=""
  for a in "${NODE1_ADDR:?}" "${NODE2_ADDR:?}" "${NODE3_ADDR:?}"; do
    [ "$a" = "$NODE_ADDR" ] || peers="$peers $a"
  done
  # shellcheck disable=SC2086
  [ "$(echo $peers | wc -w)" -eq 2 ] || die "NODE1_ADDR / NODE2_ADDR / NODE3_ADDR 必须互不相同"
  PEER_A="$(echo $peers | cut -d' ' -f1)"
  PEER_B="$(echo $peers | cut -d' ' -f2)"
  if [ "$NODE_ID" = 1 ]; then REPLICAOF=""; else REPLICAOF="replicaof $NODE1_ADDR ${REDIS_PORT:-}"; fi
  export PEER_A PEER_B REPLICAOF
fi

# sed 替换串转义：分隔符 |、& 与反斜杠
esc() { printf '%s' "$1" | sed 's/[&|\\]/\\&/g'; }

old_umask="$(umask)"
umask 077
while [ $# -gt 0 ] && [ "$1" != "--" ]; do
  [ $# -ge 2 ] || die "模板与输出必须成对出现"
  tpl="$1"; out="$2"; shift 2
  [ -r "$tpl" ] || die "读不到模板 $tpl"
  if [ "$keep" = 1 ] && [ -e "$out" ]; then
    echo "render: 保留已有的 $out（要按当前 .env 重新渲染，先删除它）"
    continue
  fi
  sedf="$(mktemp)"
  for k in $(grep -o '__[A-Z0-9_]*__' "$tpl" | sort -u); do
    name="${k#__}"; name="${name%__}"
    v="$(printenv "$name")" || die "$tpl 需要环境变量 $name"
    printf 's|%s|%s|g\n' "$k" "$(esc "$v")" >> "$sedf"
  done
  sed -f "$sedf" "$tpl" > "$out.tmp"
  rm -f "$sedf"
  mv "$out.tmp" "$out"
  echo "render: $tpl -> $out"
done
[ "${1:-}" = "--" ] || die "缺少 -- 与组件命令"
shift
[ $# -gt 0 ] || die "缺少组件命令"
umask "$old_umask"
exec "$@"
