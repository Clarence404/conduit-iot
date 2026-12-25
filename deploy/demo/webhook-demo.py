#!/usr/bin/env python3
"""数据推送演示（V0.7-B，幂等）：在本机开一个接收端，用租户管理员账号新建一个推送指向它，
验证测试消息的签名，然后持续打印收到的告警与上下线事件；可选先假装故障一段时间，看平台重试与恢复后补发。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/webhook-demo.py --base-url http://<web 地址>:8090 --username <租户管理员> \
        --receiver-url http://<本机地址>:9900 [--listen-seconds 600] [--fail-seconds 60]

- 部署须先放行本机地址：CONDUIT_PUSH_ALLOWED_NETWORKS=<本机地址>/32，且 server 能访问到 --receiver-url。
- 口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取，不写死、不打印；签名密钥只在内存里使用。
- 每次运行先删除名为「推送演示（脚本）」的推送，再新建一个；结束时停用它（记录保留，可在界面查看）。
- 按 id 去重；任一签名不符或测试失败时退出码 1。只用 Python 3 标准库，可作为接收端的参考实现。
"""
import argparse
import hashlib
import hmac
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

NAME = '推送演示（脚本）'


def verify(secret, headers, body):
    """验证签名与时间戳：HMAC-SHA256(密钥, 时间戳 + "." + 正文原文)，任一签名相符且时间相差不超过 5 分钟。"""
    timestamp = headers.get('X-Conduit-Timestamp', '')
    if not timestamp.isdigit() or abs(time.time() - int(timestamp)) > 300:
        return False
    expected = 'v1=' + hmac.new(secret.encode(), timestamp.encode() + b'.' + body, hashlib.sha256).hexdigest()
    return any(hmac.compare_digest(expected, s.strip()) for s in headers.get('X-Conduit-Signature', '').split(','))


class Receiver:
    """接收端的状态：密钥、已见过的 id 与计数。"""

    def __init__(self):
        self.secret = None
        self.failing = False
        self.seen = {}
        self.bad = 0
        self.refused = 0
        self.lock = threading.Lock()

    def accept(self, headers, body):
        """处理一条消息，返回响应状态码。"""
        with self.lock:
            if self.secret is None or not verify(self.secret, headers, body):
                self.bad += 1
                print('[失败] 签名不符，已拒绝')
                return 401
            message = json.loads(body)
            if self.failing and message['event'] != 'test':
                self.refused += 1
                print(f'  假装故障，返回 503：{message["event"]}')
                return 503
            repeat = message['id'] in self.seen
            self.seen[message['id']] = message['event']
            alarm, device = message.get('alarm') or {}, message.get('device') or {}
            print(f'  {"重复 " if repeat else ""}{message["occurredAt"]} {message["event"]} '
                  f'{device.get("name", "")} {alarm.get("ruleName", "")} {alarm.get("message") or ""}'.rstrip())
            return 204


def serve(receiver, port):
    """在后台线程监听；正文上限 1 MiB。"""

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            length = int(self.headers.get('Content-Length') or 0)
            status = 413 if length > 1 << 20 else receiver.accept(self.headers, self.rfile.read(length))
            self.send_response(status)
            self.send_header('Content-Length', '0')
            self.end_headers()

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(('0.0.0.0', port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


# 单次接口调用的超时秒数；导入大文件的演示会调大
TIMEOUT = 20


def call(base, method, path, token=None, body=None):
    """调用 /api/v1 下的接口，返回（状态码，JSON 或 None）；网络错误直接退出。"""
    headers = {'Accept': 'application/json', 'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    data = None if body is None else json.dumps(body).encode('utf-8')
    try:
        try:
            with urlopen(Request(base + '/api/v1' + path, data=data, headers=headers, method=method), timeout=TIMEOUT) as resp:
                raw, status = resp.read(), resp.status
        except HTTPError as error:
            raw, status = error.read(), error.code
    except (URLError, OSError) as error:
        sys.exit(f'[失败] 调用 {method} /api/v1{path} 失败：{type(error).__name__}')
    try:
        return status, json.loads(raw) if raw else None
    except ValueError:
        return status, None


def must(result, status, what):
    """核对状态码，不符时打印错误码与说明并退出。"""
    got, body = result
    if got != status:
        detail = body or {}
        sys.exit(f'[失败] {what}：HTTP {got} {detail.get("code", "")} {detail.get("detail", "")}')
    print(f'[通过] {what}')
    return body


def main():
    """完整流程；返回进程退出码。"""
    parser = argparse.ArgumentParser(description='数据推送演示')
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--username', required=True)
    parser.add_argument('--receiver-url', required=True, help='平台访问本接收端用的地址，如 http://10.0.0.5:9900')
    parser.add_argument('--listen-seconds', type=int, default=600)
    parser.add_argument('--fail-seconds', type=int, default=0)
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        print('缺少环境变量 CONDUIT_DEMO_PASSWORD', file=sys.stderr)
        return 2
    base = args.base_url.rstrip('/')

    receiver = Receiver()
    server = serve(receiver, urlsplit(args.receiver_url).port or 80)
    token = must(call(base, 'POST', '/auth/login', body={'username': args.username, 'password': password}), 200,
                 f'登录 {args.username}')['accessToken']
    for old in must(call(base, 'GET', '/webhooks', token), 200, '读取推送列表'):
        if old['name'] == NAME:
            must(call(base, 'DELETE', f'/webhooks/{old["id"]}', token), 204, '删除上次的演示推送')
    created = must(call(base, 'POST', '/webhooks', token, {
        'name': NAME, 'url': args.receiver_url.rstrip('/') + '/conduit', 'onAlarm': True, 'onHandling': True,
        'onPresence': True, 'severities': [], 'scope': {'type': 'TENANT'}}), 201, '新建推送（告警、处理、上下线）')
    receiver.secret, hook = created['secret'], created['webhook']['id']
    result = must(call(base, 'POST', f'/webhooks/{hook}/test', token), 200, '发送测试')
    if not result['ok'] or 'test' not in receiver.seen.values():
        print(f'[失败] 测试消息没有送达：{result.get("error")} {result.get("httpStatus") or ""}')
        return 1
    print(f'[通过] 测试消息签名正确，耗时 {result["durationMs"]} 毫秒')

    try:
        if args.fail_seconds:
            print(f'假装故障 {args.fail_seconds} 秒：')
            receiver.failing = True
            time.sleep(args.fail_seconds)
            receiver.failing = False
            print(f'恢复正常，期间拒绝了 {receiver.refused} 次，平台会按间隔补发：')
        print(f'接收 {args.listen_seconds} 秒（Ctrl+C 提前结束）：')
        time.sleep(args.listen_seconds)
    except KeyboardInterrupt:
        pass
    finally:
        call(base, 'POST', f'/webhooks/{hook}/disable', token)
        server.shutdown()
    print(f'共收到 {len(receiver.seen)} 条不同的消息，签名不符 {receiver.bad} 条；演示推送已停用')
    return 1 if receiver.bad else 0


if __name__ == '__main__':
    sys.exit(main())
