#!/usr/bin/env python3
"""分布式部署（deploy/distributed）集群状态检查，只读。

在三台节点上各执行一次（或用 --docker-host 经 Docker API 远程执行）：

    python check.py --env .env [--docker-host tcp://192.0.2.11:2375]

输出七项：VIP 归属、EMQX 集群成员、Patroni 主从、Redis 哨兵与从库数、transport 身份租约持有数、
HAProxy 后端状态、上行流消费组积压。任一项取不到时打印原因并继续，从不因单项失败而退出。

约定：
- 只调用 docker CLI（docker exec 到 conduit-dist-* 容器内执行 redis-cli / patronictl / emqx ctl / wget / ip），
  只用 Python 标准库；
- 不读取、不打印任何口令：只从 .env 取节点地址、端口与 VIP，子进程输出也只截取前几行；
- 不改动任何东西：全部是查询命令。

退出码：0 = 全部取到且无明显异常；1 = 有取不到的项或发现异常（便于演练时脚本化判断）。
"""
import argparse
import os
import re
import subprocess
import sys

# 本脚本需要的 .env 键与缺省值（与 docker-compose.yml 中的缺省一致）。不读取任何口令类键
ENV_DEFAULTS = {
    "NODE_ID": "",
    "NODE_ADDR": "",
    "VIP": "",
    "REDIS_PORT": "16379",
    "SENTINEL_PORT": "26379",
    "HAPROXY_STATS_PORT": "28404",
    "DIST_MQTT_PORT": "1883",
}

# 容器名固定（docker-compose.yml 中的 container_name）
C_KEEPALIVED = "conduit-dist-keepalived"
C_EMQX = "conduit-dist-emqx"
C_PG = "conduit-dist-postgres"
C_REDIS = "conduit-dist-redis"
C_SENTINEL = "conduit-dist-sentinel"
C_HAPROXY = "conduit-dist-haproxy"

STREAM_UP = "conduit:stream:up"
STREAM_GROUP = "conduit-server"
LEASE_PATTERN = "conduit:transport:id:*"
SENTINEL_MASTER = "conduit"

# 汇总：每项结果记入这里，最后据此决定退出码
problems = []


def load_env(path):
    """读取 .env 中本脚本需要的键（忽略注释与行内注释；不处理 ${} 插值）。

    返回字典；文件不存在时返回缺省值并在调用方提示。口令类键不在 ENV_DEFAULTS 中，不会被读入内存。
    """
    values = dict(ENV_DEFAULTS)
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, _, val = line.partition("=")
                key = key.strip()
                if key not in ENV_DEFAULTS:
                    continue
                # 去掉行内注释（值前有空白再跟 #）与引号
                val = re.split(r"\s+#", val, maxsplit=1)[0].strip().strip('"').strip("'")
                if val:
                    values[key] = val
    except OSError as e:
        print("  （读取 %s 失败：%s，使用缺省端口）" % (path, e.strerror or e))
    return values


def run(args, docker_host=None, timeout=15):
    """执行命令，返回 (成功?, 输出或失败原因)。

    docker 不存在、超时、非零退出都不抛异常：失败原因取 stderr / stdout 的第一行（截断到 200 字符）。
    """
    env = dict(os.environ)
    if docker_host:
        env["DOCKER_HOST"] = docker_host
    try:
        p = subprocess.run(args, capture_output=True, text=True, timeout=timeout, env=env,
                           encoding="utf-8", errors="replace")
    except FileNotFoundError:
        return False, "找不到命令 %s（本机没有安装 Docker CLI？）" % args[0]
    except subprocess.TimeoutExpired:
        return False, "命令超时（%d 秒）" % timeout
    except OSError as e:
        return False, "执行失败：%s" % e
    if p.returncode != 0:
        msg = (p.stderr.strip() or p.stdout.strip() or "退出码 %d" % p.returncode)
        return False, msg.splitlines()[0][:200]
    return True, p.stdout


def dexec(container, cmd, docker_host, timeout=15):
    """在容器内执行命令（docker exec，不带 -it）。"""
    return run(["docker", "exec", container] + cmd, docker_host, timeout)


def section(title):
    print("\n== %s ==" % title)


def unavailable(reason):
    """打印「取不到」及原因，并计入问题清单。"""
    print("  取不到：%s" % reason)
    problems.append(reason)


