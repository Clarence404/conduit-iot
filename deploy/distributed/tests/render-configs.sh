#!/usr/bin/env bash
# 分布式部署包静态检查：不启动任何服务，只用一次性容器（--network none，不用宿主机网络）渲染并校验配置。
#
# 做什么：
#   1. 以 .env.example 为底，填入三组示例地址（192.0.2.11~13，文档保留网段，VIP 192.0.2.10），
#      分别以节点 1 / 2 / 3 执行 docker compose config（节点 1 加 --profile node1），并逐项核对编排结果
#      （容器名前缀、host 网络、会话上限、连接地址、复制确认、端口、profile 划分）。
#   2. 用 docker compose build 以一次性标签构建 Patroni 与 keepalived 镜像（结束时删除）。
#   3. 对每个节点，取 compose 解析后的入口命令、环境变量与只读挂载，在一次性容器里走与正式启动相同的 sed 渲染，
#      再交给各组件自己的校验器：haproxy -c、keepalived -t、patroni --validate-config、promtool check config；
#      Redis / 哨兵无配置检查模式，改为在容器内以渲染出的配置启动后用 redis-cli 回读（CONFIG GET、INFO、SENTINEL MASTER）；
#      etcd 以 compose 中的参数启动 3 秒，确认参数合法、进程仍在运行；EMQX（节点 1）以渲染结果启动，
#      用 emqx ctl 回读集群、监听器、会话上限与 zone transport 的实际取值。
#   4. Patroni 的 post_bootstrap 脚本对一个临时 initdb 的实例执行，确认建出 conduit 用户与库。
#
# 用法：deploy/distributed/tests/render-configs.sh（在有 Docker 的 Linux 主机上，从仓库副本中执行）
# 需要：docker、docker compose ≥ 2.24.4、python3；构建 Patroni / keepalived 镜像需要能访问 apt / PyPI / apk 源。
# 环境变量：SKIP_EMQX=1 跳过 EMQX 启动检查（约 30 秒）；SKIP_BUILD=1 跳过镜像构建及依赖它的检查。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
PKG="$ROOT/deploy/distributed"
COMPOSE="$PKG/docker-compose.yml"
EXAMPLE="$PKG/.env.example"
RUN_ID="t$$$(date +%s)"
TMP="$(mktemp -d)"
TEST_PATRONI_IMAGE="conduit-dist-test/patroni:$RUN_ID"
TEST_KEEPALIVED_IMAGE="conduit-dist-test/keepalived:$RUN_ID"
CONTAINERS=()

cleanup() {
  for c in "${CONTAINERS[@]:-}"; do [ -n "$c" ] && docker rm -f "$c" >/dev/null 2>&1 || true; done
  docker image rm -f "$TEST_PATRONI_IMAGE" "$TEST_KEEPALIVED_IMAGE" >/dev/null 2>&1 || true
  rm -rf "$TMP"
}
trap cleanup EXIT

fail=0
ok()  { echo "ok   $*"; }
bad() { echo "FAIL $*" >&2; fail=1; }

for f in "$COMPOSE" "$EXAMPLE" "$PKG/docker/patroni.Dockerfile" "$PKG/docker/keepalived.Dockerfile" \
         "$PKG/patroni/patroni.yml.tpl" "$PKG/patroni/post-bootstrap.sh" "$PKG/redis/redis.conf.tpl" \
         "$PKG/redis/sentinel.conf.tpl" "$PKG/haproxy/haproxy.cfg.tpl" "$PKG/keepalived/keepalived.conf.tpl" \
         "$PKG/prometheus/prometheus.yml.tpl"; do
  [ -f "$f" ] || { echo "FAIL 缺少文件 ${f#$ROOT/}" >&2; exit 1; }
done

