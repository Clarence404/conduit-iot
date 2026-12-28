#!/usr/bin/env bash
# 在 Kubernetes 上从备份恢复。做法与 deploy/backup/restore.sh 相同：先恢复到新库、新目录，再停应用换上，原来的数据改名留着。
#   bash restore.sh [-n 命名空间] [-r 发布名]                      列出备份
#   bash restore.sh … 20261225-140000                              说明将要做什么
#   bash restore.sh … 20261225-140000 --apply [--only db|history]  真正恢复
# 恢复后会看到的现象见 deploy/backup/README.md。KUBECTL 可指定命令，例如 KUBECTL="k3s kubectl"
set -euo pipefail
die() { echo "错误：$*" >&2; exit 1; }
step() { echo "==> $*"; }
NS=conduit REL=conduit AT= ONLY=all APPLY=0; K=${KUBECTL:-kubectl}
while (($#)); do
  case $1 in
    -n) shift; NS=$1 ;; -r) shift; REL=$1 ;; --apply) APPLY=1 ;;
    --only) shift; ONLY=${1:-}; [[ $ONLY == db || $ONLY == history ]] || die "--only 后面写 db 或 history" ;;
    [0-9]*) AT=$1 ;; *) die "不认识的参数 $1" ;;
  esac; shift
done
k() { $K -n "$NS" "$@"; }
one() { k get "$1" -l "app.kubernetes.io/instance=$REL,app.kubernetes.io/component=$2" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true; }
B=$(one deploy backup); [ -n "$B" ] || die "命名空间 $NS 里没有发布 $REL 的备份服务"
inb() { k exec -i "deploy/$B" -- "$@"; }
if [ -z "$AT" ]; then inb backup list; exit 0; fi
[[ $AT =~ ^[0-9]{8}-[0-9]{6}$ ]] || die "时间格式是 20261225-140000"
sql() { inb psql -v ON_ERROR_STOP=1 -qAt "$@"; }
newest() { inb sh -c "ls -1 /backup/$1 2>/dev/null" | sed -n "s/^\([0-9]\{8\}-[0-9]\{6\}\)$2\$/\1/p" | awk -v at="$AT" '$0 <= at' | sort | tail -1; }
DB=$(inb printenv PGDATABASE); OWNER=$(inb printenv BACKUP_DB_OWNER); NOW=$(date +%Y%m%d%H%M%S)
DB_AT= HIST_AT=
if [ "$ONLY" != history ]; then DB_AT=$(newest db '\.dump'); [ -n "$DB_AT" ] || die "没有不晚于 $AT 的数据库备份"; fi
if [ "$ONLY" != db ]; then HIST_AT=$(newest history ''); [ -n "$HIST_AT" ] || die "没有不晚于 $AT 的历史数据备份；只恢复数据库请加 --only db"; fi
REDIS=$(one statefulset redis); INFLUX=$(one statefulset influxdb)
APPS=(); COUNTS=(); for c in simulator transport server; do d=$(one deploy $c); [ -n "$d" ] && APPS+=("$d") && COUNTS+=("$(k get deploy "$d" -o jsonpath='{.spec.replicas}')"); done
if [ -n "$REDIS" ]; then EPOCH=$(k exec "$REDIS-0" -- redis-cli hget conduit:bus:layout epoch | tr -d '\r'); else EPOCH=${REDIS_EPOCH:-}; [ -n "$DB_AT" ] && [ -z "$EPOCH" ] && die "Redis 是外部的：先查 hget conduit:bus:layout epoch，用环境变量 REDIS_EPOCH 传入（没有填 0），恢复后自己删掉 conduit:auth:* 键"; fi
[[ $EPOCH =~ ^[0-9]+$ ]] || EPOCH=0

echo "将要恢复："
[ -n "$DB_AT" ] && echo "  数据库    ← $DB_AT（$(inb cat "/backup/db/$DB_AT.info" 2>/dev/null)）；现在有设备 $(sql -c 'select count(*) from device' 2>/dev/null || echo ?) 台"
[ -n "$HIST_AT" ] && echo "  历史数据  ← $HIST_AT"
echo "  期间停止：${APPS[*]}${HIST_AT:+ $INFLUX}（设备会断开，之后自动重连）；原来的数据改名留着"
if ((!APPLY)); then echo; echo "以上只是说明，什么都没有改。确认后加 --apply 执行。"; exit 0; fi

