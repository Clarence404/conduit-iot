#!/usr/bin/env python3
"""HTTP（V1.1-A）与 CoAP（V1.1-D）上报压测：N 台设备各按固定间隔 POST 一条，统计状态码与时延，最后核对入库条数。

只用标准库的 asyncio。缺省每条请求新建连接（真实设备多半如此），--keep-alive 改为复用连接、测接收端本身的上限。
没收到 200 的按同样的 ts 重发，最多 --retries 次，与接入说明对设备的要求一致。
与大量 MQTT 连接同时压时从另一台机器发：Windows 上已有 2.5 万条连接时新建连接很慢，量到的是发压端的时延。

    python http_bench.py --base http://<平台地址> --devices 5000 --interval 10 --seconds 600 --offset 40000
    python http_bench.py --base coap://<平台地址>:5683 --devices 5000 --interval 10 --seconds 300
"""
import argparse
import asyncio
import base64
import collections
import json
import random
import time
from pathlib import Path
from urllib.parse import urlparse

import loadgen

HERE = Path(__file__).parent


class Stats:
    """计数与时延（毫秒）。"""

    def __init__(self):
        self.status = collections.Counter()
        self.sent = self.acked = self.lost = self.late = 0
        self.latency = []


async def read_response(reader):
    """读完一个响应，返回 (状态码, 是否可复用连接)。"""
    head = await reader.readuntil(b'\r\n\r\n')
    lines = head.decode('latin1').split('\r\n')
    headers = {k.lower(): v.strip() for k, v in (x.split(':', 1) for x in lines[1:] if ':' in x)}
    if headers.get('transfer-encoding') == 'chunked':
        while size := int((await reader.readline()).split(b';')[0], 16):
            await reader.readexactly(size + 2)
        await reader.readline()
    else:
        await reader.readexactly(int(headers.get('content-length', 0)))
    return int(lines[0].split()[1]), headers.get('connection', '').lower() != 'close'


async def post(args, device, body, pool, timeout):
    """发一次，返回状态码；连不上、超时记为 0。"""
    conn = pool.pop() if pool else None
    try:
        async with asyncio.timeout(timeout):
            reader, writer = conn or await asyncio.open_connection(args.host, args.port)
            conn = (reader, writer)
            writer.write((f'POST /api/v1/device-data HTTP/1.1\r\nHost: {args.host}\r\nAuthorization: {device["auth"]}\r\n'
                          f'Content-Type: application/json\r\nContent-Length: {len(body)}\r\n'
                          f'Connection: {"keep-alive" if args.keep_alive else "close"}\r\n\r\n').encode() + body)
            status, reusable = await read_response(reader)
        if args.keep_alive and reusable:
            pool.append(conn)
            conn = None
        return status
    except (OSError, asyncio.TimeoutError, asyncio.IncompleteReadError, ValueError):
        return 0
    finally:
        if conn:
            conn[1].close()


class Once(asyncio.DatagramProtocol):
    """收到第一个带结果的回复即完成；空的确认（稍后另发结果）只停止重传。"""

    def __init__(self):
        self.done = asyncio.get_running_loop().create_future()
        self.seen = False

    def datagram_received(self, data, addr):
        self.seen = True
        if len(data) >= 4 and data[1] and not self.done.done():
            self.done.set_result(data)


async def post_coap(args, device, body, timeout):
    """用新的 UDP 端口发一次（与睡醒的设备一样），没有回音时 2～3 秒后重传、间隔翻倍。返回对应的 HTTP 状态码，超时为 0。"""
    packet = b'\x42\x02' + random.randbytes(4) + device['options'] + b'\xff' + body
    transport, once = await asyncio.get_running_loop().create_datagram_endpoint(
        Once, remote_addr=(args.host, args.port))
    try:
        async with asyncio.timeout(timeout):
            wait = 2 + random.random()
            while True:
                if not once.seen:
                    transport.sendto(packet)
                try:
                    data = await asyncio.wait_for(asyncio.shield(once.done), wait)
                    break
                except asyncio.TimeoutError:
                    wait *= 2
                    args.retransmitted += 1
        if data[0] >> 4 & 3 == 0:
            transport.sendto(b'\x60\x00' + data[2:4])
        code = (data[1] >> 5) * 100 + (data[1] & 31)
        return 200 if code == 204 else code
    except (OSError, asyncio.TimeoutError):
        return 0
    finally:
        transport.close()


