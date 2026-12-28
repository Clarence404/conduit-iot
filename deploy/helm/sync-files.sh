#!/usr/bin/env bash
# Helm 只能读部署包目录里的文件，所以把与 Compose 共用的脚本和模板复制一份进来。改了源文件后执行本脚本；加 --check 只比较。
set -euo pipefail
cd "$(dirname "$0")"
F=conduit/files; rc=0
sync() { # 源 目标
  if [ "${CHECK:-}" ]; then cmp -s "$1" "$2" || { echo "不一致：$2，请执行 deploy/helm/sync-files.sh"; rc=1; }
  else mkdir -p "$(dirname "$2")"; cp "$1" "$2"; fi
}
[ "${1:-}" = --check ] && CHECK=1
for f in base.hocon.tpl api-key.bootstrap.tpl acl.conf; do sync "../dev/emqx/$f" "$F/emqx/$f"; done
for f in backup.sh reset-runtime.sql; do sync "../backup/$f" "$F/backup/$f"; done
for f in alerts.yml mail.tmpl alertmanager.sh; do sync "../monitoring/$f" "$F/monitoring/$f"; done
exit $rc