# ── 1. 三个节点的 .env 与 compose 解析结果 ─────────────────────────
mkenv() { # 节点号 → $TMP/nodeN.env
  local n="$1"
  sed -e "s/^NODE_ID=.*/NODE_ID=$n/" \
      -e "s/^NODE_ADDR=.*/NODE_ADDR=192.0.2.1$n/" \
      -e "s/^NODE_PRIORITY=.*/NODE_PRIORITY=$((120 - 10 * n))/" "$EXAMPLE" > "$TMP/node$n.env"
  printf '\nPATRONI_IMAGE=%s\nKEEPALIVED_IMAGE=%s\n' "$TEST_PATRONI_IMAGE" "$TEST_KEEPALIVED_IMAGE" >> "$TMP/node$n.env"
}
dc() { # 节点号 compose 参数...
  local n="$1"; shift
  local prof=(); [ "$n" = 1 ] && prof=(--profile node1); [ "$n" = 2 ] && prof=(--profile monitor)
  docker compose -f "$COMPOSE" --env-file "$TMP/node$n.env" "${prof[@]}" "$@"
}

for n in 1 2 3; do
  mkenv "$n"
  if dc "$n" config -q; then ok "node$n: docker compose config -q"; else bad "node$n: docker compose config -q"; continue; fi
  dc "$n" config --format json > "$TMP/node$n.json"
  python3 - "$n" "$TMP/node$n.json" <<'PY' || fail=1
import json, sys
n = int(sys.argv[1]); cfg = json.load(open(sys.argv[2]))
addr = f"192.0.2.1{n}"; vip = "192.0.2.10"
nodes = ["192.0.2.11", "192.0.2.12", "192.0.2.13"]
svcs = cfg["services"]; failed = False
def check(cond, msg):
    global failed
    print(("ok   " if cond else "FAIL ") + f"node{n}: {msg}", file=sys.stdout if cond else sys.stderr)
    failed |= not cond
def env(s): return svcs.get(s, {}).get("environment", {}) or {}
def ports(s): return [(p.get("host_ip"), str(p.get("published")), int(p.get("target"))) for p in svcs.get(s, {}).get("ports", []) or []]

check(cfg.get("name") == "conduit-dist", "项目名 conduit-dist")
for s, d in svcs.items():
    check(d.get("container_name", "").startswith("conduit-dist-"), f"{s} 容器名 {d.get('container_name')} 以 conduit-dist- 开头")
    img = d.get("image", "")
    if img or "build" not in d:
        check(":" in img and not img.endswith(":latest"), f"{s} 镜像固定版本 {img}")
    else:
        # 应用镜像由 standalone 的 Dockerfile 在本机构建，基础镜像在 Dockerfile 中固定版本
        check(bool(d["build"].get("dockerfile")), f"{s} 本机构建（{d['build'].get('dockerfile')}）")
host_net = ["etcd", "postgres", "redis", "sentinel", "emqx", "haproxy", "keepalived"]
for s in host_net:
    check(svcs.get(s, {}).get("network_mode") == "host", f"{s} network_mode host")
    check(not svcs.get(s, {}).get("ports"), f"{s} 不发布端口（host 网络）")
for s in ["conduit-server", "conduit-transport", "conduit-web"]:
    check(s in svcs and svcs[s].get("network_mode") != "host", f"{s} 走桥接网络")
check("conduit-transport-2" not in svcs, "每台只有一个 transport")
node1_only = ["influxdb", "mailpit", "simulator", "grafana"]
for s in node1_only:
    check((s in svcs) == (n == 1), f"{s} 只在节点 1（profile node1）")
for s in ["prometheus", "alertmanager", "redis-exporter"]:
    check((s in svcs) == (n in (1, 2)), f"{s} 在节点 1、2")
check("node-exporter" in svcs, "node-exporter 三台都有")

