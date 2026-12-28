#!/usr/bin/env bash
# 自动备份（conduit-backup 容器的入口，镜像 postgres:16.8）。设计见 docs/superpowers/specs/2026-12-25-conduit-v0.8a-backup-restore-design.md。
# 用法：backup loop | now [db|history] | list | health
#   db       PostgreSQL 整库导出，缺省每小时
#   history  InfluxDB 数据目录，缺省每天 2 点；没变的文件与上一份共用硬链接，每份都是完整的
# 只有完整写完并检查过的备份才改成正式名字；半截的留在 .tmp-*，下次开始前清掉。只删自己命名规则内的文件。
set -uo pipefail
umask 077

ROOT=/backup
INFLUX=/influx/data/node0
DB_EVERY=${BACKUP_DB_INTERVAL_SECONDS:-3600}
DB_KEEP=${BACKUP_DB_KEEP:-48}
DB_KEEP_DAYS=${BACKUP_DB_KEEP_DAYS:-14}
HISTORY_HOUR=${BACKUP_HISTORY_HOUR:-2}
HISTORY_KEEP=${BACKUP_HISTORY_KEEP:-7}   # 天数，每天一份
HISTORY_RECENT=3                         # 另外总是保留的最近几份
RETRY=${BACKUP_RETRY_SECONDS:-600}
STAMP='[0-9]{8}-[0-9]{6}'

log() { echo "$(date '+%F %T') $*"; }

for n in "$DB_EVERY" "$DB_KEEP" "$DB_KEEP_DAYS" "$HISTORY_HOUR" "$HISTORY_KEEP" "$RETRY"; do
  [[ $n =~ ^[0-9]+$ ]] || { log "备份参数必须是非负整数：$n"; exit 2; }
done
((DB_EVERY > 0 && DB_KEEP > 0 && HISTORY_KEEP > 0 && HISTORY_HOUR < 24)) || { log "备份间隔、保留份数须大于 0，小时须小于 24"; exit 2; }

# ls 正式备份的时间戳，新的在前
stamps() { ls -1 "$ROOT/$1" 2>/dev/null | grep -E "^$STAMP$2\$" | sed "s/$2\$//" | sort -r; }

# 记录结果：状态文件供健康检查与 list 使用，conduit_backup.prom 供 Prometheus 读取。参数：种类 结果(1 成功 0 失败) 用时 字节
record() {
  local kind=$1 ok=$2 secs=$3 bytes=$4 s=$ROOT/status
  mkdir -p "$s"; chmod 755 "$s"; date +%s > "$s/$kind.attempt"; echo "$ok" > "$s/$kind.ok"
  if ((ok)); then date +%s > "$s/$kind.success"; echo "$secs" > "$s/$kind.seconds"; echo "$bytes" > "$s/$kind.bytes"; fi
  {
    local m k
    for m in success:last_success_timestamp_seconds ok:last_run_ok seconds:last_duration_seconds bytes:last_size_bytes; do
      echo "# TYPE conduit_backup_${m#*:} gauge"
      for k in db history; do
        [ -s "$s/$k.${m%%:*}" ] && echo "conduit_backup_${m#*:}{kind=\"$k\"} $(cat "$s/$k.${m%%:*}")"
      done
    done
  } > "$s/.prom" && chmod 644 "$s/.prom" && mv "$s/.prom" "$s/conduit_backup.prom"
}

backup_db() {
  local ts=$1 dir=$ROOT/db f
  mkdir -p "$dir" && rm -f "$dir"/.tmp-* || return 1
  f=$dir/.tmp-$ts
  # 待转发的数据只备份表结构：每个转发最多 1 GB，恢复后重发几小时前的旧数据没有意义
  pg_dump -Fc --exclude-table-data=data_forward_batch -f "$f" || return 1
  # 整个读一遍，能发现截断与损坏（只看目录发现不了数据段缺失）
  pg_restore -f /dev/null "$f" || return 1
  # 恢复时靠设备数认出「新机器刚装好的空库」，避免选错
  psql -Atc "select 'devices=' || (select count(*) from device) || ' tenants=' || (select count(*) from tenant)" > "$f.info" || return 1
  sync "$f" "$f.info" || return 1
  mv "$f.info" "$dir/$ts.info" && mv "$f" "$dir/$ts.dump" || return 1
  BYTES=$(stat -c %s "$dir/$ts.dump")
}

