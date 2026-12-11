"""阶梯压测：逐档加设备，每档稳态保持一段时间，按守恒与稳定性判据判定合格，支持多台发压机分担。

  run   [--plan 2000,5000,...] [--rate 1] [--hold 300] [--shard i/n] [--start-at HH:MM] [--no-check]
        逐档加设备（每台速率固定）；或 --devices 1000 --rate-plan 2,5,10,... 设备数固定、逐档提速（测 QPS / TPS）。
        逐档发压，每档结果写入 --out 目录（默认 results/<开始时间>/）。
        单机（不给 --shard）时每档结束后自动判定，首个不合格的档位即停。
        多机时各发压机用同一组 --plan / --rate / --hold / --start-at、各给不同的 --shard，
        按约定时刻同步换档（依赖各机时钟准确），只发压、不判定。
  check 目录 [目录 ...]
        汇总一台或多台发压机的结果目录，按档判定并输出表格与 summary.md。需能 SSH 到应用主机（config.json 的 ssh）。

判据（任一不满足即不合格）：
  1. 全部设备通过鉴权（首次被拒的设备会重连一次，重连后仍被拒才算）；
  2. 守恒：各发压机收到 PUBACK 的条数之和 = InfluxDB 中压测产品在本档时间窗的实际行数，EMQX 丢弃与死信均为 0；
  3. 运行中没有设备掉线；
  4. PUBACK 时延 p99 ≤ --p99-limit（默认 1000 毫秒，多机时取各机 p99 的最大值）；
  5. 积压不堆积：稳态结束时总线积压（lag + 待确认）与 transport 会话队列均不超过 5 秒的流量；
  6. EMQX 日志中没有连接被强杀 / 队列满 / emfile，也没有过载告警（alarm_is_activated）；
  7. 结果可信：最忙的发压进程不超过单核 85%（进程自身计时），且宿主机整机 CPU 平均不超过 85%（Windows 上每档自动采样）。
     前者超过说明发压端自己成了瓶颈；后者超过说明物理机打满，同机的被测 VM 抢不到 CPU。两者都意味着测到的不是平台上限。
     宿主机 CPU 是整机数字（含同机 VMware 虚拟机与系统开销），不等于发压程序的占用；VMware 占用另列一栏。

依赖：pip install paho-mqtt paramiko（paramiko 仅 check 需要）。
设备与凭据取自同目录的 devices.json 与 config.json（均不入库）；多机时把这两个文件拷给各发压机，
devices.json 至少要有 n × ceil(最大档位 / n) 台（loadgen.py provision 补齐）。
"""
import argparse
import json
import math
import os
import pathlib
import socket
import subprocess
import sys
import time

import loadgen

HERE = pathlib.Path(__file__).parent
DEFAULT_PLAN = '2000,5000,8000,10000,12000,15000,18000,20000'
DRAIN = 30       # 停止发压后等多久再核对（排空流水线与最后一次指标抓取）
GEN_PROC_LIMIT = 85  # 最忙发压进程占单核的百分比超过它：发压端自己打满，测到的不是平台上限
HOST_CPU_LIMIT = 85  # 宿主机整机 CPU 平均超过它：物理机打满，同机被测 VM 抢不到 CPU
# 上行流选择器：V0.5-A 起上行按设备分成多条流（conduit:stream:up:e{epoch}:{i}），积压按全部流求和；
# 正则同时匹配升级前的旧单流 conduit:stream:up
UP = '{stream=~"conduit:stream:up.*"}'


def parse_shard(s):
    """'2/3' → (2, 3)；不给时为单机 (1, 1)。"""
    if not s:
        return 1, 1
    i, n = (int(x) for x in s.split('/'))
    if not 1 <= i <= n:
        raise SystemExit(f'--shard {s} 不合法：应为 i/n 且 1 <= i <= n')
    return i, n


def share_of(total, i, n):
    """本机在 total 台设备中分到的台数：均分，余数给前几台。"""
    return total // n + (1 if i <= total % n else 0)


