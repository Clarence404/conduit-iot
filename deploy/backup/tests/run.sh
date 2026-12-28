#!/usr/bin/env bash
# backup.sh 的场景测试（Linux + Docker，约 1 分钟）：bash deploy/backup/tests/run.sh
# 用临时的 PostgreSQL 与假的历史数据目录，不碰任何已有容器；结束后删掉自己建的容器与目录。
set -uo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
IMG=postgres:16.8; ID=conduit-backup-test-$$; W=$(mktemp -d); FAILED=0
cleanup() { docker rm -f "$ID-pg" "$ID-kill" >/dev/null 2>&1; docker network rm "$ID" >/dev/null 2>&1; docker run --rm -v "$W:/w" --entrypoint sh "$IMG" -c 'rm -rf /w/*'; rmdir "$W"; }
trap cleanup EXIT
ok() { if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1：期望 $3，实际 $2"; FAILED=1; fi; }
# 参数：备份目录 附加 docker 参数 -- 命令
b() { local dir=$1; shift; local a=(); while [ "$1" != -- ]; do a+=("$1"); shift; done; shift
  docker run --rm --network "$ID" -e TZ=Asia/Shanghai -e PGHOST="$ID-pg" -e PGUSER=conduit -e PGPASSWORD=t -e PGDATABASE=conduit -e PGCONNECT_TIMEOUT=3 \
    -v "$HERE:/opt/backup:ro" -v "$W/influx:/influx:ro" -v "$W/$dir:/backup" "${a[@]}" --entrypoint bash "$IMG" "$@"; }
B=/opt/backup/backup.sh
in_w() { docker run --rm -v "$W:/w" --entrypoint bash "$IMG" -c "cd /w; $1"; }

docker network create "$ID" >/dev/null
docker run -d --name "$ID-pg" --network "$ID" -e POSTGRES_USER=conduit -e POSTGRES_PASSWORD=t -e POSTGRES_DB=conduit "$IMG" >/dev/null
until docker exec "$ID-pg" psql -h 127.0.0.1 -U conduit -c 'select 1' >/dev/null 2>&1; do sleep .5; done
docker exec "$ID-pg" psql -U conduit -qc "create table device(id int, x text); create table tenant(id int); create table data_forward_batch(id int);
  insert into device select g, repeat(md5(g::text), 20) from generate_series(1, 20000) g; insert into tenant values (1); insert into data_forward_batch values (1)"
in_w 'mkdir -p influx/data/node0/{wal,snapshots,dbs/a,catalog/v3,table-snapshots}; cd influx/data/node0
  echo w1 > wal/1.wal; : > wal/2.wal; echo s > snapshots/1; echo d > dbs/a/1.parquet; echo tmp > "dbs/a/2.parquet#1"; echo c > catalog/v3/1; echo t > table-snapshots/1; chown -R 1500:1500 /w/influx'

b a -- "$B" now >/dev/null; ok '第一次备份成功' $? 0
ok '目录只有 root 能进' "$(in_w 'stat -c %a a')" 700
ok '数据库备份可读、不含待转发数据' "$(in_w 'pg_restore -f - a/db/*.dump | grep -A1 "^COPY public.\(device\|data_forward_batch\) " | grep -c "^COPY"')" 1
ok '记录了设备数' "$(in_w 'cat a/db/*.info')" 'devices=20000 tenants=1'
ok '历史数据：跳过空 WAL、写到一半的文件与可再生目录' "$(in_w 'cd a/history/*/node0; find . -type f | sort | tr "\n" " "')" './catalog/v3/1 ./dbs/a/1.parquet ./snapshots/1 ./wal/1.wal '
ok '历史数据保留属主' "$(in_w 'stat -c %u a/history/*/node0/wal/1.wal')" 1500
ok '健康' "$(b a -- "$B" health)" ok

sleep 1; in_w 'echo d2 > influx/data/node0/dbs/a/3.parquet; rm influx/data/node0/wal/1.wal; echo c2 > influx/data/node0/catalog/v3/1'
b a -- "$B" now history >/dev/null
ok '没变的文件共用硬链接' "$(in_w 'cd a/history; stat -c %h */node0/dbs/a/1.parquet | sort -u')" 2
ok '变了的文件各存各的' "$(in_w 'cd a/history; cat */node0/catalog/v3/1 | tr "\n" " "')" 'c c2 '
ok '旧备份不受影响' "$(in_w 'cd a/history; ls -d */node0/wal/1.wal | wc -l')" 1

before=$(in_w 'cd a; find db history -type f | sort | md5sum')
b a -e PGHOST=nowhere -- "$B" now db >/dev/null 2>&1; ok '连不上数据库：报失败' $? 1
ok '连不上数据库：旧备份原样，没有新文件' "$(in_w 'cd a; find db history -type f ! -name ".tmp-*" | sort | md5sum')" "$before"
ok '连不上数据库：list 提示失败' "$(b a -- "$B" list | grep -c '最近一次备份失败')" 1

b full --mount type=tmpfs,destination=/backup/db,tmpfs-size=65536 -- -c "$B now db; r=\$?; ls /backup/db | grep -c . ; exit \$r" >"$W/out" 2>&1; ok '磁盘写满：报失败' $? 1
ok '磁盘写满：没有像样的坏备份' "$(tail -1 "$W/out")" 0

in_w 'cd influx/data/node0/dbs/a; for i in $(seq 4000); do echo $i > x$i; done'
# 限制 CPU，保证杀掉时还没做完
docker run -d --cpus .1 --name "$ID-kill" --network "$ID" -e PGHOST="$ID-pg" -v "$HERE:/opt/backup:ro" -v "$W/influx:/influx:ro" -v "$W/kill:/backup" --entrypoint bash "$IMG" "$B" now history >/dev/null
until in_w 'ls -d kill/history/.tmp-*/node0/dbs >/dev/null 2>&1'; do :; done; docker kill "$ID-kill" >/dev/null 2>&1
ok '中途被杀：没有正式备份' "$(in_w 'ls kill/history | wc -l')" 0
b kill -- "$B" now history >/dev/null; ok '中途被杀后再备份成功并清掉残留' "$(in_w 'ls -A kill/history | wc -l')" 1

in_w 'mkdir -p p/db p/history; for d in $(seq 0 29); do for h in 03 23; do t=$(date -d "2026-11-30 -$d day" +%Y%m%d)-${h}0000; echo > p/db/$t.dump; echo > p/db/$t.info; done; mkdir p/history/$(date -d "2026-11-30 -$d day" +%Y%m%d)-020000; done; echo > p/db/other.txt'
b p -e BACKUP_DB_KEEP=5 -e BACKUP_DB_KEEP_DAYS=10 -e BACKUP_HISTORY_KEEP=3 -- "$B" now >/dev/null
# 今天 1 份 + 之前 9 天每天最后一份 + 最近 5 份里另外的 2 份（03 点的）
ok '数据库按「最近几份 + 每天一份」保留' "$(in_w 'ls p/db/*.dump | wc -l; ls p/db/*.dump | grep -c -- -030000')" $'12\n2'
ok '历史数据每天一份，留够天数' "$(in_w 'ls p/history | wc -l')" 3
# 2026-12-28 实况：一天里手动备份多次，把前几天的挤掉了
in_w 'mkdir -p m/history; for d in 01 02 03 04 05 06 07 08 09; do mkdir m/history/202611$d-020000; done; for h in 09 10 11 12 13 14; do mkdir m/history/20261109-${h}0000; done'
b m -- "$B" now history >/dev/null
# 刚做的 1 份算 1 天，之前 6 天每天最后一份，最近 3 份里另外的 1 份（9 日 13 点）
ok '一天里手动备份多次，不挤掉前几天的' "$(in_w 'ls m/history | grep ^202611 | tr "\n" " "')" '20261104-020000 20261105-020000 20261106-020000 20261107-020000 20261108-020000 20261109-130000 20261109-140000 '
ok '不删别人的文件' "$(in_w 'ls p/db/other.txt')" p/db/other.txt
ok '参数写错时拒绝启动' "$(b p -e BACKUP_DB_KEEP=0 -- "$B" now >/dev/null 2>&1; echo $?)" 2
ok 'Prometheus 状态文件' "$(in_w 'grep -c "^conduit_backup_last_success_timestamp_seconds" p/status/conduit_backup.prom')" 2
((FAILED)) && { echo FAILED; exit 1; }; echo PASS
