#!/usr/bin/env python3
"""配置导入导出演示（V0.7-C，幂等）：把一个租户的配置导出成文件，导入一个空的演示租户，再导一次确认全部「不变」。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/config-demo.py --base-url http://<web 地址>:8090 --username <平台管理员> \
        --source <来源租户编码> [--target config-demo] [--out 文件名.json]

- 目标租户不存在时新建（管理员口令随机生成、不打印，需要登录时由平台管理员进入租户或重置密码）；已存在时按「用文件覆盖」导入。
- 口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取。来源租户只读，不做任何改动。
- 再次预览不是全部「不变」（除去本来就有问题的）时退出码 1。
只用 Python 3 标准库；接口调用复用同目录的 webhook-demo.py。
"""
import argparse
import importlib.util
import json
import os
import pathlib
import secrets
import sys

_spec = importlib.util.spec_from_file_location('webhook_demo', pathlib.Path(__file__).with_name('webhook-demo.py'))
demo = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(demo)
demo.TIMEOUT = 300

NAMES = {'CREATE': '新建', 'UPDATE': '更新', 'UNCHANGED': '不变', 'SKIP': '保留现有', 'PROBLEM': '有问题'}


def show(title, result):
    """打印各处理结果的项数，以及有问题与需要留意的项。"""
    print(f'{title}：' + '，'.join(f'{NAMES[k]} {v}' for k, v in result['counts'].items() if v))
    for item in result['items']:
        for problem in item['problems']:
            print(f"  [有问题] {item['type']} {item['name']}：{problem['message']}")
        for note in item['notes']:
            print(f"  [留意] {item['type']} {item['name']}：{note}")


def main():
    parser = argparse.ArgumentParser(description='配置导入导出演示')
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--username', required=True, help='平台管理员')
    parser.add_argument('--source', required=True, help='来源租户编码')
    parser.add_argument('--target', default='config-demo', help='目标租户编码，不存在时新建')
    parser.add_argument('--out', help='把导出的文件存到这里')
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        sys.exit('请先设置环境变量 CONDUIT_DEMO_PASSWORD')
    if args.source == args.target:
        sys.exit('来源与目标不能是同一个租户')
    base = args.base_url.rstrip('/')

    def call(method, path, token, body=None, status=200, what=''):
        return demo.must(demo.call(base, method, path, token, body), status, what or path)

    platform = call('POST', '/auth/login', None, {'username': args.username, 'password': password}, what='登录')['accessToken']

    def enter(code):
        return call('POST', f'/platform/tenants/{code}/enter', platform, what=f'进入租户 {code}')['accessToken']

    file = call('GET', '/config-export', enter(args.source), what='导出')
    print(f"已导出 {file['source']['tenant']}：" + '，'.join(f'{k} {len(v)}' for k, v in file.items() if isinstance(v, list)))
    if args.out:
        pathlib.Path(args.out).write_text(json.dumps(file, ensure_ascii=False, indent=2), encoding='utf-8')
        print(f'文件已存到 {args.out}')

    # 平台管理员的会话在进入租户后属于那个租户，回到平台身份再做平台操作
    platform = call('POST', '/auth/login', None, {'username': args.username, 'password': password}, what='登录')['accessToken']
    status, _ = demo.call(base, 'POST', '/platform/tenants', platform, {
        'code': args.target, 'name': '配置导入演示',
        'admin': {'username': args.target.replace('-', '_') + '_admin', 'displayName': '演示管理员',
                  'password': 'A1' + secrets.token_urlsafe(24)}})
    if status == 201:
        print(f'已新建空租户 {args.target}')
    elif status != 409:
        sys.exit(f'新建租户失败：HTTP {status}')
    target = enter(args.target)

    body = {'file': file, 'mode': 'OVERWRITE', 'enableRules': False}
    preview = call('POST', '/config-import/preview', target, body, what='预览')
    show('预览', preview)
    if preview['counts']['CREATE'] + preview['counts']['UPDATE']:
        applied = call('POST', '/config-import', target, {**body, 'digest': preview['digest']}, what='导入')
        show('已导入', applied)
    again = call('POST', '/config-import/preview', target, body, what='再次预览')
    show('同一文件再导一次', again)
    if again['counts']['CREATE'] + again['counts']['UPDATE']:
        sys.exit('再次导入仍有改动，不符合预期')
    print('完成。平台管理员可在「租户管理」进入该租户查看。')


if __name__ == '__main__':
    main()
