#!/usr/bin/env python3
"""平台密钥演示（V0.7-A 补充，幂等）：用平台管理员账号创建一把只读平台密钥，用它调用平台接口，
演示只读拒绝（403）、不开放的接口（403）、不能调租户接口（403）与限流（429），最后吊销并确认失效（401）。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/platform-api-demo.py --base-url http://<web 地址>:8090 --username <平台管理员>

- 口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取，不写死、不打印；缺失时退出码 2。
- 每次运行先吊销名为「平台演示（脚本）」的未吊销密钥，再新建一把（只读、5 次/秒、7 天）。
- 完整密钥只在内存里使用，屏幕上只打印前缀 cdp_<keyId>_…。不修改任何租户、总线或重放任务。
- 任一预期不满足时退出码 1。只用 Python 3 标准库。
"""
import argparse
import http.client
import json
import os
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

KEY_NAME = '平台演示（脚本）'
RATE_LIMIT = 5
BURST = 15
KEYS = '/platform/api-keys'


class DemoFailure(Exception):
    """预期之外、无法继续的情况（网络错误、响应格式不符）；message 为给用户看的中文说明，不含密钥。"""


class Response:
    """一次 HTTP 调用的结果：状态码、响应头（小写键）与解析后的 JSON（非 JSON 时为 None）。"""

    def __init__(self, status, headers, body):
        self.status = status
        self.headers = {k.lower(): v for k, v in headers.items()}
        self.body = body

    def json(self, what):
        """要求响应体是 JSON 对象并返回它；否则抛 DemoFailure（中文说明 what 的响应格式不符）。"""
        if not isinstance(self.body, dict):
            raise DemoFailure(f'{what}：响应不是预期的 JSON 对象（HTTP {self.status}）')
        return self.body

    @property
    def code(self):
        """problem+json 中的错误码 code。"""
        return self.body.get('code') if isinstance(self.body, dict) else None


def call(base, method, path, token=None, body=None):
    """调用 /api/v1 下的接口；HTTP 错误也返回 Response（不抛出）；连不上、超时等网络错误抛 DemoFailure。"""
    headers = {'Accept': 'application/json'}
    data = None
    if body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode('utf-8')
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = Request(base + '/api/v1' + path, data=data, headers=headers, method=method)
    try:
        try:
            with urlopen(req, timeout=20) as resp:
                raw = resp.read()
                status, resp_headers = resp.status, dict(resp.headers)
        except HTTPError as error:
            raw = error.read()
            status, resp_headers = error.code, dict(error.headers or {})
    except URLError as error:
        raise DemoFailure(f'无法连接 {base}：{error.reason}') from None
    except (OSError, http.client.HTTPException) as error:
        # 超时（TimeoutError / socket.timeout）、连接被重置、响应不完整等；只给异常类型，不带请求内容
        raise DemoFailure(f'调用 {method} /api/v1{path.split("?")[0]} 失败：{type(error).__name__}') from None
    try:
        parsed = json.loads(raw) if raw else None
    except ValueError:
        parsed = None
    return Response(status, resp_headers, parsed)


def pace():
    """调用之间间隔 0.3 秒：正常演示步骤不应被自己的限流拒绝（429 只在专门的一步演示）。"""
    time.sleep(0.3)


def items(resp, what):
    """分页响应的 items 列表；格式不符抛 DemoFailure。"""
    value = resp.json(what).get('items')
    if not isinstance(value, list):
        raise DemoFailure(f'{what}：响应缺少 items 列表（HTTP {resp.status}）')
    return value


