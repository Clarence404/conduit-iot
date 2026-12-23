#!/usr/bin/env python3
"""V0.7-A 开放 API 演示（幂等）：用演示租户管理员账号创建一把只读 API 密钥，用它调用业务接口，
演示只读拒绝（403）与限流（429），最后打印该密钥的调用记录。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/api-demo.py --base-url http://<web 地址>:8090 --username <租户管理员>

- 口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取，不写死、不打印；缺失时退出码 2。
- 每次运行先吊销本人名为「演示集成（脚本）」的有效密钥，再新建一把（只读、5 次/秒、30 天）。
- 完整密钥只在内存里使用，屏幕上只打印前缀 cdk_<keyId>_…。
- 每步打印中文结果；任一预期不满足时退出码 1。只用 Python 3 标准库。
"""
import argparse
import json
import os
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen

KEY_NAME = '演示集成（脚本）'
RATE_LIMIT = 5
BURST = 15


class Response:
    """一次 HTTP 调用的结果：状态码、响应头（小写键）与解析后的 JSON（非 JSON 时为 None）。"""

    def __init__(self, status, headers, body):
        self.status = status
        self.headers = {k.lower(): v for k, v in headers.items()}
        self.body = body

    @property
    def code(self):
        """problem+json 中的错误码 code。"""
        return self.body.get('code') if isinstance(self.body, dict) else None


def call(base, method, path, token=None, body=None):
    """调用 /api/v1 下的接口；HTTP 错误也返回 Response（不抛出），网络错误退出码 1。"""
    headers = {'Accept': 'application/json'}
    data = None
    if body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode('utf-8')
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = Request(base + '/api/v1' + path, data=data, headers=headers, method=method)
    try:
        with urlopen(req, timeout=20) as resp:
            raw = resp.read()
            status, resp_headers = resp.status, dict(resp.headers)
    except HTTPError as error:
        raw = error.read()
        status, resp_headers = error.code, dict(error.headers)
    except URLError as error:
        print(f'[失败] 无法连接 {base}：{error.reason}')
        sys.exit(1)
    try:
        parsed = json.loads(raw) if raw else None
    except ValueError:
        parsed = None
    return Response(status, resp_headers, parsed)