e = env("emqx")
check(e.get("EMQX_NODE__NAME") == f"emqx@{addr}", "EMQX 节点名 emqx@NODE_ADDR")
check(e.get("EMQX_CLUSTER__DISCOVERY_STRATEGY") == "static", "EMQX 静态发现")
check(e.get("EMQX_CLUSTER__STATIC__SEEDS") == "[" + ",".join(f'"emqx@{a}"' for a in nodes) + "]", "EMQX 种子为三个节点")
check(bool(e.get("EMQX_NODE__COOKIE")), "EMQX cookie 来自 .env")
check(e.get("CONDUIT_AUTH_URL") == f"http://{vip}:8091", "EMQX 鉴权回调经 VIP")
for k, v in {"EMQX_MQTT__MAX_MQUEUE_LEN": "50000", "EMQX_FORCE_SHUTDOWN__MAX_MAILBOX_SIZE": "10000",
             "EMQX_FORCE_SHUTDOWN__MAX_HEAP_SIZE": "256MB", "EMQX_MQTT__MAX_INFLIGHT": "512",
             "EMQX_ZONES__TRANSPORT__FORCE_SHUTDOWN__MAX_MAILBOX_SIZE": "200000",
             "EMQX_ZONES__TRANSPORT__MQTT__MAX_MQUEUE_LEN": "60000",
             "EMQX_MQTT__SHARED_SUBSCRIPTION_STRATEGY": "local",
             "EMQX_DURABLE_SESSIONS__ENABLE": "false",
             "CONDUIT_EMQX_API_ROLE": "administrator",
             "EMQX_LISTENERS__TCP__DEFAULT__BIND": f"{addr}:21883",
             "EMQX_LISTENERS__TCP__INTERNAL__BIND": f"{addr}:21884",
             "EMQX_DASHBOARD__LISTENERS__HTTP__BIND": f"{addr}:28083"}.items():
    check(e.get(k) == v, f"EMQX {k}={v}（实际 {e.get(k)}）")
check(e.get("EMQX_FORCE_SHUTDOWN__ENABLE", "true") == "true", "EMQX 强杀开启")

sentinels = ",".join(f"{a}:26379" for a in nodes)
for s in ["conduit-server", "conduit-transport"]:
    e = env(s)
    check(e.get("SPRING_DATA_REDIS_SENTINEL_MASTER") == "conduit", f"{s} 哨兵主库名 conduit")
    check(e.get("SPRING_DATA_REDIS_SENTINEL_NODES") == sentinels, f"{s} 哨兵地址")
    check(e.get("CONDUIT_BUS_REPLICA_ACKS") == "1", f"{s} CONDUIT_BUS_REPLICA_ACKS=1")
    check(e.get("CONDUIT_REDIS_DEAD_PEER_TIMEOUT") == "10s", f"{s} Redis 死连接检测 10s")
    check(e.get("SPRING_DATA_REDIS_CONNECT_TIMEOUT") == "3s", f"{s} Redis 连接超时 3s")
e = env("redis")
check(e.get("REDIS_REPL_BACKLOG_SIZE") == "512mb", f"redis 复制积压 512mb（实际 {e.get('REDIS_REPL_BACKLOG_SIZE')}）")
check(e.get("REDIS_REPLICA_OUTPUT_BUFFER_LIMIT") == "1gb 512mb 120",
      f"redis 从库输出缓冲 1gb 512mb 120（实际 {e.get('REDIS_REPLICA_OUTPUT_BUFFER_LIMIT')}）")
e = env("conduit-server")
check(e.get("SPRING_DATASOURCE_URL") == "jdbc:postgresql://" + ",".join(f"{a}:15432" for a in nodes)
      + "/conduit?targetServerType=primary&connectTimeout=3&socketTimeout=60&tcpKeepAlive=true", "server JDBC 多主机地址与失联超时")