def flat_pairs(text):
    """把 redis-cli 的「键 / 值逐行交替」输出按空行或重复的首键拆成字典列表（SENTINEL replicas、XINFO GROUPS 用）。"""
    lines = [l.strip() for l in text.splitlines() if l.strip() != ""]
    entries, cur, i = [], {}, 0
    # redis-cli 非 tty 输出为 "键\n值\n键\n值"，条目之间无分隔；以首个键重复作为新条目的开始
    first = lines[0] if lines else None
    while i + 1 < len(lines):
        k, v = lines[i], lines[i + 1]
        if k == first and cur:
            entries.append(cur)
            cur = {}
        cur[k] = v
        i += 2
    if cur:
        entries.append(cur)
    return entries


def check_vip(env, dh):
    """VIP 是否在本机：在 keepalived 容器（host 网络）里列本机地址。"""
    section("VIP（keepalived）")
    vip = env["VIP"]
    if not vip:
        return unavailable(".env 中没有 VIP")
    ok, out = dexec(C_KEEPALIVED, ["ip", "-4", "-o", "addr", "show"], dh)
    if not ok:
        return unavailable("无法读取本机地址：%s" % out)
    held = re.search(r"inet %s/" % re.escape(vip), out) is not None
    print("  VIP %s：%s" % (vip, "本机持有" if held else "不在本机"))
    ok2, logs = run(["docker", "logs", "--tail", "200", C_KEEPALIVED], dh)
    if ok2:
        # keepalived 日志写在 stderr，docker logs 合并到 stdout/stderr 两路，这里只看含状态切换的最后一行
        states = [l for l in (logs or "").splitlines() if "Entering" in l and "STATE" in l]
        if states:
            print("  最近的状态切换：%s" % states[-1].strip()[:160])


def check_emqx(env, dh):
    """EMQX 集群成员：emqx ctl cluster status。"""
    section("EMQX 集群")
    ok, out = dexec(C_EMQX, ["emqx", "ctl", "cluster", "status"], dh)
    if not ok:
        return unavailable("emqx ctl 失败：%s" % out)
    print("\n".join("  " + l for l in out.strip().splitlines()[:12]))
    nodes = parse_emqx_running(out)
    if nodes is None:
        # 解析不到成员段时不能当作通过：演练依赖这一项发现节点丢失
        unavailable("无法解析 emqx ctl cluster status 的 running_nodes（输出格式变化？）")
        return
    print("  运行中的节点数：%d（期望 3；挂一台时为 2）" % len(nodes))
    if len(nodes) < 3:
        problems.append("EMQX 运行节点数 %d < 3" % len(nodes))


def parse_emqx_running(text):
    """从 `emqx ctl cluster status` 输出解析 running_nodes，返回节点名列表；找不到该段返回 None。

    EMQX 5.10.5 实测输出是 Erlang map（键值用 =>，可跨多行，stopped_nodes 另列）：
    `Cluster status: #{running_nodes => ['emqx@a','emqx@b'], stopped_nodes => []}`。
    同时容忍 `running_nodes: [...]` 写法；只统计 running_nodes 方括号内的 emqx@ 节点名。
    """
    m = re.search(r"running_nodes\s*(?:=>|:)\s*\[([^\]]*)\]", text)
    if not m:
        return None
    return re.findall(r"emqx@[^'\",\s\]]+", m.group(1))


def self_test():
    """解析函数自检：真实输出（2 节点）、3 节点、3 挂 1，以及无法解析的输入。返回 0 / 1。"""
    base = os.path.join(os.path.dirname(os.path.abspath(__file__)), "tests", "fixtures")
    cases = [("emqx-cluster-status-real-2nodes.txt", 2), ("emqx-cluster-status-3nodes.txt", 3),
             ("emqx-cluster-status-2of3.txt", 2)]
    failed = 0
    for name, want in cases:
        with open(os.path.join(base, name), encoding="utf-8") as f:
            got = parse_emqx_running(f.read())
        ok = got is not None and len(got) == want
        failed += 0 if ok else 1
        print("%s %s：期望 %d，解析到 %s" % ("PASS" if ok else "FAIL", name, want, None if got is None else len(got)))
    ok = parse_emqx_running("something unexpected") is None
    failed += 0 if ok else 1
    print("%s 无法解析的输入返回 None" % ("PASS" if ok else "FAIL"))
    return 1 if failed else 0