# 把 $1 复制到 $3；与上一份 $2 中大小、修改时间都相同的文件改用硬链接。
# 复制途中被 InfluxDB 自己清掉的文件跳过，其他错误一律失败
copy_tree() {
  perl -MFile::Find -MFile::Copy -MFile::Path=make_path -e '
    use strict; my ($src, $prev, $dst) = @ARGV; my $new = 0;
    find({no_chdir => 1, wanted => sub {
      my $p = $File::Find::name; my $r = substr($p, length $src);
      my @s = lstat $p; if (!@s) { return if $!{ENOENT}; die "stat $p: $!\n" }
      if (-d _) { make_path("$dst$r"); chown $s[4], $s[5], "$dst$r"; return }
      # 带 # 的是对象存储写到一半的临时文件；0 字节的 WAL 是断电残留，留着会让 InfluxDB 起不来
      return if !-f _ || $r =~ /#/ || ($s[7] == 0 && $src =~ m{/wal$});
      if ($prev ne "") {
        my @o = lstat "$prev$r";
        return if @o && $o[7] == $s[7] && $o[9] == $s[9] && link("$prev$r", "$dst$r");
      }
      my $ok = 0;
      for (1 .. 5) {   # 文件恰好被整个换掉时大小对不上，重新取一次
        if (!copy($p, "$dst$r")) { my $e = $!; if ($!{ENOENT} && !-e $p) { unlink "$dst$r"; return } die "copy $p: $e\n" }
        if ((stat "$dst$r")[7] == $s[7]) { $ok = 1; last }
        @s = lstat $p or return unlink "$dst$r";
      }
      die "copy $p: keeps changing\n" if !$ok;
      chown $s[4], $s[5], "$dst$r"; chmod $s[2] & 07777, "$dst$r"; utime $s[8], $s[9], "$dst$r";
      $new += $s[7];
    }}, $src);
    print "$new\n"' "$1" "$2" "$3"
}

backup_history() {
  local ts=$1 dir=$ROOT/history prev part n total=0 old
  [ -d "$INFLUX/catalog" ] || { log "找不到历史数据目录 $INFLUX"; return 1; }
  mkdir -p "$dir" || return 1
  for old in "$dir"/.tmp-*; do [ -d "$old" ] && rm -rf -- "$old"; done
  prev=$(stamps history '' | head -1)
  # 顺序不能改：WAL 必须最先。先复制快照、后复制 WAL（官方文档的顺序）时，两步之间落盘并清掉的 WAL 两头都没有，会丢数据
  # （2026-12-25 试验复现）。先复制 WAL 则多出来的部分重复写入，没有影响
  for part in wal snapshots snapshot-checkpoints dbs db-indices catalog table-index-conversion-completed; do
    [ -d "$INFLUX/$part" ] || continue
    n=$(copy_tree "$INFLUX/$part" "${prev:+$dir/$prev/node0/$part}" "$dir/.tmp-$ts/node0/$part") || return 1
    total=$((total + n))
  done
  chown --reference="$INFLUX" "$dir/.tmp-$ts/node0"
  sync -f "$dir/.tmp-$ts" && mv "$dir/.tmp-$ts" "$dir/$ts" || return 1
  BYTES=$total
}

# 列出该删的时间戳：最近 $3 天每天留最后一份，另外总是保留最近 $4 份。按天算，一天里手动备份多次也不会挤掉前几天的。
# 参数：目录 后缀 天数 份数
expired() {
  local n=0 ts day days=0 last=
  while read -r ts; do
    n=$((n + 1)); day=${ts%%-*}
    if [ "$day" != "$last" ]; then last=$day; days=$((days + 1)); ((days <= $3)) && continue; fi
    ((n <= $4)) && continue
    echo "$ts"
  done < <(stamps "$1" "$2")
}

prune_db() {
  local ts
  while read -r ts; do rm -f -- "$ROOT/db/$ts.dump" "$ROOT/db/$ts.info"; done < <(expired db .dump "$DB_KEEP_DAYS" "$DB_KEEP")
}