check(e.get("INFLUX_URL") == "http://192.0.2.11:28181", "server InfluxDB 指向节点 1")
check(e.get("SPRING_MAIL_HOST") == "192.0.2.11", "server 邮件发往节点 1 的 Mailpit")
check(ports("conduit-server") == [(addr, "28091", 8080)], f"server 发布到 NODE_ADDR:28091（{ports('conduit-server')}）")
e = env("conduit-transport")
check(e.get("EMQX_HOST") == addr and e.get("EMQX_PORT") == "21884", "transport 连本机 EMQX 内部监听器")
check(e.get("CONDUIT_TRANSPORT_MONITOR_BASE_URL") == f"http://{addr}:28083", "transport 会话监控指本机 dashboard")
check(e.get("TRANSPORT_POOL_SIZE") == "16", "K 缺省 16")
check(env("conduit-web").get("CONDUIT_API_UPSTREAM") == f"http://{vip}:8091", "web 上游为 VIP API 端口")
check(env("conduit-web").get("CONDUIT_INGEST_UPSTREAM") == f"http://{vip}:8091", "HTTP 上报经 VIP")
check(ports("conduit-web") == [(addr, "28090", 80)], "web 发布到 NODE_ADDR:28090")
caps = set(svcs.get("keepalived", {}).get("cap_add", []))
check({"NET_ADMIN", "NET_BROADCAST", "NET_RAW"} <= caps, "keepalived cap_add")
if n == 1:
    e = env("simulator")
    check(e.get("MQTT_HOST") == vip and e.get("MQTT_PORT") == "1883", "模拟器经 VIP 接入")
    check(str(svcs["influxdb"].get("mem_limit")) in ("4g", "4294967296"), f"InfluxDB 内存上限 4g（{svcs['influxdb'].get('mem_limit')}）")
    check(ports("influxdb") == [(addr, "28181", 8181)], "InfluxDB 发布到节点 1 地址")
    e = env("backup")
    check(e.get("PGHOST") == ",".join(nodes) and e.get("PGTARGETSESSIONATTRS") == "read-write", "备份按三台地址找数据库主库")
    check(e.get("PGUSER") == "postgres" and e.get("BACKUP_DB_OWNER") == "conduit", "备份用超级用户、恢复的库归应用用户")
    check(not svcs["backup"].get("depends_on"), "备份不依赖本机数据库")
sys.exit(1 if failed else 0)
PY
done

# ── 2. 构建一次性标签的 Patroni / keepalived 镜像 ─────────────────────
built=0
if [ "${SKIP_BUILD:-0}" != 1 ]; then
  if dc 1 build postgres keepalived >"$TMP/build.log" 2>&1; then
    built=1; ok "构建 Patroni / keepalived 镜像"
  else
    tail -30 "$TMP/build.log" >&2; bad "构建 Patroni / keepalived 镜像"
  fi
else
  echo "skip 镜像构建（SKIP_BUILD=1）"
fi

# ── 3. 在一次性容器中走正式的渲染路径并校验 ─────────────────────────
# 由 compose 解析结果生成 docker run 参数：镜像、入口、环境变量、只读绑定挂载、ulimit；
# 不带端口与数据卷，网络一律 none（不连外部、不用宿主机网络），允许绑定非本机地址以便组件按 NODE_ADDR 监听。
# 用法：svc_run 节点号 服务 [额外 docker 参数...] -- [替换后的 command...]
svc_run() {
  local n="$1" s="$2"; shift 2
  python3 - "$TMP/node$n.json" "$s" "$@" > "$TMP/argv" <<'PY'
import json, os, sys
cfg = json.load(open(sys.argv[1])); s = sys.argv[2]; rest = sys.argv[3:]
i = rest.index("--"); extra, cmd = rest[:i], rest[i + 1:]
d = cfg["services"][s]
# 缺省 --network none；SVC_NET=container:<名> 时加入辅助容器的网络命名空间（该模式下不能设 sysctl）
net = os.environ.get("SVC_NET")
argv = ["docker", "run"] + (["--network", net] if net else ["--network", "none", "--sysctl", "net.ipv4.ip_nonlocal_bind=1"])
for k, v in (d.get("environment") or {}).items():
    argv += ["-e", f"{k}={'' if v is None else v}"]
for v in d.get("volumes") or []:
    if v.get("type") == "bind":
        argv += ["-v", f"{v['source']}:{v['target']}:ro"]
nofile = (d.get("ulimits") or {}).get("nofile")
if nofile:
    argv += ["--ulimit", f"nofile={nofile['soft']}:{nofile['hard']}"]
# 额外参数放在环境变量之后：同名 -e 以后出现的为准，校验时可覆盖个别变量（如 keepalived 的网卡）
argv += extra
ep = d.get("entrypoint") or []
if ep:
    argv += ["--entrypoint", ep[0]]
argv.append(d["image"])
# compose config 输出保留了 $$ 转义（运行时才还原为 $），这里按 compose 的运行时语义还原
argv += [a.replace("$$", "$") for a in ep[1:] + (cmd if cmd else (d.get("command") or []))]
sys.stdout.write("\0".join(argv))
PY
  local argv=(); while IFS= read -r -d '' a; do argv+=("$a"); done < <(cat "$TMP/argv"; printf '\0')
  "${argv[@]}"
}
has() { # 名称 文件 固定串
  if grep -qF -- "$3" "$2"; then ok "$1: $3"; else bad "$1: 缺少 $3"; fi
}
lacks() {
  if grep -qF -- "$3" "$2"; then bad "$1: 不应含 $3"; else ok "$1: 不含 $3"; fi
}