class Demo:
    """按 spec 第 14 节的步骤依次执行，记录不满足的预期。"""

    def __init__(self, base, username, password):
        self.base = base
        self.username = username
        self.password = password
        self.failures = 0

    def check(self, ok, message, detail=''):
        """打印一步的结果；不满足时计数。"""
        if ok:
            print(f'[通过] {message}')
        else:
            self.failures += 1
            print(f'[失败] {message}' + (f'（{detail}）' if detail else ''))
        return ok

    def run(self):
        """完整流程；返回进程退出码。"""
        login = call(self.base, 'POST', '/auth/login', body={'username': self.username, 'password': self.password})
        if not self.check(login.status == 200, f'登录 {self.username}', f'HTTP {login.status} {login.code or ""}'):
            return 1
        user = login.body.get('user') or {}
        if not self.check(user.get('tenantCode') is not None, f'租户用户，所属租户 {user.get("tenantCode")}',
                          '平台管理员不能创建 API 密钥，请用租户用户'):
            return 1
        jwt = login.body['accessToken']

        # 1. 吊销旧的演示密钥（幂等）
        mine = call(self.base, 'GET', '/me/api-keys?page=1&size=100', jwt)
        if not self.check(mine.status == 200, '读取我的密钥', f'HTTP {mine.status} {mine.code or ""}'):
            return 1
        old = [k for k in mine.body['items'] if k['name'] == KEY_NAME and k['status'] == 'ACTIVE']
        for k in old:
            revoked = call(self.base, 'POST', f'/me/api-keys/{k["id"]}/revoke', jwt)
            self.check(revoked.status == 200, f'吊销旧密钥 cdk_{k["keyId"]}_…', f'HTTP {revoked.status}')
        if not old:
            print(f'[说明] 没有名为「{KEY_NAME}」的有效旧密钥')

        # 2. 新建只读密钥
        created = call(self.base, 'POST', '/me/api-keys', jwt,
                       {'name': KEY_NAME, 'access': 'READ_ONLY', 'rateLimit': RATE_LIMIT, 'expiresInDays': 30})
        if not self.check(created.status == 201, f'新建只读密钥（限流 {RATE_LIMIT} 次/秒，30 天）',
                          f'HTTP {created.status} {created.code or ""}'):
            return 1
        token = created.body['token']
        key = created.body['key']
        print(f'  密钥 cdk_{key["keyId"]}_…（完整密钥只在创建响应中出现一次，本脚本不打印）')

        # 3. 用密钥调用读接口
        devices = call(self.base, 'GET', '/devices?page=1&size=10', token)
        if not self.check(devices.status == 200, f'设备列表：共 {(devices.body or {}).get("total")} 台',
                          f'HTTP {devices.status} {devices.code or ""}'):
            return 1
        limit = devices.headers.get('x-ratelimit-limit')
        self.check(limit == str(RATE_LIMIT),
                   f'限流头 X-RateLimit-Limit={limit}、X-RateLimit-Remaining={devices.headers.get("x-ratelimit-remaining")}')

        device_key, prop = None, None
        for d in devices.body['items']:
            latest = call(self.base, 'GET', f'/devices/{quote(d["deviceKey"], safe="")}/latest', token)
            if latest.status != 200:
                self.check(False, f'设备 {d["deviceKey"]} 最新值', f'HTTP {latest.status} {latest.code or ""}')
                return 1
            # 历史只查数值 / 布尔测点（TEXT 测点历史查询 400）
            numeric = [v for v in latest.body['values'] if isinstance(v['value'], (int, float))]
            if numeric:
                device_key, prop = d['deviceKey'], numeric[0]['identifier']
                print(f'[通过] 设备 {device_key} 最新值：{len(latest.body["values"])} 个测点')
                break
        if not self.check(device_key is not None, '找到有最新值的设备', '前 10 台设备都没有最新值，请先运行模拟器'):
            return 1

        history = call(self.base, 'GET', f'/devices/{quote(device_key, safe="")}/history?properties={quote(prop)}', token)
        self.check(history.status == 200, f'设备 {device_key} 最近 1 小时 {prop} 历史',
                   f'HTTP {history.status} {history.code or ""}')

        alarms = call(self.base, 'GET', '/alarms?state=ACTIVE&page=1&size=10', token)
        self.check(alarms.status == 200, f'活跃告警：{(alarms.body or {}).get("total")} 条',
                   f'HTTP {alarms.status} {alarms.code or ""}')

        # 4. 只读密钥调用写接口 → 403 API_KEY_READ_ONLY（在调用业务之前拒绝，不会确认任何告警）
        write = call(self.base, 'POST', '/alarms/ack', token, {'ids': [1], 'note': 'api-demo'})
        self.check(write.status == 403 and write.code == 'API_KEY_READ_ONLY',
                   '写接口 POST /alarms/ack 被拒：403 API_KEY_READ_ONLY', f'HTTP {write.status} {write.code}')

        # 5. 清单外接口 → 403 API_KEY_PATH_NOT_ALLOWED
        users = call(self.base, 'GET', '/users', token)
        self.check(users.status == 403 and users.code == 'API_KEY_PATH_NOT_ALLOWED',
                   '清单外接口 GET /users 被拒：403 API_KEY_PATH_NOT_ALLOWED', f'HTTP {users.status} {users.code}')

        # 6. 新一秒起点连发 15 次 → 出现 429
        time.sleep(1 - (time.time() % 1) + 0.01)
        statuses = [call(self.base, 'GET', '/devices?page=1&size=1', token).status for _ in range(BURST)]
        ok_count, limited = statuses.count(200), statuses.count(429)
        self.check(limited > 0 and ok_count + limited == BURST,
                   f'1 秒内连发 {BURST} 次：{ok_count} 次 200，{limited} 次 429 RATE_LIMITED',
                   f'状态 {statuses}')

        # 7. 调用记录（异步批量写入，约 1 秒落库）
        time.sleep(3)
        calls = call(self.base, 'GET', f'/me/api-keys/{key["id"]}/calls?page=1&size=100', jwt)
        if self.check(calls.status == 200, f'调用记录：共 {(calls.body or {}).get("total")} 条',
                      f'HTTP {calls.status} {calls.code or ""}'):
            dist = {}
            for c in calls.body['items']:
                dist[c['status']] = dist.get(c['status'], 0) + 1
            print('  状态分布：' + '，'.join(f'{s} × {n}' for s, n in sorted(dist.items())))
            self.check(any(200 <= s < 300 for s in dist) and 403 in dist and 429 in dist,
                       '调用记录含 2xx、403、429 三种状态')

        print()
        print('界面「系统管理 → API 密钥」可看到该密钥、最后使用时间与调用记录；页头可下载 OpenAPI 文档。')
        if self.failures:
            print(f'有 {self.failures} 项预期不满足')
            return 1
        print('全部预期满足')
        return 0


def main():
    parser = argparse.ArgumentParser(description='Conduit IoT 开放 API 演示（V0.7-A）')
    parser.add_argument('--base-url', default='http://localhost:8090', help='站点地址（web 入口），缺省 http://localhost:8090')
    parser.add_argument('--username', required=True, help='演示租户管理员用户名')
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        print('请先设置环境变量 CONDUIT_DEMO_PASSWORD（演示账号口令）', file=sys.stderr)
        return 2
    return Demo(args.base_url.rstrip('/'), args.username, password).run()


if __name__ == '__main__':
    sys.exit(main())
