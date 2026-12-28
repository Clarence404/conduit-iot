#!/usr/bin/env bash
# 从备份恢复。在部署目录（docker-compose.yml 所在目录）执行，例如：
#   cd deploy/standalone && bash ../backup/restore.sh                         列出备份
#   bash ../backup/restore.sh 20261225-140000                                 只检查并说明将要做什么
#   bash ../backup/restore.sh 20261225-140000 --apply                         真正恢复
#   加 --only db 或 --only history 只恢复数据库或历史数据
# 数据库取不晚于该时间的最近一份，历史数据同样。原来的数据改名留着，不删除；最后会打印怎么换回去、怎么删。
set -euo pipefail

die() { echo "错误：$*" >&2; exit 1; }
step() { echo "==> $*"; }

AT= ONLY=all APPLY=0
while (($#)); do
  case $1 in
    --apply) APPLY=1 ;;
    --only) shift; ONLY=${1:-}; [[ $ONLY == db || $ONLY == history ]] || die "--only 后面写 db 或 history" ;;
    [0-9]*) AT=$1 ;;
    *) die "不认识的参数 $1" ;;
  esac
  shift
done

dc() { docker compose "$@"; }
cid() { dc ps -aq "$1" 2>/dev/null | head -1; }
inb() { docker exec -i "$BACKUP" "$@"; }

BACKUP=$(cid backup); [ -n "$BACKUP" ] || die "这里没有备份容器。请在部署目录执行，并先 docker compose up -d"
BACKUP=$(docker inspect -f '{{.Name}}' "$BACKUP" | tr -d /)
[ "$(docker inspect -f '{{.State.Running}}' "$BACKUP")" = true ] || die "备份容器没有运行：docker compose up -d backup"
if [ -z "$AT" ]; then inb backup list; echo; echo "恢复：bash $0 <时间> [--apply]"; exit 0; fi
[[ $AT =~ ^[0-9]{8}-[0-9]{6}$ ]] || die "时间格式是 20261225-140000，见 bash $0"

mount_of() { docker inspect -f "{{range .Mounts}}{{if eq .Destination \"$2\"}}{{if .Name}}{{.Name}}{{else}}{{.Source}}{{end}}{{end}}{{end}}" "$1"; }
BACKUP_SRC=$(mount_of "$BACKUP" /backup)
INFLUX_VOL=$(mount_of "$BACKUP" /influx)
IMAGE=$(docker inspect -f '{{.Config.Image}}' "$BACKUP")
DB=$(inb printenv PGDATABASE); OWNER=$(inb printenv BACKUP_DB_OWNER)
NOW=$(date +%Y%m%d%H%M%S)
newest() { inb sh -c "ls -1 /backup/$1 2>/dev/null" | sed -n "s/^\([0-9]\{8\}-[0-9]\{6\}\)$2\$/\1/p" | awk -v at="$AT" '$0 <= at' | sort | tail -1; }
sql() { inb psql -v ON_ERROR_STOP=1 -qAt "$@"; }

DB_AT= HIST_AT=
if [ "$ONLY" != history ]; then DB_AT=$(newest db '\.dump'); [ -n "$DB_AT" ] || die "没有不晚于 $AT 的数据库备份"; fi
if [ "$ONLY" != db ]; then HIST_AT=$(newest history ''); [ -n "$HIST_AT" ] || die "没有不晚于 $AT 的历史数据备份；只恢复数据库请加 --only db"; fi

APPS=(); for s in simulator conduit-transport conduit-transport-2 conduit-server; do [ -n "$(cid $s)" ] && APPS+=("$s"); done

# Redis：分布式部署先问哨兵主库在哪
redis() {
  local s addr=()
  s=$(cid sentinel)
  if [ -n "$s" ]; then
    mapfile -t addr < <(docker exec "$s" sh -c 'redis-cli -p "${SENTINEL_PORT:-26379}" sentinel get-master-addr-by-name conduit' | tr -d '\r')
    docker exec -i "$(cid redis)" redis-cli -h "${addr[0]}" -p "${addr[1]}" "$@"
  else docker exec -i "$(cid redis)" redis-cli "$@"; fi
}
EPOCH=$(redis hget conduit:bus:layout epoch | tr -d '\r'); [[ $EPOCH =~ ^[0-9]+$ ]] || EPOCH=0

