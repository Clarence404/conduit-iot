#!/usr/bin/env bash
# 部署包的静态校验（需要 helm、python3 + PyYAML，不需要集群）：bash deploy/helm/tests/render.sh
set -uo pipefail
cd "$(dirname "$0")/.."; HELM=${HELM:-helm}; PY=${PYTHON:-python3}; T=$(mktemp -d); trap 'rm -f -- "$T"/*; rmdir "$T"' EXIT; FAILED=0
ok() { echo "ok   $1"; }; bad() { echo "FAIL $1"; FAILED=1; }
bash sync-files.sh --check >/dev/null && ok "共用文件与源文件一致" || bad "共用文件与源文件不一致，执行 sync-files.sh"
$HELM lint conduit --set existingSecret=s >/dev/null 2>&1 && ok "helm lint" || bad "helm lint"
r() { local n=$1; shift; $HELM template conduit conduit -n conduit --set existingSecret=s "$@" > "$T/$n.yaml" 2> "$T/err" && ok "渲染：$n" || { bad "渲染：$n"; cat "$T/err"; }; }
# 参数：说明 期望出现的文字 helm 参数…
fails() { local what=$1 want=$2; shift 2; if $HELM template conduit conduit "$@" > /dev/null 2> "$T/err"; then bad "$what：应当报错"; elif grep -q "$want" "$T/err"; then ok "$what"; else bad "$what：报错文字不对"; cat "$T/err"; fi; }
r default; r demo --set demo.enabled=true
r external --set postgresql.enabled=false,postgresql.external.host=pg.example --set redis.enabled=false,redis.external.host=r.example \
  --set influxdb.enabled=false,influxdb.external.url=https://i.example --set emqx.enabled=false,emqx.external.host=m.example,emqx.external.apiUrl=http://m.example:18083
r nomon --set monitoring.enabled=false
r newtag --set image.tag=another
r single --set server.replicas=1,transport.replicas=1,web.replicas=1
r tls --set emqx.tlsSecret=conduit-tls
r ingress --set web.service.type=ClusterIP,web.ingress.enabled=true,web.ingress.host=c.example,web.ingress.tlsSecret=tls
$HELM template prod conduit --set existingSecret=s > "$T/renamed.yaml" && ok "渲染：换发布名" || bad "渲染：换发布名"
fails "没填口令 Secret 时说明怎么办" create-secret.sh
fails "外部数据库没填地址" postgresql.external.host --set existingSecret=s,postgresql.enabled=false
fails "开了入口没填域名" web.ingress --set existingSecret=s,web.ingress.enabled=true
"$PY" - "$T" <<'P' || FAILED=1
import re, sys, yaml
T = sys.argv[1]; failed = False
def check(c, m):
    global failed
    print(('ok   ' if c else 'FAIL ') + m); failed |= not c
load = lambda n: [d for d in yaml.safe_load_all(open(f'{T}/{n}.yaml', encoding='utf-8')) if d]
def pods(ds): return {d['metadata']['name']: d for d in ds if d['kind'] in ('Deployment', 'StatefulSet')}
def env(d, c=0): return {e['name']: e for e in d['spec']['template']['spec']['containers'][c].get('env', [])}
d = load('default'); p = pods(d)
check(set(p) == {'conduit-' + x for x in ('server transport web backup monitoring postgresql redis influxdb emqx'.split())}, '缺省有 9 个服务，不含演示')
check(all(p[f'conduit-{x}']['spec']['replicas'] == 2 for x in ('server', 'transport', 'web')), '应用缺省 2 份')
check(all(p[f'conduit-{x}']['spec']['replicas'] == 1 for x in ('postgresql', 'redis', 'influxdb', 'emqx')), '数据服务 1 份')
for n in ('default', 'demo', 'external'):
    for name, x in pods(load(n)).items():
        s = x['spec']['template']['spec']
        for c in s['containers']:
            check(bool(c['resources'].get('limits', {}).get('memory')), f'{n} {name} 有内存上限')
            for e in c.get('env', []):
                if re.search('PASSWORD|SECRET|TOKEN|API_KEY$', e['name']) and 'value' in e: check(False, f'{n} {name} 的 {e["name"]} 写成了明文')
        check(s.get('enableServiceLinks') is (name.endswith('-web')), f'{n} {name} 服务发现变量只给 web')
        check(s.get('automountServiceAccountToken') is name.endswith('-monitoring'), f'{n} {name} 集群令牌只给监控')