start() { local i; for i in "${!APPS[@]}"; do k scale deploy "${APPS[$i]}" --replicas="${COUNTS[$i]}" >/dev/null; done; }
trap 'echo; echo "恢复没有完成，见上面的错误。把停掉的服务改回来：$K -n $NS scale deploy <名字> --replicas=<份数>（原来是 ${APPS[*]} = ${COUNTS[*]}）${HIST_AT:+；$K -n $NS scale statefulset $INFLUX --replicas=1}"' ERR
NEW=${DB}_new_$NOW; OLD=${DB}_before_$NOW
if [ -n "$DB_AT" ]; then
  step "把数据库备份恢复到新库 $NEW（应用照常运行）"
  sql -d postgres -c "create database \"$NEW\" owner \"$OWNER\" template template0"
  inb pg_restore --exit-on-error --no-owner --no-privileges --role="$OWNER" -j 4 -d "$NEW" "/backup/db/$DB_AT.dump"
  sql -d "$NEW" -v redis_epoch="$EPOCH" -1 -f /opt/backup/reset-runtime.sql
fi
if [ -n "$HIST_AT" ]; then
  step "把历史数据备份复制到数据卷（应用照常运行）"
  inb bash -euc "mkdir /influx-rw/data-new-$NOW; cp -a /backup/history/$HIST_AT/. /influx-rw/data-new-$NOW/; chown --reference=/influx-rw/data /influx-rw/data-new-$NOW; chmod --reference=/influx-rw/data /influx-rw/data-new-$NOW; sync"
fi
step "停止应用"
for d in "${APPS[@]}"; do k scale deploy "$d" --replicas=0; done
for c in simulator transport server; do k wait --for=delete pod -l "app.kubernetes.io/instance=$REL,app.kubernetes.io/component=$c" --timeout=120s >/dev/null 2>&1 || true; done
if [ -n "$DB_AT" ]; then
  others=$(sql -d postgres -c "select count(*) from pg_stat_activity where datname = '$DB' and pid <> pg_backend_pid()")
  [ "$others" = 0 ] || { echo "还有 $others 个程序连着数据库，先停掉它们"; false; }
  step "换上恢复的数据库"
  sql -d postgres -1 -c "alter database \"$DB\" rename to \"$OLD\"" -c "alter database \"$NEW\" rename to \"$DB\""
  if [ -n "$REDIS" ]; then k exec "$REDIS-0" -- sh -c "redis-cli --scan --pattern 'conduit:auth:*' | while read -r x; do echo \"UNLINK \\\"\$x\\\"\"; done | redis-cli" >/dev/null; fi
fi
if [ -n "$HIST_AT" ]; then
  # 小时汇总一律作废，由 server 自动重算（算完之前曲线直接查原始数据）
  if [ -n "$REDIS" ]; then k exec "$REDIS-0" -- redis-cli set conduit:rollup:rebuild-before "$(date +%s%3N)" >/dev/null; else echo "Redis 是外部的：请自己执行 set conduit:rollup:rebuild-before $(date +%s%3N)"; fi
  step "换上恢复的历史数据"
  k scale statefulset "$INFLUX" --replicas=0; k wait --for=delete pod "$INFLUX-0" --timeout=120s >/dev/null 2>&1 || true
  inb bash -euc "mv /influx-rw/data /influx-rw/data-before-$NOW; mv /influx-rw/data-new-$NOW /influx-rw/data"
  k scale statefulset "$INFLUX" --replicas=1; k rollout status statefulset "$INFLUX" --timeout=300s
fi
step "启动"; start
k rollout status deploy "$(one deploy server)" --timeout=600s
trap - ERR
echo; echo "恢复完成。设备 $(sql -c 'select count(*) from device') 台。确认没问题后，删除原来的数据："
[ -n "$DB_AT" ] && echo "  $K -n $NS exec deploy/$B -- dropdb $OLD"
[ -n "$HIST_AT" ] && echo "  $K -n $NS exec deploy/$B -- rm -rf /influx-rw/data-before-$NOW"
exit 0