prune_history() {
  local ts
  while read -r ts; do rm -rf -- "${ROOT:?}/history/$ts"; done < <(expired history '' "$HISTORY_KEEP" "$HISTORY_RECENT")
}

# 备份一种。返回 0 成功；新备份成功后才删旧的
run() {
  local kind=$1 start ts rc
  exec 9> "$ROOT/.lock"; flock 9
  start=$(date +%s); ts=$(date +%Y%m%d-%H%M%S); BYTES=0
  if "backup_$kind" "$ts"; then
    record "$kind" 1 $(($(date +%s) - start)) "$BYTES"
    log "备份完成：$kind $ts，新增 $(numfmt --to=iec "$BYTES")，用时 $(($(date +%s) - start)) 秒"
    "prune_$kind"; rc=0
  else
    record "$kind" 0 0 0; log "备份失败：$kind（旧备份未动，$((RETRY / 60)) 分钟后重试）"; rc=1
  fi
  if [ -d /influx ] && [ "$(stat -c %d "$ROOT")" = "$(stat -c %d /influx)" ]; then
    log "提醒：备份和数据在同一块盘上，盘坏了会一起丢。正式环境请把 BACKUP_DIR 指到另一块盘或 NAS"
  fi
  flock -u 9; return $rc
}

val() { cat "$ROOT/status/$1" 2>/dev/null || echo 0; }

# 是否该备份了：失败后按 RETRY 重试
due() {
  local now at success; now=$(date +%s); success=$(val "$1.success")
  [ "$(val "$1.ok")" = 0 ] && ((now - $(val "$1.attempt") < RETRY)) && return 1
  if [ "$1" = db ]; then
    ((now - success >= DB_EVERY)) || return 1
    # 全新安装时 server 还没建表：等着，不算失败。连不上数据库则照常去备份，由它报失败
    [ "$(psql -Atc "select to_regclass('public.device') is null" 2>/dev/null)" != t ]; return
  fi
  at=$(date -d "today $HISTORY_HOUR:00" +%s); ((at > now)) && at=$(date -d "yesterday $HISTORY_HOUR:00" +%s)
  ((success < at))
}

list() {
  local ts
  echo "数据库（保留最近 $DB_KEEP 份，另加 $DB_KEEP_DAYS 天每天一份）："
  while read -r ts; do echo "  $ts  $(numfmt --to=iec "$(stat -c %s "$ROOT/db/$ts.dump")")  $(cat "$ROOT/db/$ts.info" 2>/dev/null)"; done < <(stamps db .dump)
  echo "历史数据（保留最近 $HISTORY_KEEP 天每天一份，另加最近 $HISTORY_RECENT 份）："
  while read -r ts; do echo "  $ts  $(du -sh "$ROOT/history/$ts" | cut -f1)"; done < <(stamps history '')
  local k; for k in db history; do [ -s "$ROOT/status/$k.ok" ] && [ "$(val "$k.ok")" = 0 ] && echo "注意：$k 最近一次备份失败，见 docker logs"; done
  return 0
}

health() {
  local now; now=$(date +%s)
  ((now - $(val db.success) < 2 * DB_EVERY + 900)) || { echo "数据库太久没有备份成功"; return 1; }
  ((now - $(val history.success) < 50 * 3600)) || { echo "历史数据太久没有备份成功"; return 1; }
  echo ok
}

mkdir -p "$ROOT" && chmod 700 "$ROOT"
case "${1:-loop}" in
  loop)
    trap 'exit 0' TERM INT
    log "自动备份已启动：数据库每 $((DB_EVERY / 60)) 分钟，历史数据每天 $HISTORY_HOUR 点"
    while :; do
      for k in db history; do due $k && run $k; done
      sleep 30 & wait $!
    done ;;
  now)
    case "${2:-all}" in
      all) run db; a=$?; run history && exit $a ;;
      db | history) run "$2" ;;
      *) echo "用法：backup now [db|history]" >&2; exit 2 ;;
    esac ;;
  list) list ;;
  health) health ;;
  *) echo "用法：backup now [db|history] | list | health" >&2; exit 2 ;;
esac
