#!/bin/sh
# Alertmanager 的启动脚本：用环境变量生成配置后启动，口令不写进挂载的文件。四种部署共用。
#   OPS_ALERT_EMAILS   收件人，逗号分隔；空则不发邮件
#   OPS_ALERT_LANG     zh / en
#   OPS_HEARTBEAT_URL  可选，每分钟访问一次，证明监控自己还活着
#   SMTP_HOST SMTP_PORT SMTP_USERNAME SMTP_PASSWORD SMTP_FROM SMTP_TLS（none / starttls / ssl）与平台共用
#   PLATFORM_URL TZ    写在邮件里的平台地址与时区
# 参数原样传给 alertmanager。--check 只生成并检查配置。
set -eu
die() { echo "监控告警：$*" >&2; exit 1; }
q() { printf "'%s'" "$(printf %s "$1" | sed "s/'/''/g")"; }
esc() { printf %s "$1" | sed 's/[&|\\]/\\&/g'; }
SRC=${SRC:-/conduit/monitoring}; OUT=${OUT:-/tmp/conduit}; umask 077; mkdir -p "$OUT"
LANG_=${OPS_ALERT_LANG:-zh}; case "$LANG_" in zh|en) ;; *) die "OPS_ALERT_LANG 只能是 zh 或 en（实际 $LANG_）" ;; esac
TLS=${SMTP_TLS:-none}
case "$TLS" in
  none|starttls) ;;
  # Alertmanager 只在 465 端口上直接用加密连接
  ssl) [ "${SMTP_PORT:-}" = 465 ] || die "SMTP_TLS=ssl 时 SMTP_PORT 必须是 465" ;;
  *) die "SMTP_TLS 只能是 none、starttls 或 ssl（实际 $TLS）" ;;
esac
sed -e "s|__TZ__|$(esc "${TZ:-Asia/Shanghai}")|g" -e "s|__PLATFORM__|$(esc "${PLATFORM_URL:--}")|g" "$SRC/mail.tmpl" > "$OUT/mail.tmpl"
MAIL=1; [ -n "${OPS_ALERT_EMAILS:-}" ] || { MAIL=; echo "监控告警：没有设置 OPS_ALERT_EMAILS，不会发邮件" >&2; }
[ -n "$MAIL" ] && [ -z "${SMTP_HOST:-}" ] && { MAIL=; echo "监控告警：没有设置 SMTP_HOST，不会发邮件" >&2; }
{
  echo "templates: [$(q "$OUT/mail.tmpl")]"
  echo "route:"
  echo "  receiver: ops"
  # 不分组：同一时间的都放进一封
  echo "  group_wait: 1m"
  echo "  group_interval: 5m"
  echo "  repeat_interval: 12h"
  echo "  routes:"
  echo "    - { matchers: ['alertname=\"Watchdog\"'], receiver: heartbeat, group_wait: 0s, group_interval: 1m, repeat_interval: 1m }"
  # 紧急的单独一组：前面有没恢复的告警时，新的最多再等 2 分钟
  echo "    - { matchers: ['severity=\"critical\"'], receiver: ops, group_interval: 2m }"
  echo "inhibit_rules:"
  echo "  - { source_matchers: ['alertname=\"HostDown\"'], target_matchers: ['alertname=\"ReplicaMissing\"'] }"
  echo "  - { source_matchers: ['alertname=\"ServiceDown\"'], target_matchers: ['alertname=~\"IngestStalled|DatabaseUnavailable|RulesNotProcessing\"'] }"
  echo "  - { source_matchers: ['alertname=\"DatabaseUnavailable\"'], target_matchers: ['alertname=~\"IngestStalled|RulesNotProcessing\"'] }"
  echo "  - { source_matchers: ['alertname=\"DiskCritical\"'], target_matchers: ['alertname=\"DiskLow\"'], equal: [instance, mountpoint] }"
  echo "  - { source_matchers: ['alertname=\"BacklogNearLimit\"'], target_matchers: ['alertname=\"BacklogHigh\"'] }"
  echo "receivers:"
  echo "  - name: ops"
  if [ -n "$MAIL" ]; then
    echo "    email_configs:"
    echo "      - to: $(q "$OPS_ALERT_EMAILS")"
    echo "        from: $(q "${SMTP_FROM:-conduit@localhost}")"
    echo "        smarthost: $(q "$SMTP_HOST:${SMTP_PORT:-25}")"
    echo "        require_tls: $([ "$TLS" = starttls ] && echo true || echo false)"
    if [ -n "${SMTP_USERNAME:-}" ]; then
      echo "        auth_username: $(q "$SMTP_USERNAME")"
      echo "        auth_password: $(q "${SMTP_PASSWORD:-}")"
    fi
    echo "        send_resolved: true"
    echo "        headers: { Subject: '{{ template \"ops.subject.$LANG_\" . }}' }"
    echo "        html: ''"
    echo "        text: '{{ template \"ops.body.$LANG_\" . }}'"
  fi
  echo "  - name: heartbeat"
  if [ -n "${OPS_HEARTBEAT_URL:-}" ]; then
    echo "    webhook_configs:"
    echo "      - { url: $(q "$OPS_HEARTBEAT_URL"), send_resolved: false }"
  fi
} > "$OUT/alertmanager.yml"
[ "${1:-}" = --check ] && exec amtool check-config "$OUT/alertmanager.yml"
exec alertmanager --config.file="$OUT/alertmanager.yml" --web.external-url=http://conduit-alertmanager --data.retention=120h "$@"