def check_patroni(env, dh):
    """Patroni 主从与同步状态：patronictl list（配置文件由容器启动时渲染到 /tmp/patroni.yml）。"""
    section("PostgreSQL（Patroni）")
    ok, out = dexec(C_PG, ["patronictl", "-c", "/tmp/patroni.yml", "list"], dh, timeout=20)
    if not ok:
        return unavailable("patronictl 失败：%s" % out)
    print("\n".join("  " + l for l in out.strip().splitlines()))
    leaders = len(re.findall(r"\bLeader\b", out))
    if leaders != 1:
        problems.append("Patroni Leader 数为 %d" % leaders)
        print("  注意：Leader 数为 %d（期望 1）" % leaders)


def sentinel_master(env, dh):
    """向本机哨兵问当前 Redis 主库，返回 (host, port) 或 (None, 原因)。"""
    ok, out = dexec(C_SENTINEL, ["redis-cli", "-p", env["SENTINEL_PORT"], "SENTINEL",
                                 "get-master-addr-by-name", SENTINEL_MASTER], dh)
    if not ok:
        return None, "哨兵查询失败：%s" % out
    parts = [l.strip() for l in out.splitlines() if l.strip()]
    if len(parts) < 2:
        return None, "哨兵没有返回主库地址（尚未监控 %s？）" % SENTINEL_MASTER
    return (parts[0], parts[1]), None


def check_sentinel(env, dh):
    """哨兵认定的主库、从库数与健康状态、哨兵间互认数。"""
    section("Redis 哨兵")
    addr, why = sentinel_master(env, dh)
    if not addr:
        return unavailable(why)
    print("  主库：%s:%s" % addr)
    ok, out = dexec(C_SENTINEL, ["redis-cli", "-p", env["SENTINEL_PORT"], "SENTINEL",
                                 "replicas", SENTINEL_MASTER], dh)
    if not ok:
        return unavailable("取从库列表失败：%s" % out)
    replicas = flat_pairs(out)
    healthy = [r for r in replicas if "s_down" not in r.get("flags", "") and "disconnected" not in r.get("flags", "")]
    print("  从库：%d 个，其中健康 %d 个（期望 2；挂一台时为 1）" % (len(replicas), len(healthy)))
    for r in replicas:
        print("    %s:%s flags=%s lag=%ss" % (r.get("ip", "?"), r.get("port", "?"), r.get("flags", "?"),
                                              r.get("master-link-down-time", "?")))
    if len(healthy) < 2:
        problems.append("健康从库数 %d < 2" % len(healthy))
    ok, out = dexec(C_SENTINEL, ["redis-cli", "-p", env["SENTINEL_PORT"], "SENTINEL", "master", SENTINEL_MASTER], dh)
    if ok:
        info = flat_pairs(out)
        if info:
            m = info[0]
            print("  主库状态 flags=%s，已知哨兵数 %s（含本机，期望 3），quorum %s" %
                  (m.get("flags", "?"), int(m.get("num-other-sentinels", "0") or 0) + 1, m.get("quorum", "?")))


def redis_cli_on_master(env, dh, args):
    """经哨兵找到主库，从本机 redis 容器里对主库执行 redis-cli（只读命令）。返回 (成功?, 输出或原因)。"""
    addr, why = sentinel_master(env, dh)
    if not addr:
        return False, why
    return dexec(C_REDIS, ["redis-cli", "-h", addr[0], "-p", addr[1]] + args, dh, timeout=20)


def check_leases(env, dh):
    """transport 身份租约：按 owner（instanceId）统计持有数。"""
    section("transport 身份租约（conduit:transport:id:*）")
    ok, out = redis_cli_on_master(env, dh, ["--scan", "--pattern", LEASE_PATTERN, "--count", "1000"])
    if not ok:
        return unavailable(out)
    keys = [k.strip() for k in out.splitlines() if k.strip()]
    if not keys:
        print("  没有任何身份租约（transport 尚未启动？）")
        problems.append("没有身份租约")
        return
    counts = {}
    for k in keys:
        ok, v = redis_cli_on_master(env, dh, ["GET", k])
        owner = v.strip() if ok and v.strip() else "（读取失败）"
        counts[owner] = counts.get(owner, 0) + 1
    print("  共 %d 个身份被持有，实例数 %d" % (len(keys), len(counts)))
    for owner in sorted(counts):
        print("    %s：%d" % (owner, counts[owner]))
    ok, out = redis_cli_on_master(env, dh, ["GET", "conduit:transport:pool-size"])
    if ok and out.strip():
        pool = out.strip()
        print("  身份池大小 K = %s%s" % (pool, "" if pool == str(len(keys)) else "（有身份无人持有）"))
        if pool.isdigit() and int(pool) != len(keys):
            problems.append("身份未全部被持有：%d / %s" % (len(keys), pool))