def coap_options(device):
    """路径 device-data 与两个查询参数，按 CoAP 的选项格式编码。"""
    out, last = b'', 0
    for number, value in ((11, 'device-data'), (15, 'key=' + device['deviceKey']), (15, 'secret=' + device['secret'])):
        v = value.encode()
        size = bytes([len(v)]) if len(v) < 13 else b'\x0d' + bytes([len(v) - 13])
        out += bytes([(number - last) << 4 | size[0]]) + size[1:] + v
        last = number
    return out


async def device_loop(args, device, start, end, stats, pool):
    """一台设备：首条在一个周期内错开，之后按固定节奏；上一条没完成时跳过的计入 late。"""
    due = start + random.random() * args.interval
    while due < end:
        await asyncio.sleep(max(0.0, due - time.time()))
        body = json.dumps({'ts': int(due * 1000), 'params': loadgen._params(args.points)}).encode()
        stats.sent += 1
        for attempt in range(args.retries + 1):
            began = time.perf_counter()
            status = await (post_coap(args, device, body, 20) if args.coap else post(args, device, body, pool, 20))
            stats.status[status] += 1
            if status == 200:
                stats.acked += 1
                stats.latency.append((time.perf_counter() - began) * 1000)
                break
            if 400 <= status < 429:
                stats.lost += 1
                break
            await asyncio.sleep(2 + random.random() * 3)
        else:
            stats.lost += 1
        due += args.interval
        while due < time.time() - args.interval:
            due += args.interval
            stats.late += 1


async def main(args):
    url = urlparse(args.base)
    args.coap, args.retransmitted = url.scheme == 'coap', 0
    args.host, args.port = url.hostname, url.port or (5683 if args.coap else 80)
    devices = json.loads((HERE / 'devices.json').read_text(encoding='utf-8'))[args.offset:args.offset + args.devices]
    for d in devices:
        d['auth'] = 'Basic ' + base64.b64encode(f'{d["deviceKey"]}:{d["secret"]}'.encode()).decode()
        d['options'] = coap_options(d)
    stats, pool, start = Stats(), [], time.time() + 1
    end = start + args.seconds
    tasks = [asyncio.create_task(device_loop(args, d, start, end, stats, pool)) for d in devices]
    previous = 0
    while time.time() < end:
        await asyncio.sleep(min(30, max(0.1, end - time.time())))
        print(f'{time.strftime("%T")} acked={stats.acked} (+{stats.acked - previous}) status={dict(stats.status)}', flush=True)
        previous = stats.acked
    await asyncio.gather(*tasks)
    lat = sorted(stats.latency) or [0]
    result = {'devices': len(devices), 'interval': args.interval, 'seconds': args.seconds, 'keepAlive': args.keep_alive,
              'sent': stats.sent, 'acked': stats.acked, 'lost': stats.lost, 'late': stats.late,
              'status': {str(k): v for k, v in stats.status.items()},
              'ackedPerSecond': round(stats.acked / args.seconds, 1),
              'p50Ms': round(lat[len(lat) // 2], 1), 'p99Ms': round(lat[int(len(lat) * 0.99)], 1), 'maxMs': round(lat[-1], 1)}
    if args.coap:
        result['retransmitted'] = args.retransmitted
    if not args.no_check:
        import remote
        await asyncio.sleep(20)
        result['rows'] = remote.influx_rows(devices[0]['productKey'], int(start * 1000), int((end + args.interval) * 1000))
        result['conserved'] = result['rows'] == stats.acked
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--base', required=True, help='平台网页地址，或直接写 transport 的地址')
    p.add_argument('--devices', type=int, default=5000)
    p.add_argument('--offset', type=int, default=0, help='从 devices.json 的第几台开始，与同时进行的 MQTT 压测错开')
    p.add_argument('--interval', type=float, default=10)
    p.add_argument('--seconds', type=int, default=600)
    p.add_argument('--points', type=int, default=3)
    p.add_argument('--retries', type=int, default=10)
    p.add_argument('--keep-alive', action='store_true')
    p.add_argument('--no-check', action='store_true', help='不核对入库条数（同一产品还有别的上报时用）')
    asyncio.run(main(p.parse_args()))