for n in 1 2 3; do
  [ -f "$TMP/node$n.json" ] || continue
  addr="192.0.2.1$n"

  # HAProxy：haproxy -c，并核对三组后端
  if svc_run "$n" haproxy --rm -- sh -c 'haproxy -c -f /tmp/haproxy.cfg && cat /tmp/haproxy.cfg' >"$TMP/haproxy.$n" 2>&1; then
    ok "node$n: haproxy -c"
  else
    cat "$TMP/haproxy.$n" >&2; bad "node$n: haproxy -c"
  fi
  for s in "bind 0.0.0.0:1883" "bind 0.0.0.0:8090" "bind 0.0.0.0:8091" "balance leastconn" \
           "server emqx1 192.0.2.11:21883" "server emqx2 192.0.2.12:21883" "server emqx3 192.0.2.13:21883" \
           "server api1 192.0.2.11:28091" "server api3 192.0.2.13:28091" "server web2 192.0.2.12:28090" \
           "option httpchk GET /actuator/health/liveness" "inter 2s fall 2 rise 2" "bind 127.0.0.1:28404" \
           "set-timeout server 300s if" "set-timeout client 300s if"; do
    has "node$n haproxy" "$TMP/haproxy.$n" "$s"
  done

  # 辅助网络命名空间：只有回环与一块 dummy 网卡 d0，并把三个示例地址加到 lo 上。
  # keepalived（VRRP 不能用 lo）以 d0 作为 VIP 网卡做 -t；Patroni 的校验器要求 etcd 地址 TCP 可达，也在这里进行
  helper="conduit-dist-test-net-$RUN_ID-$n"
  if [ "$built" = 1 ]; then
    CONTAINERS+=("$helper")
    docker run -d --rm --network none --cap-add NET_ADMIN --name "$helper" --entrypoint sh "$TEST_KEEPALIVED_IMAGE" \
      -c 'ip link add d0 type dummy && ip link set d0 up && for a in 11 12 13; do ip addr add 192.0.2.$a/32 dev lo; done; sleep 600' >/dev/null
    sleep 1
  fi

  # keepalived：keepalived -t
  if [ "$built" = 1 ]; then
    if SVC_NET="container:$helper" svc_run "$n" keepalived --rm -e VIP_INTERFACE=d0 -- sh -c 'keepalived -t -l -f /tmp/keepalived.conf && cat /tmp/keepalived.conf' \
         >"$TMP/keepalived.$n" 2>&1; then
      ok "node$n: keepalived -t"
    else
      cat "$TMP/keepalived.$n" >&2; bad "node$n: keepalived -t"
    fi
    has "node$n keepalived" "$TMP/keepalived.$n" "unicast_src_ip $addr"
    lacks "node$n keepalived" "$TMP/keepalived.$n" "    $addr"
    for a in 192.0.2.11 192.0.2.12 192.0.2.13; do
      [ "$a" = "$addr" ] || has "node$n keepalived" "$TMP/keepalived.$n" "    $a"
    done
    for s in "priority $((120 - 10 * n))" "advert_int 1" "virtual_router_id 61" "192.0.2.10/24 dev d0" \
             "interval 1" "fall 2" "weight -30" "127.0.0.1 1883"; do
      has "node$n keepalived" "$TMP/keepalived.$n" "$s"
    done
  fi

  # Redis：以渲染出的配置启动，回读关键配置与主从角色
  if svc_run "$n" redis --rm -- sh -c '
      redis-server /data/redis.conf --daemonize yes >/dev/null && sleep 1
      p=$(sed -n "s/^port //p" /data/redis.conf)
      for k in appendonly appendfsync min-replicas-to-write min-replicas-max-lag replica-announce-ip replica-announce-port port protected-mode repl-backlog-size client-output-buffer-limit; do
        echo "$k=$(redis-cli -p "$p" CONFIG GET "$k" | sed -n 2p)"
      done
      redis-cli -p "$p" INFO replication | tr -d "\r" | grep -E "^(role|master_host|master_port):"' >"$TMP/redis.$n" 2>&1; then
    ok "node$n: Redis 以渲染配置启动"
  else
    cat "$TMP/redis.$n" >&2; bad "node$n: Redis 以渲染配置启动"
  fi
  for s in appendonly=yes appendfsync=always min-replicas-to-write=1 min-replicas-max-lag=10 \
           "replica-announce-ip=$addr" replica-announce-port=16379 port=16379            repl-backlog-size=536870912 "slave 1073741824 536870912 120"; do
    has "node$n redis" "$TMP/redis.$n" "$s"
  done
  if [ "$n" = 1 ]; then has "node$n redis" "$TMP/redis.$n" "role:master"
  else has "node$n redis" "$TMP/redis.$n" "role:slave"; has "node$n redis" "$TMP/redis.$n" "master_host:192.0.2.11"; fi

  # 哨兵：启动后回读监视的主库与参数
  if svc_run "$n" sentinel --rm -- sh -c '
      redis-server /data/sentinel.conf --sentinel --daemonize yes >/dev/null && sleep 1
      p=$(sed -n "s/^port //p" /data/sentinel.conf)
      redis-cli -p "$p" SENTINEL MASTER conduit | paste - - | tr "\t" "="
      redis-cli -p "$p" SENTINEL CONFIG GET announce-ip | paste - - | tr "\t" "="' >"$TMP/sentinel.$n" 2>&1; then
    ok "node$n: 哨兵以渲染配置启动"
  else
    cat "$TMP/sentinel.$n" >&2; bad "node$n: 哨兵以渲染配置启动"
  fi
  for s in ip=192.0.2.11 port=16379 quorum=2 down-after-milliseconds=5000 failover-timeout=20000 "announce-ip=$addr"; do
    has "node$n sentinel" "$TMP/sentinel.$n" "$s"
  done

  # Patroni：patroni --validate-config。加入辅助网络命名空间，并在 etcd 客户端端口上开一个只 listen 的套接字
  if [ "$built" = 1 ]; then
    if SVC_NET="container:$helper" svc_run "$n" postgres --rm -- sh -c '
        python3 -c "import socket,time; s=socket.socket(); s.bind((\"0.0.0.0\", $ETCD_CLIENT_PORT)); s.listen(64); time.sleep(60)" &
        sleep 1
        patroni --validate-config /tmp/patroni.yml && echo VALID && cat /tmp/patroni.yml' \
         >"$TMP/patroni.$n" 2>&1 && grep -q '^VALID$' "$TMP/patroni.$n"; then
      ok "node$n: patroni --validate-config"
    else
      cat "$TMP/patroni.$n" >&2; bad "node$n: patroni --validate-config"
    fi
    docker rm -f "$helper" >/dev/null 2>&1 || true
    for s in "name: node$n" "connect_address: $addr:18008" "connect_address: $addr:15432" \
             "hosts: 192.0.2.11:12379,192.0.2.12:12379,192.0.2.13:12379" "synchronous_mode: true" \
             "ttl: 20" "loop_wait: 5" "retry_timeout: 5" "use_pg_rewind: true"              "remove_data_directory_on_rewind_failure: true" "remove_data_directory_on_diverged_timelines: true"; do
      has "node$n patroni" "$TMP/patroni.$n" "$s"
    done
    # 不得单独配置没有口令的 rewind 用户（pg_rewind 应沿用超级用户）
    lacks "node$n patroni" "$TMP/patroni.$n" "    rewind:"
  fi

  # etcd：按 compose 参数启动 3 秒，参数非法会立即退出
  cname="conduit-dist-test-etcd-$RUN_ID-$n"; CONTAINERS+=("$cname")
  if svc_run "$n" etcd -d --name "$cname" -- >/dev/null 2>"$TMP/etcd.err.$n"; then
    sleep 3
    if [ "$(docker inspect -f '{{.State.Running}}' "$cname" 2>/dev/null)" = true ]; then
      ok "node$n: etcd 以 compose 参数启动（等待对端）"
    else
      docker logs "$cname" 2>&1 | tail -20 >&2; bad "node$n: etcd 以 compose 参数启动"
    fi
    docker logs "$cname" >"$TMP/etcd.$n" 2>&1 || true
    has "node$n etcd" "$TMP/etcd.$n" "http://$addr:12380"
    docker rm -f "$cname" >/dev/null 2>&1 || true
  else
    cat "$TMP/etcd.err.$n" >&2; bad "node$n: etcd 容器启动"
  fi