def check_haproxy(env, dh):
    """HAProxy 后端状态：容器内经回环状态页读 CSV（busybox wget）。"""
    section("HAProxy 后端")
    url = "http://127.0.0.1:%s/stats;csv" % env["HAPROXY_STATS_PORT"]
    ok, out = dexec(C_HAPROXY, ["wget", "-q", "-O", "-", url], dh)
    if not ok:
        return unavailable("读取状态页失败：%s" % out)
    header, rows = None, []
    for line in out.splitlines():
        if line.startswith("# "):
            header = line[2:].split(",")
        elif line and header:
            rows.append(dict(zip(header, line.split(","))))
    bad = 0
    for r in rows:
        if r.get("svname") in ("FRONTEND", "BACKEND") or r.get("pxname") == "stats":
            continue
        status = r.get("status", "?")
        if not status.startswith("UP"):
            bad += 1
        print("  %-5s %-6s %-12s 当前连接 %s" % (r.get("pxname"), r.get("svname"), status, r.get("scur", "?")))
    if not rows:
        print("  状态页没有返回后端")
    if bad:
        problems.append("HAProxy 有 %d 个后端不是 UP" % bad)
        print("  注意：%d 个后端不是 UP（挂一台时 3 组后端各有 1 个 DOWN 属正常）" % bad)


def check_stream(env, dh):
    """上行流消费组 conduit-server 的 pending 与 lag（XINFO GROUPS），以及流长度。"""
    section("上行流（%s）" % STREAM_UP)
    ok, out = redis_cli_on_master(env, dh, ["XLEN", STREAM_UP])
    if not ok:
        return unavailable(out)
    print("  流长度：%s" % out.strip())
    ok, out = redis_cli_on_master(env, dh, ["XINFO", "GROUPS", STREAM_UP])
    if not ok:
        return unavailable("XINFO GROUPS 失败：%s" % out)
    groups = flat_pairs(out)
    if not groups:
        print("  没有消费组")
        return
    for g in groups:
        mark = "  <== server 流水线" if g.get("name") == STREAM_GROUP else ""
        print("  消费组 %s：消费者 %s，pending %s，lag %s%s" %
              (g.get("name", "?"), g.get("consumers", "?"), g.get("pending", "?"), g.get("lag", "?"), mark))


def main():
    ap = argparse.ArgumentParser(description="分布式部署集群状态检查（只读）")
    ap.add_argument("--env", default=".env", help=".env 路径（缺省 .env）")
    ap.add_argument("--docker-host", default=None, help="经 Docker API 远程检查，如 tcp://192.0.2.11:2375")
    ap.add_argument("--self-test", action="store_true", help="只运行解析函数自检（不访问 Docker）")
    args = ap.parse_args()
    if args.self_test:
        return self_test()

    env = load_env(args.env)
    print("节点 %s（%s）%s" % (env["NODE_ID"] or "?", env["NODE_ADDR"] or "未知地址",
                              "，Docker 主机 " + args.docker_host if args.docker_host else ""))
    dh = args.docker_host
    # 每项独立保护：任何意外异常只记原因，不中断后续检查
    for fn in (check_vip, check_emqx, check_patroni, check_sentinel, check_leases, check_haproxy, check_stream):
        try:
            fn(env, dh)
        except Exception as e:  # noqa: BLE001 - 检查脚本要求任一项失败都继续
            unavailable("%s 检查异常：%s" % (fn.__name__, e))

    print("\n== 汇总 ==")
    if problems:
        print("  有 %d 项异常或取不到（见上）" % len(problems))
        return 1
    print("  全部取到，未发现异常")
    return 0


if __name__ == "__main__":
    sys.exit(main())
