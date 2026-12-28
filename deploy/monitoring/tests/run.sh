#!/usr/bin/env bash
# 监控告警的静态检查，需要 docker 与 python3（PyYAML）：bash deploy/monitoring/tests/run.sh
set -uo pipefail
cd "$(dirname "$0")/.."; T=$(mktemp -d); trap 'rm -rf -- "$T"' EXIT; chmod 755 "$T"; FAILED=0
PROM=${PROMETHEUS_IMAGE:-prom/prometheus:v3.5.0}; AM=${ALERTMANAGER_IMAGE:-prom/alertmanager:v0.35.1}
ok() { echo "ok   $1"; }; bad() { echo "FAIL $1"; FAILED=1; }
tool() { docker run --rm --network none --entrypoint promtool -v "$PWD:/m:ro" -v "$T:/t:ro" "$PROM" "$@"; }
am() { docker run --rm --network none --entrypoint /bin/sh -v "$PWD:/conduit/monitoring:ro" "$@"; }

tool check rules /m/alerts.yml /m/expected-compose.yml > "$T/out" 2>&1 && ok "规则语法" || { bad "规则语法"; cat "$T/out"; }
python3 tests/gen.py "$T/cases.yml" /m/alerts.yml /m/expected-compose.yml > "$T/covered" && chmod 644 "$T/cases.yml"
tool test rules /t/cases.yml > "$T/out" 2>&1 && ok "规则测试（$(grep -o '"name"' "$T/cases.yml" | wc -l) 组）" || { bad "规则测试"; cat "$T/out"; }
python3 - "$T/covered" <<'P' || FAILED=1
import json, re, sys, yaml
covered = set(json.load(open(sys.argv[1]))); failed = False
def check(c, m):
    global failed
    if not c: print('FAIL ' + m); failed = True
rules = [r for g in yaml.safe_load(open('alerts.yml', encoding='utf-8'))['groups'] for r in g['rules'] if 'alert' in r]
doc = open('README.md', encoding='utf-8').read()
for r in rules:
    n = r['alert']
    check(n in covered, f'{n} 没有规则测试')
    if n == 'Watchdog': continue
    check(set(r['annotations']) == {f'{a}_{l}' for a in ('title', 'impact', 'check') for l in ('zh', 'en')}, f'{n} 中英文说明不全')
    check(not any(re.search('[\u4e00-\u9fff]', v) for k, v in r['annotations'].items() if k.endswith('_en')), f'{n} 的英文说明里有中文')
    check(r['labels']['severity'] in ('critical', 'warning'), f'{n} 级别不对')
    check(re.search(rf'^### {n}\b', doc, re.M), f'手册里没有 {n} 小节')
if not failed: print(f'ok   {len(rules)} 条规则都有测试、中英文说明与手册小节')
sys.exit(failed)
P
cfg() { # 说明 期望出现的文字 变量…
  local n=$1 want=$2; shift 2; local e=(); for v in "$@"; do e+=(-e "$v"); done
  if am "${e[@]}" "$AM" -c 'sh /conduit/monitoring/alertmanager.sh --check && cat /tmp/conduit/alertmanager.yml' > "$T/out" 2>&1 && grep -qF -- "$want" "$T/out"; then ok "$n"; else bad "$n"; cat "$T/out"; fi
}
cfg "没填收件人：能启动，并说明不会发邮件" "没有设置 OPS_ALERT_EMAILS"
cfg "加密发信" "require_tls: true" OPS_ALERT_EMAILS=a@x.example,b@x.example SMTP_HOST=smtp.example SMTP_PORT=587 SMTP_TLS=starttls SMTP_USERNAME=u "SMTP_PASSWORD=a'b\"c\$d: #e"
cfg "口令里的特殊字符原样保留" "auth_password: 'a''b\"c\$d: #e'" OPS_ALERT_EMAILS=a@x.example SMTP_HOST=smtp.example SMTP_PORT=587 SMTP_USERNAME=u "SMTP_PASSWORD=a'b\"c\$d: #e"
cfg "英文邮件" "ops.subject.en" OPS_ALERT_EMAILS=a@x.example SMTP_HOST=smtp.example OPS_ALERT_LANG=en
cfg "心跳地址" "https://hb.example/x" OPS_HEARTBEAT_URL=https://hb.example/x
for v in OPS_ALERT_LANG=fr SMTP_TLS=yes "SMTP_TLS=ssl"; do
  am -e "$v" "$AM" -c 'sh /conduit/monitoring/alertmanager.sh --check' > "$T/out" 2>&1 && bad "$v 应当拒绝启动" || { grep -q "监控告警：" "$T/out" && ok "$v 拒绝启动并说明原因" || { bad "$v 报错文字不对"; cat "$T/out"; }; }
done
((FAILED)) && { echo FAILED; exit 1; }; echo PASS