check(all(p[f'conduit-{x}']['spec']['template']['spec']['topologySpreadConstraints'][0].get('matchLabelKeys') == ['pod-template-hash'] for x in ('server', 'transport', 'web')), '分散到不同机器时只和同一版本的比')
e = {k: v.get('value') for k, v in env(p['conduit-emqx']).items()}
for k, v in {'EMQX_DURABLE_SESSIONS__ENABLE': 'false', 'EMQX_MQTT__MAX_INFLIGHT': '512', 'EMQX_MQTT__MAX_MQUEUE_LEN': '50000', 'EMQX_FORCE_SHUTDOWN__MAX_MAILBOX_SIZE': '10000',
             'EMQX_FORCE_SHUTDOWN__MAX_HEAP_SIZE': '256MB', 'EMQX_ZONES__TRANSPORT__MQTT__MAX_MQUEUE_LEN': '60000', 'EMQX_ZONES__TRANSPORT__FORCE_SHUTDOWN__MAX_MAILBOX_SIZE': '200000'}.items():
    check(e.get(k) == v, f'EMQX {k}={v}（实际 {e.get(k)}）')
svc = {x['metadata']['name']: x for x in d if x['kind'] == 'Service'}
check([q['port'] for q in svc['conduit-emqx-mqtt']['spec']['ports']] == [1883], '对外只开放设备端口，不含内部监听器')
check(svc['conduit-emqx']['spec'].get('publishNotReadyAddresses') is True, 'transport 能在 EMQX 就绪前连上')
check('publishNotReadyAddresses' not in svc['conduit-emqx-mqtt']['spec'], '设备要等 EMQX 就绪')
check('appendfsync' in ' '.join(p['conduit-redis']['spec']['template']['spec']['containers'][0]['args']) , 'Redis 每次刷盘')
check(env(p['conduit-web'])['CONDUIT_API_UPSTREAM']['value'] == 'http://$(CONDUIT_SERVER_SERVICE_HOST):8080', '网页转发到 server 服务')
check(env(p['conduit-web'])['CONDUIT_INGEST_UPSTREAM']['value'] == 'http://$(CONDUIT_TRANSPORT_SERVICE_HOST):8081' and 'conduit-transport' in svc, '设备的 HTTP 上报转发到 transport 服务')
rn = pods(load('renamed')); check(env(rn['prod-conduit-web'])['CONDUIT_API_UPSTREAM']['value'] == 'http://$(PROD_CONDUIT_SERVER_SERVICE_HOST):8080', '换发布名后仍指向自己的 server')
b = p['conduit-backup']['spec']['template']['spec']; claim = [v['persistentVolumeClaim']['claimName'] for v in b['volumes'] if v['name'] == 'influx'][0]
check(claim == 'data-conduit-influxdb-0', '备份读的是时序库的数据卷')
x = load('external'); check(set(pods(x)) == {'conduit-server', 'conduit-transport', 'conduit-web', 'conduit-monitoring'}, '全用外部数据服务时只剩应用与监控')
cm = lambda n: next(y for y in load(n) if y['kind'] == 'ConfigMap' and y['metadata']['name'].endswith('-monitoring'))['data']
exp = lambda n: {r['labels']['job']: r['expr'] for r in yaml.safe_load(cm(n)['expected.yml'])['groups'][0]['rules']}
check(exp('default') == {'conduit-server': 'vector(2)', 'conduit-transport': 'vector(2)', 'redis': 'vector(1)', 'emqx': 'vector(1)', 'influxdb': 'vector(1)', 'backup': 'vector(1)'}, '应有份数取自部署参数')
check(set(exp('external')) == {'conduit-server', 'conduit-transport', 'redis'}, '外部数据服务不判断份数')
check(bool(yaml.safe_load(cm('default')['prometheus.yml'])['scrape_configs']), '抓取配置是合法的 YAML')
roles = [r for y in load('default') if y['kind'] == 'Role' for r in y['rules']]
check(all(set(r['verbs']) <= {'get', 'list', 'watch'} and set(r['resources']) == {'pods'} for r in roles) and not [y for y in load('default') if y['kind'].startswith('ClusterRole')], '权限只读，只限本命名空间的 Pod 名单')
check(not [y for y in load('default') if y['kind'] == 'DaemonSet' and y['spec']['template']['spec'].get('hostNetwork')], '采集程序不占机器端口')
check(not [y for y in load('nomon') if 'monitoring' in y['metadata']['name'] or y['kind'] in ('ClusterRole', 'DaemonSet')], '关掉监控后不留任何东西')
check(env(pods(x)['conduit-server'])['INFLUX_URL']['value'] == 'https://i.example', '外部时序库地址')
check('i.example 443' in pods(x)['conduit-server']['spec']['template']['spec']['initContainers'][0]['args'], '外部地址没写端口时按协议取')
same = lambda k: pods(load('default'))[k]['spec']['template'] == pods(load('newtag'))[k]['spec']['template']
check(all(same(f'conduit-{x}') for x in ('postgresql', 'redis', 'influxdb', 'emqx', 'backup')), '只换应用版本时，数据服务不重启')
check(not any(same(f'conduit-{x}') for x in ('server', 'transport', 'web')), '换版本时应用会更新')
check(not [y for y in load('single') if y['kind'] == 'PodDisruptionBudget'], '单份时不设驱逐保护（否则机器无法维护）')
sys.exit(failed)
P
((FAILED)) && { echo FAILED; exit 1; }; echo PASS