class Demo:
    """依次执行各步，记录不满足的预期。"""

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

    def expect(self, method, path, token, status, code, message, body=None):
        """调用并核对状态与错误码。"""
        pace()
        r = call(self.base, method, path, token, body)
        self.check(r.status == status and r.code == code, message, f'HTTP {r.status} {r.code or ""}')
        return r

    def run(self):
        """完整流程；返回进程退出码。"""
        login = call(self.base, 'POST', '/auth/login', body={'username': self.username, 'password': self.password})
        if not self.check(login.status == 200, f'登录 {self.username}', f'HTTP {login.status} {login.code or ""}'):
            return 1
        if not self.check((login.json('登录').get('user') or {}).get('role') == 'PLATFORM_ADMIN', '平台管理员身份',
                          '只有平台管理员能创建平台密钥'):
            return 1
        jwt = login.body['accessToken']

        # 1. 吊销旧的演示密钥（幂等）
        existing = call(self.base, 'GET', f'{KEYS}?status=ACTIVE&page=1&size=100', jwt)
        for k in items(existing, '平台密钥列表'):
            if k['name'] == KEY_NAME:
                revoked = call(self.base, 'POST', f'{KEYS}/{k["id"]}/revoke', jwt)
                self.check(revoked.status == 200, f'吊销旧密钥 cdp_{k["keyId"]}_…', f'HTTP {revoked.status}')

        # 2. 新建只读密钥
        created = call(self.base, 'POST', KEYS, jwt,
                       {'name': KEY_NAME, 'access': 'READ_ONLY', 'rateLimit': RATE_LIMIT, 'expiresInDays': 7})
        if not self.check(created.status == 201, f'新建只读平台密钥（{RATE_LIMIT} 次/秒，7 天）',
                          f'HTTP {created.status} {created.code or ""}'):
            return 1
        token, key = created.body['token'], created.body['key']
        print(f'  密钥 cdp_{key["keyId"]}_…（完整密钥只在创建响应中出现一次，本脚本不打印）')

        # 3. 读接口
        overview = self.expect('GET', '/platform/overview', token, 200, None, '平台总览')
        tenants = self.expect('GET', '/platform/tenants?page=1&size=10', token, 200, None, '租户列表')
        if tenants.status == 200:
            print(f'  共 {tenants.body.get("total")} 个租户，限流头 X-RateLimit-Limit={overview.headers.get("x-ratelimit-limit")}')
        self.expect('GET', '/platform/rules-runtime', token, 200, None, '规则运行时状态')
        doc = self.expect('GET', '/openapi.json/platform', token, 200, None, '平台接口文档')
        if doc.status == 200:
            print(f'  文档列出 {len(doc.body.get("paths") or {})} 个路径')

        # 4. 被拒的调用：都在进入业务之前拒绝，不产生任何效果
        self.expect('POST', '/platform/tenants', token, 403, 'API_KEY_READ_ONLY', '只读密钥新建租户被拒：403 API_KEY_READ_ONLY', {})
        self.expect('POST', '/platform/tenants/no-such-tenant/disable', token, 403, 'API_KEY_PATH_NOT_ALLOWED',
                    '停用租户不开放：403 API_KEY_PATH_NOT_ALLOWED')
        self.expect('POST', '/platform/tenants/no-such-tenant/enter', token, 403, 'API_KEY_PATH_NOT_ALLOWED',
                    '进入租户不开放：403 API_KEY_PATH_NOT_ALLOWED')
        self.expect('GET', KEYS, token, 403, 'API_KEY_PATH_NOT_ALLOWED', '密钥不能管理密钥：403 API_KEY_PATH_NOT_ALLOWED')
        self.expect('GET', '/devices', token, 403, 'API_KEY_PATH_NOT_ALLOWED', '租户接口不开放：403 API_KEY_PATH_NOT_ALLOWED')

        # 5. 新一秒起点连发 → 出现 429
        time.sleep(1 - (time.time() % 1) + 0.01)
        # 并发发出：租户列表要逐个统计，设备多时一次就要几百毫秒，逐个发每秒不到上限
        with ThreadPoolExecutor(max_workers=BURST) as pool:
            statuses = list(pool.map(lambda _: call(self.base, 'GET', '/platform/telemetry/replay', token).status,
                                     range(BURST)))
        ok_count, limited = statuses.count(200), statuses.count(429)
        self.check(limited > 0 and ok_count + limited == BURST,
                   f'同时发 {BURST} 次：{ok_count} 次 200，{limited} 次 429 RATE_LIMITED', f'状态 {statuses}')

        # 6. 调用记录（异步批量写入，约 1 秒落库）
        time.sleep(3)
        calls = call(self.base, 'GET', f'{KEYS}/{key["id"]}/calls?page=1&size=100', jwt)
        dist = {}
        for c in items(calls, '调用记录'):
            dist[c['status']] = dist.get(c['status'], 0) + 1
        self.check({200, 403, 429} <= set(dist), '调用记录含 200、403、429：'
                   + '，'.join(f'{s} × {n}' for s, n in sorted(dist.items())))

        # 7. 吊销后立即失效
        revoked = call(self.base, 'POST', f'{KEYS}/{key["id"]}/revoke', jwt)
        self.check(revoked.status == 200, '吊销密钥', f'HTTP {revoked.status}')
        self.expect('GET', '/platform/overview', token, 401, 'API_KEY_INVALID', '吊销后调用：401 API_KEY_INVALID')

        print()
        print('界面「系统管理 → 平台密钥」可看到该密钥（已吊销）与它的调用记录。')
        if self.failures:
            print(f'有 {self.failures} 项预期不满足')
            return 1
        print('全部预期满足')
        return 0


def main():
    parser = argparse.ArgumentParser(description='Conduit IoT 平台密钥演示')
    parser.add_argument('--base-url', default='http://localhost:8090', help='站点地址（web 入口），缺省 http://localhost:8090')
    parser.add_argument('--username', required=True, help='平台管理员用户名')
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        print('请先设置环境变量 CONDUIT_DEMO_PASSWORD（平台管理员口令）', file=sys.stderr)
        return 2
    try:
        return Demo(args.base_url.rstrip('/'), args.username, password).run()
    except DemoFailure as failure:
        print(f'[失败] {failure}')
        return 1
    except (KeyError, TypeError, AttributeError, ValueError) as error:
        # 响应字段缺失或类型不符：只报类型，不打印堆栈与响应内容（可能含密钥）
        print(f'[失败] 接口返回的内容不符合预期（{type(error).__name__}），请确认 --base-url 指向 Conduit 的 web 入口')
        return 1


if __name__ == '__main__':
    sys.exit(main())