def start_time(s):
    """--start-at：HH:MM[:SS]（今天，已过则明天）或 epoch 秒；不给时 10 秒后开始。"""
    if not s:
        return time.time() + 10
    if s.replace('.', '').isdigit():
        return float(s)
    parts = [int(x) for x in s.split(':')] + [0]
    lt = time.localtime()
    t = time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday, parts[0], parts[1], parts[2], 0, 0, -1))
    return t if t > time.time() else t + 86400


def start_host_sampler(path):
    """开始每 2 秒采宿主机整机 CPU%、可用内存与 VMware 虚拟机进程的 CPU（Windows 用自带 typeperf）；
    其他系统暂不采，返回 None。整机 CPU 包含同机的被测 VM 与系统开销，不等于发压程序自身的占用。"""
    if os.name == 'nt':
        return subprocess.Popen(['typeperf', r'\Processor(_Total)\% Processor Time', r'\Memory\Available MBytes',
                                 r'\Process(vmware-vmx*)\% Processor Time',
                                 '-si', '2', '-o', str(path), '-y'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return None


def stop_host_sampler(proc, path):
    """停止采样并汇总：整机 CPU 平均 / 峰值、可用内存最低（MB）、VMware 进程合计占整机的平均百分比；
    无数据返回空 dict。VMware 进程计数器以单核为 100%，按逻辑核数折算成整机百分比。"""
    if proc is None:
        return {}
    proc.terminate()
    proc.wait(timeout=30)
    vals = []
    ncpu = os.cpu_count() or 1
    try:
        for line in path.read_text(encoding='utf-8', errors='replace').splitlines()[1:]:
            parts = line.strip().strip('"').split('","')
            try:
                vm = sum(float(x) for x in parts[3:] if x.strip()) / ncpu
                vals.append((float(parts[1]), float(parts[2]), vm))
            except (IndexError, ValueError):
                pass          # typeperf 偶尔输出空白采样
    finally:
        path.unlink(missing_ok=True)
    if not vals:
        return {}
    return {'host_cpu_avg': round(sum(v[0] for v in vals) / len(vals), 1), 'host_cpu_max': round(max(v[0] for v in vals), 1),
            'host_mem_min_mb': round(min(v[1] for v in vals)), 'host_vm_cpu_avg': round(sum(v[2] for v in vals) / len(vals), 1)}


def steps_of(a):
    """档位列表 [(总设备数, 每台每秒条数)]：--rate-plan 时设备数固定、逐档提速，否则逐档加设备、速率固定。
    给出 --mix（设备画像）时，速率取画像的平均每台速率，只能与 --plan 搭配。"""
    if getattr(a, 'mix', None):
        if a.rate_plan:
            raise SystemExit('--mix 不能与 --rate-plan 同用：画像决定了每台速率')
        rate = loadgen.mix_rate(loadgen.parse_mix(a.mix))
        return [(int(x), rate) for x in a.plan.split(',')]
    if a.rate_plan:
        return [(a.devices, float(x)) for x in a.rate_plan.split(',')]
    return [(int(x), a.rate) for x in a.plan.split(',')]


def parse_outage(text):
    """--outage 开始秒:时长秒:设备占比，如 120:300:0.5 → (120.0, 300.0, 0.5)；未给出返回 None。"""
    if not text:
        return None
    try:
        at, dur, frac = (float(x) for x in text.split(':'))
    except ValueError:
        raise SystemExit(f'--outage {text} 不合法：应为 开始秒:时长秒:设备占比，如 120:300:0.5')
    if at < 0 or dur <= 0 or not 0 < frac <= 1:
        raise SystemExit(f'--outage {text} 不合法：开始秒 ≥ 0、时长 > 0、占比在 (0, 1]')
    return at, dur, frac


def cmd_run(a):
    steps = steps_of(a)
    mix = loadgen.parse_mix(a.mix) if a.mix else None
    outage = parse_outage(a.outage)
    if outage and outage[0] + outage[1] >= a.hold:
        raise SystemExit('--outage 须在稳态内结束：开始秒 + 时长 < --hold，留出补传时间')
    i, n = parse_shard(a.shard)
    max_dev = max(d for d, _ in steps)
    block = math.ceil(max_dev / n)        # 每台发压机独占 devices.json 中的一段，互不重叠
    total_devices = len(json.loads(loadgen.DEVICES_FILE.read_text(encoding='utf-8')))
    if total_devices < n * block:
        raise SystemExit(f'devices.json 只有 {total_devices} 台，{n} 台发压机分担 {max_dev} 台需要 {n * block} 台；'
                         f'先 python loadgen.py provision --devices {n * block}')
    out = pathlib.Path(a.out or HERE / 'results' / time.strftime('%Y%m%d-%H%M%S'))
    out.mkdir(parents=True, exist_ok=True)
    host = socket.gethostname()
    slot = a.connect_budget + a.hold + a.gap
    t0 = start_time(a.start_at)
    print(f'阶梯 {[f"{d:,} 台 × {r:g}/秒" for d, r in steps]}，每档稳态 {a.hold} 秒；本机 {host} 分片 {i}/{n}，结果写入 {out}')
    if n > 1:
        print(f'多机模式：第 k 档于 {time.strftime("%H:%M:%S", time.localtime(t0))} + k × {slot} 秒开始，各机须用同一组参数')
    for k, (total, rate) in enumerate(steps):
        target = int(round(total * rate))     # 本档目标条数/秒，也是档位的标识
        label = f'{total:,} 台 × {rate:g}/秒 = {target:,} 条/秒'
        begin = t0 + k * slot if n > 1 else (t0 if k == 0 else time.time())
        wait = begin - time.time()
        if wait > 0:
            print(f'\n等待 {wait:.0f} 秒到 {time.strftime("%H:%M:%S", time.localtime(begin))} 开始 {label}')
            time.sleep(wait)
        elif n > 1 and wait < -5:
            print(f'**警告：{label} 比约定时刻晚了 {-wait:.0f} 秒开始，与其他发压机不同步**')
        mine = share_of(total, i, n)
        offset = (i - 1) * block
        # 每个发压进程约承担 --msgs-per-process 条/秒：每台发得越快，每进程分到的设备越少
        per_process = a.per_process or max(20, int(round(a.msgs_per_process / rate)))
        print(f'\n===== {label}（本机 {mine:,} 台，devices.json 第 {offset} 台起，每进程 {per_process} 台）=====')
        perf = out / f'.perf-{target}.csv'
        sampler = start_host_sampler(perf)
        r = loadgen.execute(mine, rate, a.hold, fleet=True, connect_rate=a.connect_rate,
                            connect_timeout=120, offset=offset, per_process=per_process, quiet=True,
                            points=a.points, mix=mix, id_ratio=a.id_ratio,
                            connect_retries=a.connect_retries, outage=outage, replay_rate=a.replay_rate)
        r.update(stop_host_sampler(sampler, perf))
        r.update({'step_target': target, 'step_total': total, 'shard': f'{i}/{n}', 'host': host,
                  'rate_per_device': rate, 'hold': a.hold, 'id_ratio': a.id_ratio})
        f = out / f'{host}-shard{i}of{n}-{target:06d}.json'
        f.write_text(json.dumps(r, ensure_ascii=False, indent=1), encoding='utf-8')
        print(f'  发出 {r["sent"]:,}，PUBACK {r["acked"]:,}，掉线 {r["disconnects"]}，首次被拒 {r["first_rejected"]}，'
              f'最终被拒 {len(r["rejected"])}，p99 {r["p99_ms"]} ms，发压进程最忙 {r.get("gen_proc_cpu_max", "-")}% 单核 '
              f'/ 合计 {r.get("gen_proc_cores", "-")} 核，宿主机 CPU 平均 {r.get("host_cpu_avg", "-")}% '
              f'峰值 {r.get("host_cpu_max", "-")}%（其中 VMware {r.get("host_vm_cpu_avg", "-")}%）'
              + (f'，可靠上报回执 {r.get("acks", 0):,} / 带 id 发出 {r.get("id_sent", 0):,}' if r.get('id_sent') else '')
              + f' → {f.name}')
        if r.get('connack_ms'):
            c = r['connack_ms']
            print(f'  建连 {r["conns"]:,} 台用时 {r["connect_seconds"]:.0f} 秒，CONNACK p50 {c["p50"]} / p99 {c["p99"]} / '
                  f'最长 {c["max"]} ms，退避重连 {r.get("retry_rounds", 0)} 轮')
        if r.get('outage'):
            rc, rp = r.get('reconnack_ms') or {}, r.get('replay_s') or {}
            print(f'  断网 {r["outage_devices"]:,} 台，本地积压 {r["outage_buffered"]:,} 条；重连 {r["recon_tries"]:,} 次，'
                  f'CONNACK p99 {rc.get("p99", "-")} ms；补完积压 p50 {rp.get("p50", "-")} / 最长 {rp.get("max", "-")} 秒；'
                  f'未补完 {r["replay_unfinished"]:,} 条，未连回 {r["outage_not_back"]} 台')
        if n == 1 and not a.no_check:
            time.sleep(DRAIN)
            verdicts = check([out], only=target, p99_limit=a.p99_limit)
            if not verdicts or not verdicts[0]['ok']:
                print(f'\n**{label} 不合格，阶梯停止。**')
                break
            time.sleep(max(0, a.gap - DRAIN))
    print(f'\n结果目录：{out}')


def load_results(dirs):
    """读取各目录下的结果 JSON，按档位（目标条数/秒）分组。"""
    steps = {}
    for d in dirs:
        for f in sorted(pathlib.Path(d).glob('*-shard*of*-*.json')):
            r = json.loads(f.read_text(encoding='utf-8'))
            key = r.get('step_target') or int(round(r['step_total'] * r['rate_per_device']))
            steps.setdefault(key, []).append(r)
    return steps


def check(dirs, only=None, p99_limit=1000.0):
    """按档汇总并判定；返回每档的判定 dict 列表（按档位升序），同时打印表格并写 summary.md 到第一个目录。"""
    import remote
    steps = load_results(dirs)
    pk = json.loads(loadgen.DEVICES_FILE.read_text(encoding='utf-8'))[0]['productKey']
    c = remote.connect()
    verdicts = []
    try:
        for total in sorted(steps):
            if only is not None and total != only:
                continue
            rs = steps[total]
            t_start = min(r['t_start'] for r in rs)
            t_end = max(r['t_end'] for r in rs)
            load_s = max(r['t_load_start'] for r in rs)
            load_e = max(r['t_load_end'] for r in rs)
            hold = max(1, int(load_e - load_s))
            w = max(hold, 60)   # 速率类窗口至少 60 秒：短于抓取间隔 15 秒的几倍时 rate()/increase() 会取不到值
            rate = sum(r['devices'] * r['rate_per_device'] for r in rs)
            acked = sum(r['acked'] for r in rs)
            v = {
                'devices': sum(r['devices'] for r in rs), 'per_device': rs[0]['rate_per_device'],
                'machines': len(rs), 'rate': rate,
                'sent': sum(r['sent'] for r in rs), 'acked': acked, 'errors': sum(r['errors'] for r in rs),
                'rejected': sum(len(r['rejected']) for r in rs), 'first_rejected': sum(r.get('first_rejected', 0) for r in rs),
                'disconnects': sum(r['disconnects'] for r in rs),
                'p99_ms': max((r['p99_ms'] or 0) for r in rs), 'max_ms': max((r['max_ms'] or 0) for r in rs),
                # 多机时取各发压机的最大值。旧结果只有 gen_cpu_avg（当时记的就是宿主机整机 CPU），按宿主机读取
                'gen_proc_cpu_max': max((r.get('gen_proc_cpu_max') or 0) for r in rs) or None,
                'gen_proc_cores': max((r.get('gen_proc_cores') or 0) for r in rs) or None,
                'host_cpu_avg': max((r.get('host_cpu_avg', r.get('gen_cpu_avg')) or 0) for r in rs) or None,
                'host_cpu_max': max((r.get('host_cpu_max', r.get('gen_cpu_max')) or 0) for r in rs) or None,
                'host_vm_cpu_avg': max((r.get('host_vm_cpu_avg') or 0) for r in rs) or None,
            }
            # 计数器在空闲时刻取差值：负载中各组件抓取时刻不一致，差值会整体偏移
            after = t_end + DRAIN
            delta = lambda e: (remote.prom(e, c, at=after) or 0) - (remote.prom(e, c, at=t_start - 5) or 0)
            v['rows'] = remote.influx_rows(pk, int((t_start - 5) * 1000), int((t_end + DRAIN) * 1000), c)
            v['dropped'] = delta('sum(emqx_messages_dropped) + sum(emqx_delivery_dropped)')
            v['dead'] = delta('sum(conduit_pipeline_dead_total) or on() vector(0)')
            v['ingest_tps'] = (remote.prom('sum(increase(conduit_pipeline_processed_total{type="property"}[%ds]))' % w,
                                           c, at=load_e) or 0) / w
            v['backlog_end'] = remote.prom(f'sum(redis_stream_group_lag{UP}) + sum(redis_stream_group_messages_pending{UP})',
                                           c, at=load_e)
            v['backlog_max'] = remote.prom(f'max_over_time((sum(redis_stream_group_lag{UP}) + '
                                           f'sum(redis_stream_group_messages_pending{UP}))[{hold}s:15s])', c, at=load_e)
            v['mqueue_end'] = remote.prom('sum(conduit_transport_session_mqueue_len >= 0)', c, at=load_e)
            v['app_cpu'] = remote.prom('100 * (1 - avg(rate(node_cpu_seconds_total{mode="idle"}[%ds])))' % w, c, at=load_e)
            v['emqx_host_cpu'] = remote.prom('avg_over_time(emqx_vm_cpu_use[%ds])' % w, c, at=load_e)
            v['emqx_kills'] = remote.emqx_log_count('check_oom_shutdown|maximum heap size|mqueue_is_full|mailbox_overflow|emfile',
                                                    t_start, c, until=after)
            v['emqx_alarms'] = remote.emqx_log_count('alarm_is_activated', t_start, c, until=after)
            v['auth_req_failed'] = remote.emqx_log_count('http_connector_do_request_failed', t_start, c, until=after)
            # 鉴权回调按结论与原因的计数增量（集中上线、断网重连时看鉴权有没有被冲垮）
            auth = remote.prom_vector('sum by (result, reason) (conduit_mqtt_auth_total)', c, at=after) or {}
            auth0 = remote.prom_vector('sum by (result, reason) (conduit_mqtt_auth_total)', c, at=t_start - 5) or {}
            v['auth'] = {k: round(n - auth0.get(k, 0)) for k, n in auth.items() if round(n - auth0.get(k, 0))}
            # 集中上线与断网补传的发压端结果（多机时取最差值或合计）
            v['connack_p99'] = max(((r.get('connack_ms') or {}).get('p99') or 0) for r in rs) or None
            v['connack_max'] = max(((r.get('connack_ms') or {}).get('max') or 0) for r in rs) or None
            v['connect_seconds'] = max(r.get('connect_seconds', 0) for r in rs)
            v['outage'] = rs[0].get('outage')
            v['outage_devices'] = sum(r.get('outage_devices', 0) for r in rs)
            v['outage_buffered'] = sum(r.get('outage_buffered', 0) for r in rs)
            v['reconnack_p99'] = max(((r.get('reconnack_ms') or {}).get('p99') or 0) for r in rs) or None
            v['recon_tries'] = sum(r.get('recon_tries', 0) for r in rs)
            v['replay_max_s'] = max(((r.get('replay_s') or {}).get('max') or 0) for r in rs) or None
            v['replay_unfinished'] = sum(r.get('replay_unfinished', 0) for r in rs)
            v['outage_not_back'] = sum(r.get('outage_not_back', 0) for r in rs)
            limit = rate * 5
            reasons = []
            if v['rejected']:
                reasons.append(f'{v["rejected"]} 台鉴权被拒')
            if v['rows'] is None or v['rows'] != acked:
                reasons.append(f'守恒不等：PUBACK {acked:,} ≠ InfluxDB {v["rows"]}')
            if v['dropped'] or v['dead']:
                reasons.append(f'丢弃 {v["dropped"]:.0f} / 死信 {v["dead"]:.0f}')
            if v['disconnects']:
                reasons.append(f'{v["disconnects"]} 台运行中掉线')
            if v['outage_not_back'] or v['replay_unfinished']:
                reasons.append(f'断网后 {v["outage_not_back"]} 台未连回、{v["replay_unfinished"]:,} 条未补完')
            if v['p99_ms'] > p99_limit:
                reasons.append(f'p99 {v["p99_ms"]:.0f} ms > {p99_limit:.0f}')
            if (v['backlog_end'] or 0) > limit or (v['mqueue_end'] or 0) > limit:
                reasons.append(f'积压 总线 {v["backlog_end"] or 0:.0f} / 会话队列 {v["mqueue_end"] or 0:.0f} 超过 5 秒流量 {limit:.0f}')
            if v['emqx_kills'] or v['emqx_alarms']:
                reasons.append(f'EMQX 强杀等 {v["emqx_kills"]} 行 / 过载告警 {v["emqx_alarms"]} 次')
            if (v['gen_proc_cpu_max'] or 0) > GEN_PROC_LIMIT:
                reasons.append(f'结果不可信：最忙发压进程占单核 {v["gen_proc_cpu_max"]:.0f}% > {GEN_PROC_LIMIT}%（发压端自己打满）')
            if (v['host_cpu_avg'] or 0) > HOST_CPU_LIMIT:
                reasons.append(f'结果不可信：宿主机 CPU 平均 {v["host_cpu_avg"]:.0f}% > {HOST_CPU_LIMIT}%（物理机打满，被测 VM 抢不到 CPU）')
            v['ok'] = not reasons
            v['reasons'] = reasons
            verdicts.append(v)
    finally:
        c.close()
    print_table(verdicts, pathlib.Path(dirs[0]) / 'summary.md', append=only is not None)
    return verdicts


def print_table(verdicts, md_path, append=False):
    """打印并写入 Markdown 表格。"""
    head = ('| 设备数 | 消息/秒 | 结论 | PUBACK = InfluxDB 行 | 入库 TPS | 掉线 | 首次被拒 | p99 ms | 积压峰值 | '
            '应用主机 CPU% | EMQX 主机 CPU% | 发压进程 最忙单核% / 合计核 | 宿主机 CPU% 平均 / 峰值（其中 VMware） | '
            '不合格原因 |\n|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
    fmt = lambda x, d=0: '-' if x is None else f'{x:,.{d}f}'
    lines = [f'| {v["devices"]:,} | {v["rate"]:,.0f} | {"✅" if v["ok"] else "❌"} | {v["acked"]:,} / {fmt(v["rows"])} | '
             f'{fmt(v["ingest_tps"])} | {v["disconnects"]} | {v["first_rejected"]} | {fmt(v["p99_ms"])} | '
             f'{fmt(v["backlog_max"])} | {fmt(v["app_cpu"])} | {fmt(v["emqx_host_cpu"])} | '
             f'{fmt(v["gen_proc_cpu_max"])} / {fmt(v["gen_proc_cores"], 1)} | '
             f'{fmt(v["host_cpu_avg"])} / {fmt(v["host_cpu_max"])}（{fmt(v["host_vm_cpu_avg"])}） | '
             f'{"；".join(v["reasons"]) or "-"} |'
             for v in verdicts]
    for v in verdicts:
        if v.get('connack_p99') is not None:
            lines.append(f'| ↳ 建连 | | | {v["devices"]:,} 台用时 {v["connect_seconds"]:.0f} 秒 | CONNACK p99 {v["connack_p99"]} ms、'
                         f'最长 {v["connack_max"]} ms | | | | | | | | | 鉴权 {v.get("auth") or "-"} |')
        if v.get('outage'):
            lines.append(f'| ↳ 断网补传 | | | 断网 {v["outage_devices"]:,} 台、积压 {v["outage_buffered"]:,} 条 | '
                         f'重连 {v["recon_tries"]:,} 次、CONNACK p99 {v["reconnack_p99"]} ms | 补完最长 {v["replay_max_s"]} 秒 | '
                         f'| | | | | | | 未补完 {v["replay_unfinished"]:,} 条、未连回 {v["outage_not_back"]} 台 |')
    text = '\n'.join(lines)
    print('\n' + head + '\n' + text)
    if append and md_path.exists():
        md_path.write_text(md_path.read_text(encoding='utf-8') + '\n' + text, encoding='utf-8')
    else:
        md_path.write_text(head + '\n' + text, encoding='utf-8')


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='cmd', required=True)
    r = sub.add_parser('run')
    r.add_argument('--plan', default=DEFAULT_PLAN, help='各档总设备数，逗号分隔（多机时为全部发压机合计）')
    r.add_argument('--rate', type=float, default=1.0, help='每台设备每秒发布条数（逐档加设备时）')
    r.add_argument('--rate-plan', help='改为设备数固定、逐档提速：各档每台每秒条数，逗号分隔，如 2,5,10（配合 --devices）')
    r.add_argument('--devices', type=int, default=1000, help='--rate-plan 时的固定设备数（多机时为合计）')
    r.add_argument('--msgs-per-process', type=int, default=1000, help='每个发压进程大约承担的条数/秒，用于自动分配每进程设备数')
    r.add_argument('--hold', type=int, default=300, help='每档建连后的稳态秒数')
    r.add_argument('--gap', type=int, default=60, help='档与档之间的间隔秒数（排空与判定）')
    r.add_argument('--connect-budget', type=int, default=120, help='多机模式下为建连预留的秒数（决定换档节奏）')
    r.add_argument('--connect-rate', type=float, default=200.0, help='每个发压进程每秒建连数；0 为不限速（集中上线）')
    r.add_argument('--connect-retries', type=int, default=1, help='被拒或超时的设备退避重连的最多轮数（2、4、8… 秒）')
    r.add_argument('--outage', help='断网补传：开始秒:时长秒:设备占比，如 120:300:0.5（稳态开始后计时）')
    r.add_argument('--replay-rate', type=float, default=5.0, help='断网恢复后每台设备补传积压的条数/秒')
    r.add_argument('--per-process', type=int, default=0, help='每个发压进程负责的设备数；0 为按 --msgs-per-process 自动')
    r.add_argument('--shard', help='多机分担时本机是第几台/共几台，如 2/3')
    r.add_argument('--start-at', help='多机约定的开始时刻 HH:MM[:SS] 或 epoch 秒')
    r.add_argument('--out', help='结果目录')
    r.add_argument('--no-check', action='store_true', help='单机时也不自动判定')
    r.add_argument('--p99-limit', type=float, default=1000.0, help='p99 时延上限（毫秒）')
    r.add_argument('--points', type=int, default=3, help='设备画像：每条报文的测点数（1～30）')
    r.add_argument('--mix', help='设备画像：混合上报间隔，如 60:0.7,15:0.25,1:0.05；给出时以画像平均速率代替 --rate')
    r.add_argument('--id-ratio', type=float, default=0.0, help='设备画像：带 id 可靠上报的设备占比')
    k = sub.add_parser('check')
    k.add_argument('dirs', nargs='+', help='各发压机的结果目录')
    k.add_argument('--p99-limit', type=float, default=1000.0)
    a = ap.parse_args()
    if a.cmd == 'run':
        cmd_run(a)
    else:
        check(a.dirs, p99_limit=a.p99_limit)


if __name__ == '__main__':
    sys.exit(main())
