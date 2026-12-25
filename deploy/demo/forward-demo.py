#!/usr/bin/env python3
"""数据转发演示（V0.7-B 第二批，幂等）：在本机开一个接收端，用租户管理员账号新建一个 HTTP 转发指向它，验证测试数据的签名，
然后统计收到的设备数据；可选先假装故障一段时间，看平台积压与恢复后补发。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/forward-demo.py --base-url http://<web 地址>:8090 --username <租户管理员> \
        --receiver-url http://<本机地址>:9901 [--product <productKey>] [--listen-seconds 120] [--fail-seconds 40]

- 部署须先放行本机地址：CONDUIT_PUSH_ALLOWED_NETWORKS=<本机地址>/32，且 server 能访问到 --receiver-url。
- 口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取，不写死、不打印；签名密钥只在内存里使用。
- 每次运行先删除名为「转发演示（脚本）」的转发，再新建一个；结束时停用它（失败的记录保留 30 天，成功的 3 天，可在界面查看）。
- 按（deviceKey，ts）去重；签名不符、测试失败，或平台记下的送达条数多于实际收到的，退出码 1。
只用 Python 3 标准库；验签与接口调用复用同目录的 webhook-demo.py。
"""
import argparse
import importlib.util
import json
import os
import pathlib
import sys
import threading
import time
from urllib.parse import urlsplit

_spec = importlib.util.spec_from_file_location('webhook_demo', pathlib.Path(__file__).with_name('webhook-demo.py'))
demo = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(demo)

NAME = '转发演示（脚本）'


class Receiver:
    """接收端的状态：密钥、按（设备，时间）去重后的数据与计数。"""

    def __init__(self):
        self.secret = None
        self.failing = False
        self.tested = False
        self.seen = set()
        self.records = 0
        self.requests = 0
        self.refused = 0
        self.bad = 0
        self.last = None
        self.lock = threading.Lock()

    def accept(self, headers, body):
        """处理一批数据，返回响应状态码。"""
        with self.lock:
            if self.secret is None or not demo.verify(self.secret, headers, body):
                self.bad += 1
                print('[失败] 签名不符，已拒绝')
                return 401
            message = json.loads(body)
            if message['event'] == 'test':
                self.tested = True
                return 204
            if self.failing:
                self.refused += 1
                return 503
            self.requests += 1
            for r in message['records']:
                self.records += 1
                self.seen.add((r['deviceKey'], r['ts']))
                self.last = r
            return 204


def main():
    """完整流程；返回进程退出码。"""
    parser = argparse.ArgumentParser(description='数据转发演示')
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--username', required=True)
    parser.add_argument('--receiver-url', required=True, help='平台访问本接收端用的地址，如 http://10.0.0.5:9901')
    parser.add_argument('--product', help='只转发这个产品，缺省为全部产品')
    parser.add_argument('--listen-seconds', type=int, default=120)
    parser.add_argument('--fail-seconds', type=int, default=0)
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        print('缺少环境变量 CONDUIT_DEMO_PASSWORD', file=sys.stderr)
        return 2
    base = args.base_url.rstrip('/')

    receiver = Receiver()
    server = demo.serve(receiver, urlsplit(args.receiver_url).port or 80)
    token = demo.must(demo.call(base, 'POST', '/auth/login', body={'username': args.username, 'password': password}), 200,
                      f'登录 {args.username}')['accessToken']
    for old in demo.must(demo.call(base, 'GET', '/data-forwards', token), 200, '读取转发列表'):
        if old['name'] == NAME:
            demo.must(demo.call(base, 'DELETE', f'/data-forwards/{old["id"]}', token), 204, '删除上次的演示转发')
    body = {'name': NAME, 'type': 'HTTP', 'url': args.receiver_url.rstrip('/') + '/telemetry', 'scope': {'type': 'TENANT'}}
    if args.product:
        body['productKey'] = args.product
    created = demo.must(demo.call(base, 'POST', '/data-forwards', token, body), 201, '新建转发')
    receiver.secret, forward = created['secret'], created['forward']['id']
    result = demo.must(demo.call(base, 'POST', f'/data-forwards/{forward}/test', token), 200, '发送测试')
    if not result['ok'] or not receiver.tested:
        print(f'[失败] 测试数据没有送达：{result.get("error")} {result.get("httpStatus") or ""}')
        return 1
    print(f'[通过] 测试数据签名正确，耗时 {result["durationMs"]} 毫秒')

    view = None
    try:
        if args.fail_seconds:
            print(f'假装故障 {args.fail_seconds} 秒：')
            receiver.failing = True
            time.sleep(args.fail_seconds)
            view = demo.must(demo.call(base, 'GET', f'/data-forwards/{forward}', token), 200, '查看转发状态')
            print(f'  平台显示 {view["health"]}，积压 {view["pending"]} 条，已拒绝 {receiver.refused} 次；恢复正常，等待补发')
            receiver.failing = False
        end = time.time() + args.listen_seconds
        while time.time() < end:
            time.sleep(min(10, max(0, end - time.time())))
            print(f'  已收到 {receiver.records} 条（{receiver.requests} 个请求，去重后 {len(receiver.seen)} 条）')
    except KeyboardInterrupt:
        pass
    finally:
        view = demo.call(base, 'GET', f'/data-forwards/{forward}', token)[1] or view
        demo.call(base, 'POST', f'/data-forwards/{forward}/disable', token)
        server.shutdown()
    if receiver.last:
        print('最近一条：' + json.dumps(receiver.last, ensure_ascii=False))
    print(f'共收到 {receiver.records} 条，去重后 {len(receiver.seen)} 条，签名不符 {receiver.bad} 个；平台记下送达 {view["sent"]} 条，'
          f'失败 {view["failed"]} 条，积压 {view["pending"]} 条；演示转发已停用')
    return 1 if receiver.bad or not receiver.records or view['sent'] > receiver.records else 0


if __name__ == '__main__':
    sys.exit(main())