done

# ── 4. 节点 1 专属：Prometheus、post_bootstrap、EMQX 实际取值 ──────────
if [ -f "$TMP/node1.json" ]; then
  if svc_run 1 prometheus --rm -- promtool check config /tmp/prometheus.yml >"$TMP/prom" 2>&1; then
    ok "node1: promtool check config"
  else
    # promtool 校验的是渲染结果，渲染由入口完成；入口之后 exec 的命令被替换为 promtool
    cat "$TMP/prom" >&2; bad "node1: promtool check config"
  fi
  svc_run 1 prometheus --rm -- cat /tmp/prometheus.yml >"$TMP/prom.yml" 2>&1 || true
  for s in '"192.0.2.11:28091"' '"192.0.2.13:28091"' '"192.0.2.12:28081"' '"192.0.2.13:28083"' "redis://192.0.2.12:16379"; do
    has "node1 prometheus" "$TMP/prom.yml" "$s"
  done

  if [ "$built" = 1 ]; then
    if svc_run 1 postgres --rm -- sh -c '
        set -e; initdb -D /tmp/pg -U postgres >/dev/null
        pg_ctl -D /tmp/pg -o "-k /tmp -c listen_addresses=" -w start >/dev/null
        sh /conduit/post-bootstrap.sh "host=/tmp port=5432 user=postgres dbname=postgres"
        psql -h /tmp -U postgres -Atc "select rolname, rolcanlogin, rolpassword like '"'"'SCRAM-SHA-256%'"'"' from pg_authid where rolname = '"'"'$POSTGRES_USER'"'"'"
        psql -h /tmp -U postgres -Atc "select datname, pg_get_userbyid(datdba) from pg_database where datname = '"'"'$POSTGRES_DB'"'"'"' \
        >"$TMP/postboot" 2>&1; then
      ok "node1: post_bootstrap 脚本执行"
    else
      cat "$TMP/postboot" >&2; bad "node1: post_bootstrap 脚本执行"
    fi
    has "node1 post_bootstrap" "$TMP/postboot" "conduit|t|t"
    has "node1 post_bootstrap" "$TMP/postboot" "conduit|conduit"
  fi

  if [ "${SKIP_EMQX:-0}" != 1 ]; then
    # emqx ctl 经 Erlang 分布式连接节点 emqx@192.0.2.11，该地址必须真在本网络命名空间的网卡上（只允许非本机绑定不够），
    # 所以同样先起辅助命名空间把示例地址加到 lo 上
    cname="conduit-dist-test-emqx-$RUN_ID"; ehelper="conduit-dist-test-net-$RUN_ID-emqx"; CONTAINERS+=("$cname" "$ehelper")
    docker run -d --rm --network none --cap-add NET_ADMIN --name "$ehelper" --entrypoint sh alpine:3.24.3       -c 'for a in 11 12 13; do ip addr add 192.0.2.$a/32 dev lo; done; sleep 600' >/dev/null
    sleep 1
    if SVC_NET="container:$ehelper" svc_run 1 emqx -d --name "$cname" -- >/dev/null 2>"$TMP/emqx.err"; then
      up=0
      for _ in $(seq 1 45); do
        if docker exec "$cname" /opt/emqx/bin/emqx ctl status >/dev/null 2>&1; then up=1; break; fi
        sleep 2
      done
      if [ "$up" = 1 ]; then
        ok "node1: EMQX 以渲染配置启动"
        for k in node cluster rpc listeners force_shutdown mqtt zones durable_sessions; do
          echo "## $k"; docker exec "$cname" /opt/emqx/bin/emqx ctl conf show "$k" 2>&1
        done >"$TMP/emqx.conf"
        docker exec "$cname" cat /opt/emqx/etc/base.hocon >"$TMP/emqx.base" 2>&1
        has "node1 emqx" "$TMP/emqx.base" 'url = "http://192.0.2.10:8091/internal/mqtt/auth"'
        for s in 'name = "emqx@192.0.2.11"' 'discovery_strategy = static' '"emqx@192.0.2.12"' '"emqx@192.0.2.13"' \
                 'bind = "192.0.2.11:21883"' 'bind = "192.0.2.11:21884"' 'max_mqueue_len = 50000' \
                 'max_mailbox_size = 10000' 'max_mailbox_size = 200000' \
                 'max_mqueue_len = 60000' 'shared_subscription_strategy = local'; do
          has "node1 emqx" "$TMP/emqx.conf" "$s"
        done
        if grep -qE 'max_heap_size = "?256MB"?' "$TMP/emqx.conf"; then ok "node1 emqx: max_heap_size = 256MB"
        else sed -n '/^## force_shutdown/,/^## mqtt/p' "$TMP/emqx.conf" >&2; bad "node1 emqx: max_heap_size = 256MB"; fi
        echo "---- EMQX 实际监听的 TCP 端口（供 README 列出集群端口）----"
        docker exec "$cname" cat /proc/net/tcp /proc/net/tcp6 2>/dev/null \
          | awk '$4 == "0A" { split($2, a, ":"); print a[2] }' | sort -u \
          | while read -r h; do printf '%d\n' "0x$h"; done | sort -n | tr '\n' ' '; echo
        echo "---- EMQX rpc / dist（供 README 列端口）----"
        sed -n '/^## rpc/,/^## listeners/p' "$TMP/emqx.conf" | grep -Ei 'port|discovery|driver' || true
        docker exec "$cname" sh -c 'ls /opt/emqx/releases/*/vm.args >/dev/null 2>&1 && grep -h -E "dist|port" /opt/emqx/releases/*/vm.args' 2>/dev/null || true
      else
        docker logs "$cname" 2>&1 | tail -40 >&2; bad "node1: EMQX 以渲染配置启动"
      fi
      docker rm -f "$cname" >/dev/null 2>&1 || true
    else
      cat "$TMP/emqx.err" >&2; bad "node1: EMQX 容器启动"
    fi
    docker rm -f "$ehelper" >/dev/null 2>&1 || true
  else
    echo "skip EMQX 启动检查（SKIP_EMQX=1）"
  fi
fi

[ "$fail" = 0 ] && echo "PASS" || { echo "FAILED" >&2; exit 1; }