echo "将要恢复："
[ -n "$DB_AT" ] && echo "  数据库    ← $DB_AT（$(inb cat "/backup/db/$DB_AT.info" 2>/dev/null)）；现在有设备 $(sql -c 'select count(*) from device' 2>/dev/null || echo ?) 台"
[ -n "$HIST_AT" ] && echo "  历史数据  ← $HIST_AT"
echo "  期间停止：${APPS[*]}${HIST_AT:+ influxdb}（设备会断开，之后自动重连）"
echo "  原来的数据改名留着，不删除"
if ((!APPLY)); then echo; echo "以上只是说明，什么都没有改。确认后加 --apply 执行。"; exit 0; fi

NEW=${DB}_new_$NOW; OLD=${DB}_before_$NOW; HOLD=data-before-$NOW; STOPPED=0
fail() {
  echo; echo "恢复没有完成，见上面的错误。"
  ((STOPPED)) && echo "应用已停止。确认数据后启动：docker compose start ${HIST_AT:+influxdb }${APPS[*]}"
  echo "没用上的新库可以删：docker exec $BACKUP dropdb --if-exists $NEW"
}
trap fail ERR

# 费时间的部分在停机之前做
if [ -n "$DB_AT" ]; then
  step "把数据库备份恢复到新库 $NEW（应用照常运行）"
  sql -d postgres -c "create database \"$NEW\" owner \"$OWNER\" template template0"
  inb pg_restore --exit-on-error --no-owner --no-privileges --role="$OWNER" -j 4 -d "$NEW" "/backup/db/$DB_AT.dump"
  sql -d "$NEW" -v redis_epoch="$EPOCH" -1 -f /opt/backup/reset-runtime.sql
fi
vol() { docker run --rm -v "$INFLUX_VOL:/influx" -v "$BACKUP_SRC:/backup:ro" --entrypoint bash "$IMAGE" -euc "$1"; }
if [ -n "$HIST_AT" ]; then
  step "把历史数据备份复制到数据卷（应用照常运行）"
  vol "mkdir /influx/data-new-$NOW && cp -a /backup/history/$HIST_AT/. /influx/data-new-$NOW/ && chown --reference=/influx/data /influx/data-new-$NOW && chmod --reference=/influx/data /influx/data-new-$NOW && sync"
fi

step "停止应用"
STOPPED=1
dc stop "${APPS[@]}"
if [ -n "$DB_AT" ]; then
  others=$(sql -d postgres -c "select distinct coalesce(host(client_addr), '本机') from pg_stat_activity where datname = '$DB' and pid <> pg_backend_pid()")
  if [ -n "$others" ]; then
    echo "还有程序连着数据库，来自：$others"; echo "分布式部署请先在另外两台执行 docker compose stop conduit-server conduit-transport，再重新运行本命令。"
    false
  fi
  step "换上恢复的数据库"
  sql -d postgres -1 -c "alter database \"$DB\" rename to \"$OLD\"" -c "alter database \"$NEW\" rename to \"$DB\""
  step "清掉设备身份缓存（最新值、在线状态与总线里的数据保留）"
  redis --scan --pattern 'conduit:auth:*' | tr -d '\r' | while read -r k; do echo "UNLINK \"$k\""; done | redis > /dev/null
fi
if [ -n "$HIST_AT" ]; then
  # 恢复出来的小时汇总可能比补传登记旧，一律作废，由 server 自动重算（算完之前曲线直接查原始数据）
  redis set conduit:rollup:rebuild-before "$(date +%s%3N)" > /dev/null
  step "换上恢复的历史数据"
  dc stop influxdb
  vol "mv /influx/data /influx/$HOLD && mv /influx/data-new-$NOW /influx/data"
fi

step "启动"
[ -n "$HIST_AT" ] && dc start influxdb
dc start "${APPS[@]}"
SERVER=$(cid conduit-server)
for _ in $(seq 120); do
  h=$(docker inspect -f '{{.State.Health.Status}}' "$SERVER"); [ "$h" = healthy ] && break; sleep 2
done
[ "$h" = healthy ] || { echo "server 没有正常启动：docker logs $SERVER"; false; }
trap - ERR

echo; echo "恢复完成。设备 $(sql -c 'select count(*) from device') 台。"
echo "确认没问题后，删除原来的数据："
[ -n "$DB_AT" ] && echo "  docker exec $BACKUP dropdb $OLD"
[ -n "$HIST_AT" ] && echo "  docker run --rm -v $INFLUX_VOL:/influx --entrypoint rm $IMAGE -rf /influx/$HOLD"
echo "要换回原来的数据，以及恢复后会看到的现象，见 deploy/backup/README.md。"
