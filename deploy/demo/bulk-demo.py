#!/usr/bin/env python3
"""多租户演示数据（可重复执行）：给每个演示租户补项目、站点、设备、告警规则、看板、报表与成员，另建 5 个行业租户。

用法：
    CONDUIT_DEMO_PASSWORD=... python3 deploy/demo/bulk-demo.py --base-url http://<web 地址>:8090 \
        --username <平台管理员> --mqtt-host <EMQX 地址> [--mqtt-port 1883] [--days 7]

- 全部经正式接口创建；按编码、名称、设备 Key 判断，已存在的跳过，不覆盖、不删除。
- 新建的设备以自己的身份经 MQTT 补传近 --days 天的历史（每小时一条），历史告警由规则按这些数据判出。
  已有上报的设备不再补传。先在部署包 .env 设 SIM_EXCLUDE_PRODUCTS=压测产品,消防水箱监测仪，补传完成后重启模拟器，这些设备才开始实时上报（模拟器会重置它们的密钥）。
- 成员的口令随机生成、不打印；查看数据用平台管理员「进入租户」。口令只从环境变量 CONDUIT_DEMO_PASSWORD 读取。
只用 Python 3 标准库；接口调用复用同目录的 webhook-demo.py。
"""
import argparse
import collections
import csv
import importlib.util
import io
import json
import math
import os
import pathlib
import random
import secrets
import socket
import struct
import sys
import time
from urllib.request import Request, urlopen

_spec = importlib.util.spec_from_file_location('webhook_demo', pathlib.Path(__file__).with_name('webhook-demo.py'))
demo = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(demo)
demo.TIMEOUT = 120
HOUR = 3_600_000


def prop(identifier, name, unit='', kind='DOUBLE', low=None, high=None, decimals=1, items=None):
    """物模型属性。同名测点在全平台必须同一类型，数值一律用 DOUBLE。"""
    return {'identifier': identifier, 'name': name, 'dataType': kind, 'unit': unit or None, 'minValue': low, 'maxValue': high,
            'decimals': decimals if kind == 'DOUBLE' else None,
            'enumItems': [{'value': i, 'label': v} for i, v in enumerate(items)] if items else None}


STATE = ['停机', '运行', '待机', '故障']
# 产品：名称 → (Key 前缀, 物模型；None 表示用租户里已有的同名产品)
PRODUCTS = {
    '螺杆空压机': ('air', [prop('exhaustPressure', '排气压力', 'MPa', decimals=2), prop('motorPower', '电机功率', 'kW', high=132),
                      prop('unitTemp', '设备温度', '℃'), prop('runState', '运行状态', kind='ENUM', items=STATE)]),
    '数控机床': ('cnc', [prop('spindleSpeed', '主轴转速', 'rpm', low=800, high=12000, decimals=0),
                     prop('spindleLoad', '主轴负载', '%', low=10, high=100), prop('spindleTemp', '主轴设备温度', '℃'),
                     prop('runState', '运行状态', kind='ENUM', items=STATE)]),
    '空调机组': ('ahu', [prop('returnTemp', '回风温度', '℃'), prop('returnHumidity', '回风湿度', '%'),
                     prop('unitPower', '机组功率', 'kW', high=45), prop('filterLoad', '滤网堵塞率', '%', low=5, high=95)]),
    '楼层电表': ('fm', [prop('Ua', 'A 相电压', 'V'), prop('Ia', 'A 相电流', 'A'), prop('totalPower', '总有功功率', 'kW', high=80)]),
    '大棚环境监测仪': ('gh', [prop('airTemp', '棚内温度', '℃'), prop('airHumidity', '棚内湿度', '%'),
                       prop('soilMoisture', '土壤含水率', '%', low=18, high=60), prop('co2', '二氧化碳', 'ppm', decimals=0)]),
    '灌溉控制器': ('irr', [prop('irrigationFlow', '灌溉流量', 'm³/h', decimals=2), prop('pipePressure', '管道压力', 'MPa', decimals=2),
                      prop('tankLevel', '蓄水池液位', '%', low=15, high=95)]),
    '直流快充桩': ('dc', [prop('outPower', '输出功率', 'kW', high=120), prop('outCurrent', '输出电流', 'A', high=250),
                     prop('moduleTemp', '模块温度', '℃'), prop('chargeState', '充电状态', kind='ENUM', items=['空闲', '充电中', '已充满', '故障'])]),
    '储能电池柜': ('ess', [prop('soc', '剩余电量', '%', low=10, high=98), prop('cellTempMax', '设备内部最高温度', '℃'),
                      prop('essPower', '充放电功率', 'kW', high=100)]),
    '岸桥电机监测': ('qc', [prop('hoistPower', '起升功率', 'kW', high=400), prop('motorTemp', '电机内部温度', '℃'),
                      prop('vibration', '轴承振动', 'mm/s', low=0.5, high=9, decimals=2)]),
    '码头气象站': ('wx', [prop('windSpeed', '风速', 'm/s'), prop('ambientTemp', '环境温度', '℃'), prop('visibility', '能见度', 'km', low=0.5, high=20)]),
    '环境传感器': ('env', None), '三相电表（华东）': ('meter', None), '变压器温控器': ('trf', None), '智能水表': ('water', None),
    '水质监测仪': ('wq', None), '光伏逆变器': ('pv', None), '气象站': ('ws', None),
}
# 阈值规则：产品 → (名称, 测点, 比较, 限值, 级别, 持续分钟)
RULES = {
    '螺杆空压机': ('空压机温度过高', 'unitTemp', 'GT', 64, 'CRITICAL', 5), '数控机床': ('主轴负载过高', 'spindleLoad', 'GT', 96, 'MAJOR', 5),
    '空调机组': ('滤网需要更换', 'filterLoad', 'GT', 90, 'MINOR', 10), '楼层电表': ('楼层电流过大', 'Ia', 'GT', 52, 'MAJOR', 5),
    '大棚环境监测仪': ('土壤缺水', 'soilMoisture', 'LT', 20, 'MAJOR', 10), '灌溉控制器': ('蓄水池液位过低', 'tankLevel', 'LT', 18, 'CRITICAL', 5),
    '直流快充桩': ('充电模块过热', 'moduleTemp', 'GT', 64, 'CRITICAL', 5), '储能电池柜': ('电池柜温度过高', 'cellTempMax', 'GT', 64, 'CRITICAL', 5),
    '岸桥电机监测': ('轴承振动超标', 'vibration', 'GT', 8.5, 'CRITICAL', 5), '码头气象站': ('能见度过低', 'visibility', 'LT', 1.5, 'MAJOR', 10),
    '环境传感器': ('二氧化碳浓度偏高', 'co2', 'GT', 880, 'MINOR', 10), '三相电表（华东）': ('A 相电流过大', 'Ia', 'GT', 52, 'MAJOR', 5),
    '变压器温控器': ('绕组温度预警', 'oilTemp', 'GT', 85, 'MAJOR', 5), '智能水表': ('水压过低', 'pressure', 'LT', 0.26, 'MAJOR', 10),
    '水质监测仪': ('浊度超标', 'turbidity', 'GT', 0.95, 'CRITICAL', 10), '光伏逆变器': ('逆变器机内过热', 'invTemp', 'GT', 64, 'MAJOR', 5),
    '气象站': ('大风预警', 'windSpeed', 'GT', 7.8, 'MINOR', 5),
}
# 消防水箱监测仪：不参加模拟，报过一次数据就失联，其中两台水位过低，因此每个租户都有持续的活跃告警
TANK = '消防水箱监测仪'
TANK_MODEL = [prop('fireTankLevel', '水箱液位', '%', low=0, high=100), prop('fireTankTemp', '水箱水温', '℃')]
TANK_LEVELS = [12.5, 86.0, 18.2, 91.4, 78.6]
# 租户：编码 → 名称（None 表示已有）、客户、项目 → 站点、[(产品, 台数)]、成员
TENANTS = {
    'default': (None, [], [('科创园能源托管', ['科创园 A 座', '科创园 B 座', '科创园数据机房'])], [('环境传感器', 80)], ['林晓', '周远']),
    'huadong-power': (None, ['苏南纺织', '临港装备'], [('苏南纺织配电托管', ['纺织一厂配电房', '纺织二厂配电房', '印染车间配电房']),
                                              ('临港装备园运维', ['临港总装车间', '临港涂装车间'])],
                      [('三相电表（华东）', 80), ('变压器温控器', 40)], ['陈立', '许静', '高原']),
    'huanan-water': (None, ['滨海新区水务'], [('滨海新区分区计量', ['滨海北片区', '滨海南片区', '滨海工业区']), ('老城区管网改造', ['东门片区', '西关片区'])],
                     [('智能水表', 80), ('水质监测仪', 30)], ['黄敏', '梁宇', '何安']),
    'xibei-energy': (None, ['绿电投资'], [('敦煌光伏二期', ['敦煌一号方阵', '敦煌二号方阵', '敦煌三号方阵']), ('屋顶分布式光伏', ['物流园屋顶', '会展中心屋顶'])],
                     [('光伏逆变器', 80), ('气象站', 15)], ['马骏', '杨帆', '田野']),
    'config-demo': (None, [], [('演示厂区扩建', ['演示厂区东站', '演示厂区西站'])], [('三相电表（华东）', 40), ('变压器温控器', 20)], ['方圆']),
    'huazhong-factory': ('华中智造', ['长江重工', '东湖精密'], [('武汉总装基地', ['一号联合厂房', '二号联合厂房', '动力站房']), ('襄阳机加工厂', ['机加一车间', '机加二车间'])],
                         [('螺杆空压机', 40), ('数控机床', 80)], ['孙浩', '罗琳', '曹阳']),
    'jiangnan-park': ('江南智慧园区', ['园区物业', '云启科技'], [('太湖科技园', ['研发楼', '办公楼', '展示中心']), ('运河文创园', ['文创一区', '文创二区'])],
                      [('空调机组', 70), ('楼层电表', 60)], ['沈悦', '顾明', '陆遥']),
    'luyuan-farm': ('绿源现代农业', ['绿源合作社'], [('寿光蔬菜基地', ['番茄大棚区', '黄瓜大棚区', '育苗中心']), ('平谷果园', ['桃园东区', '桃园西区'])],
                    [('大棚环境监测仪', 80), ('灌溉控制器', 40)], ['韩冬', '宋雨', '郑禾']),
    'huabei-charging': ('华北充电运营', ['畅行出租', '同城配送'], [('北京城区快充网络', ['望京充电站', '亦庄充电站', '丰台充电站']), ('京津高速服务区', ['廊坊服务区', '武清服务区'])],
                        [('直流快充桩', 80), ('储能电池柜', 25)], ['吴迪', '赵欣', '钱磊']),
    'xinghai-port': ('星海港务', ['远洋集运'], [('集装箱码头', ['一号泊位', '二号泊位', '三号泊位']), ('散货码头', ['矿石泊位', '粮食泊位'])],
                     [('岸桥电机监测', 60), ('码头气象站', 12)], ['唐海', '冯涛', '蒋帆']),
}


class Api:
    """某个身份下的接口调用；期望之外的状态码直接退出，不逐条打印。"""

    def __init__(self, base, token=None):
        self.base, self.token = base, token

    def __call__(self, method, path, body=None, ok=(200, 201, 204)):
        status, data = demo.call(self.base, method, path, self.token, body)
        if status not in ok:
            detail = data or {}
            sys.exit(f'[失败] {method} {path}：HTTP {status} {detail.get("code", "")} {detail.get("detail", "")} {detail.get("path", "")}')
        return data

    def pages(self, path):
        """分页读全部。"""
        items, page = [], 1
        while True:
            r = self('GET', f'{path}{"&" if "?" in path else "?"}page={page}&size=100')
            items += r['items']
            if len(items) >= r['total'] or not r['items']:
                return items
            page += 1

    def import_devices(self, product_key, rows):
        """批量导入设备，返回带明文密钥的结果。"""
        text = io.StringIO()
        writer = csv.writer(text)
        writer.writerow(['name', 'siteCode', 'assetCode', 'deviceKey'])
        writer.writerows(rows)
        mark = secrets.token_hex(12)
        parts = [f'--{mark}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n' for k, v in (('productKey', product_key), ('dryRun', 'false'))]
        body = (''.join(parts) + f'--{mark}\r\nContent-Disposition: form-data; name="file"; filename="d.csv"\r\n'
                f'Content-Type: text/csv\r\n\r\n{text.getvalue()}\r\n--{mark}--\r\n').encode()
        request = Request(self.base + '/api/v1/device-imports', data=body, method='POST', headers={
            'Authorization': 'Bearer ' + self.token, 'Content-Type': f'multipart/form-data; boundary={mark}'})
        try:
            with urlopen(request, timeout=120) as r:
                return json.load(r)
        except OSError as e:
            sys.exit(f'[失败] 导入设备：{e} {e.read().decode()[:500] if hasattr(e, "read") else ""}')


def value(p, device_no, hour, seed):
    """补传用的一个测点值，范围与模拟器接近、不越过演示规则的限值；累计量与枚举以外返回数字，跳过的返回 None。"""
    rnd = random.Random(f'{seed}-{p["identifier"]}-{hour}')
    noise, name, unit = rnd.gauss(0, 1), p['identifier'], p['unit'] or ''
    local = (hour + 8) % 24
    day = max(0.0, math.sin((local - 6) / 12 * math.pi)) if 6 <= local <= 18 else 0.0
    busy = 0.35 + 0.55 * max(0.0, math.sin((local - 5) / 16 * math.pi)) if 5 <= local <= 21 else 0.35
    scale = 0.7 + (device_no * 37 % 50) / 100
    low, high = p.get('minValue'), p.get('maxValue')
    if p['dataType'] == 'ENUM':
        values = [e['value'] for e in p['enumItems']]
        return values[1] if len(values) > 1 and rnd.random() < 0.85 else values[0]
    if p['dataType'] == 'BOOL':
        return False
    if name in ('EPimp', 'totalVol', 'alarmThreshold', 'powerLimit') or p['dataType'] == 'TEXT':
        return None   # 累计量由模拟器接着算，补传会前后对不上；阈值由影子决定
    if name in ('irradiance', 'pac'):
        return max(0.0, (900 if name == 'irradiance' else 45) * day * (0.85 + noise * 0.05))
    if name == 'eday':
        return 0.0 if local < 6 else 30 * scale * min(1.0, (1 - math.cos(min(local - 6, 12) / 12 * math.pi)) / 2)
    if name in ('unitTemp', 'spindleTemp', 'moduleTemp', 'cellTempMax', 'motorTemp', 'invTemp', 'oilTemp'):
        return 32 + 22 * busy * scale + noise
    special = {'co2': (430, 780), 'pressure': (0.3, 0.42), 'pipePressure': (0.28, 0.42), 'exhaustPressure': (0.28, 0.44), 'turbidity': (0.15, 0.7),
               'chlorine': (0.35, 0.75), 'ph': (6.9, 7.7), 'pm25': (12, 65), 'windSpeed': (1, 6.5), 'filterLoad': (10, 80),
               'soilMoisture': (26, 55), 'tankLevel': (30, 90), 'vibration': (0.8, 5), 'visibility': (4, 18), 'spindleLoad': (20, 88)}.get(name)
    if unit == 'V':
        return 226 + noise * 1.5
    if unit in ('A', 'kW'):
        return max(0.0, (high * 0.7 if high else 40) * busy * min(scale, 1.1) * (1 + noise * 0.04))
    if unit == '℃':
        return 21 + 7 * day + noise * 0.4 + scale
    if 'umidity' in name:
        return 62 - 14 * day + noise * 2
    if 'low' in name.lower():
        return max(0.0, 14 * busy * scale * (1 + noise * 0.05))
    a, b = special or (low if low is not None else 0, high if high is not None else 100)
    wave = 0.5 + 0.35 * math.sin(hour / (5 + device_no % 7) + device_no) + noise * 0.05
    return a + (b - a) * min(1.0, max(0.0, wave))


class Mqtt:
    """最小的 MQTT 3.1.1 客户端：连接、QoS 1 发布、等确认。"""

    def __init__(self, host, port, key, secret):
        self.sock = socket.create_connection((host, port), timeout=60)
        self.pid = 0
        text = lambda s: struct.pack('!H', len(s.encode())) + s.encode()
        self.packet(0x10, text('MQTT') + bytes([4, 0xC2]) + struct.pack('!H', 600) + text(key) + text(key) + text(secret))
        kind, body = self.read()
        if kind != 0x20 or body[1] != 0:
            sys.exit(f'[失败] 设备 {key} 连接被拒绝')

    def packet(self, head, body):
        size, length = len(body), b''
        while True:
            size, digit = size // 128, size % 128
            length += bytes([digit | (0x80 if size else 0)])
            if not size:
                break
        self.sock.sendall(bytes([head]) + length + body)

    def exact(self, n):
        data = b''
        while len(data) < n:
            more = self.sock.recv(n - len(data))
            if not more:
                sys.exit('[失败] MQTT 连接中断')
            data += more
        return data

    def read(self):
        head, size, shift = self.exact(1)[0], 0, 0
        while True:
            digit = self.exact(1)[0]
            size |= (digit & 127) << shift
            shift += 7
            if digit < 128:
                return head & 0xF0, self.exact(size)

    def publish(self, topic, payload):
        self.pid = self.pid % 65535 + 1
        raw = topic.encode()
        self.packet(0x32, struct.pack('!H', len(raw)) + raw + struct.pack('!H', self.pid) + json.dumps(payload).encode())

    def confirmed(self):
        while self.read()[0] != 0x40:
            pass

    def close(self):
        self.packet(0xE0, b'')
        self.sock.close()


def layout(products):
    """运行看板：设备状态、数值、仪表、趋势、对比、设备表与活跃告警。products 为 [(产品 Key, 物模型, 设备 Key 列表)]。"""
    def numeric(model):
        return [p for p in model if p['dataType'] == 'DOUBLE' and p['identifier'] not in ('EPimp', 'totalVol', 'alarmThreshold')]
    (key, model, devices), other = products[0], products[-1]
    main, side = numeric(model), numeric(other[1])
    top = lambda p: p['maxValue'] or {'V': 260, 'A': 60, '℃': 100, 'MPa': 1}.get(p['unit'], 100)
    widgets = [('status', 'DEVICE_STATUS', '设备状态', 0, 0, 6, 6, {'scope': {'type': 'TENANT'}}),
               ('v1', 'VALUE', main[0]['name'], 6, 0, 5, 3, {'deviceKey': devices[0], 'property': main[0]['identifier']}),
               ('v2', 'VALUE', side[0]['name'], 6, 3, 5, 3, {'deviceKey': other[2][0], 'property': side[0]['identifier']}),
               ('g1', 'GAUGE', main[1]['name'], 11, 0, 6, 6, {'deviceKey': devices[1], 'property': main[1]['identifier'], 'min': 0, 'max': top(main[1])}),
               ('g2', 'GAUGE', side[-1]['name'], 17, 0, 7, 6, {'deviceKey': other[2][1], 'property': side[-1]['identifier'], 'min': 0, 'max': top(side[-1])}),
               ('line', 'LINE', main[1]['name'] + '趋势', 0, 6, 12, 8, {'series': [{'deviceKey': d, 'property': main[1]['identifier']} for d in devices[:4]]}),
               ('bar', 'BAR', side[0]['name'] + '对比', 12, 6, 12, 8, {'property': side[0]['identifier'], 'deviceKeys': other[2][:10], 'sort': 'DESC'}),
               ('table', 'DEVICE_TABLE', '设备列表', 0, 14, 14, 8, {'scope': {'type': 'TENANT'}, 'productKey': key,
                                                                'properties': [p['identifier'] for p in main[:4]], 'limit': 20}),
               ('alarms', 'ALARM_LIST', '活跃告警', 14, 14, 10, 8, {'scope': {'type': 'TENANT'}, 'limit': 10})]
    return {'schema': 1, 'settings': {'refresh': '30s', 'timeRange': {'preset': '7d'}},
            'widgets': [dict(zip(('id', 'type', 'title', 'x', 'y', 'w', 'h', 'config'), w)) for w in widgets]}


def seed(api, code, spec, counts, stuck):
    """补一个租户的配置与设备，返回新建的设备 [(产品 Key, 产品名, 物模型, 设备 Key, 密钥)]；
    消防水箱另记入 stuck [(产品 Key, 设备 Key, 密钥)]。"""
    _, customers, projects, products, people = spec

    def ensure(path, known, body, label, key='code'):
        if body[key] not in known:
            api('POST', path, body)
            counts[label] += 1

    known = {c['code'] for c in api('GET', '/customers')}
    for i, name in enumerate(customers, 1):
        ensure('/customers', known, {'code': f'bulk-c{i}', 'name': name, 'status': 'ACTIVE'}, '客户')
    codes = [{x['code'] for x in api('GET', p)} for p in ('/projects', '/sites', '/assets')]
    places = []
    for i, (project, sites) in enumerate(projects, 1):
        ensure('/projects', codes[0], {'code': f'bulk-p{i}', 'name': project, 'status': 'ACTIVE',
                                       'customerCode': f'bulk-c{min(i, len(customers))}' if customers else None}, '项目')
        for j, site in enumerate(sites, 1):
            code_ = f'bulk-p{i}-s{j}'
            ensure('/sites', codes[1], {'code': code_, 'name': site, 'projectCode': f'bulk-p{i}', 'timezone': 'Asia/Shanghai', 'status': 'ACTIVE'}, '站点')
            for k, area in enumerate(('一区', '二区'), 1):
                asset = f'{code_}-a{k}'
                ensure('/assets', codes[2], {'code': asset, 'name': f'{site}{area}', 'siteCode': code_, 'parentCode': None,
                                             'type': '区域', 'status': 'ACTIVE'}, '资产')
                places.append((code_, asset, f'{site}{area}'))

    existing = {p['name']: p for p in api.pages('/products')}
    created, shown = [], []
    for name, size in products:
        prefix, model = PRODUCTS[name]
        if name not in existing:
            if model is None:
                print(f'  没有产品「{name}」，跳过')
                continue
            existing[name] = api('POST', '/products', {'name': name, 'description': f'{name}（演示数据）'})
            api('PUT', f'/products/{existing[name]["productKey"]}/thing-model', {'properties': model})
            counts['产品'] += 1
        key = existing[name]['productKey']
        model = api('GET', f'/products/{key}/properties')
        have = {d['deviceKey']: d for d in api.pages(f'/devices?productKey={key}')}
        rows, short = [], code.split('-')[0]
        for n in range(1, size + 1):
            site, asset, place = places[(n - 1) % len(places)]
            device_key = f'{short}-{prefix}-{n:03d}'
            if device_key in have and have[device_key]['lastReportAt'] is None:
                # 上次运行中途停下、还没补传的：重置密钥后继续
                created.append((key, name, model, device_key, api('POST', f'/devices/{device_key}/reset-secret')['deviceSecret']))
            if device_key not in have:
                rows.append([f'{place} {name.split("（")[0]} {(n - 1) // len(places) + 1:02d} 号', site, asset, device_key])
        if rows:
            result = api.import_devices(key, rows)
            created += [(key, name, model, d['deviceKey'], d['deviceSecret']) for d in result['devices']]
            counts['设备'] += len(rows)
        shown.append((key, model, [f'{short}-{prefix}-{n:03d}' for n in range(1, size + 1)]))

    if '备用表计（待安装）' not in existing:
        spare = api('POST', '/products', {'name': '备用表计（待安装）', 'description': '已登记、还没有安装接入的设备（演示「从未上报」）'})
        api.import_devices(spare['productKey'], [[f'{places[i % len(places)][2]} 备用表计 {i + 1:02d} 号', places[i % len(places)][0], '',
                                                  f'{code.split("-")[0]}-spare-{i + 1:03d}'] for i in range(6)])
        counts['产品'] += 1
        counts['设备'] += 6

    if TANK not in existing:
        existing[TANK] = api('POST', '/products', {'name': TANK, 'description': '演示数据：报过一次后失联，用来看持续告警（不参加模拟）'})
        api('PUT', f'/products/{existing[TANK]["productKey"]}/thing-model', {'properties': TANK_MODEL})
        counts['产品'] += 1
    tank_key = existing[TANK]['productKey']
    rules = {r['name'] for r in api.pages('/alarm-rules')}
    for rule in ({'name': '消防水箱水位过低', 'type': 'THRESHOLD', 'severity': 'CRITICAL', 'params': {
            'property': 'fireTankLevel', 'op': 'LT', 'value': 30, 'durationMinutes': 0, 'recoverMinutes': 0}},
                 {'name': '消防水箱监测失联', 'type': 'OFFLINE', 'severity': 'MAJOR', 'params': {'offlineMinutes': 5}}):
        ensure('/alarm-rules', rules, {**rule, 'productKey': tank_key, 'description': '演示数据', 'extraEmails': []}, '告警规则', 'name')
    tanks = {d['deviceKey']: d for d in api.pages(f'/devices?productKey={tank_key}')}
    rows = []
    for n in range(1, len(TANK_LEVELS) + 1):
        site, asset, place = places[(n - 1) % len(places)]
        device_key = f'{code.split("-")[0]}-tank-{n:03d}'
        if device_key not in tanks:
            rows.append([f'{place} 消防水箱', site, asset, device_key])
        elif tanks[device_key]['lastReportAt'] is None:
            stuck.append((tank_key, device_key, api('POST', f'/devices/{device_key}/reset-secret')['deviceSecret']))
    if rows:
        stuck += [(tank_key, d['deviceKey'], d['deviceSecret']) for d in api.import_devices(tank_key, rows)['devices']]
        counts['设备'] += len(rows)
    for (key, _, _), (name, _) in zip(shown, products):
        title, identifier, op, limit, severity, minutes = RULES[name]
        base = {'productKey': key, 'description': '演示数据', 'extraEmails': []}
        for rule in ({**base, 'name': title, 'type': 'THRESHOLD', 'severity': severity, 'params': {
                'property': identifier, 'op': op, 'value': limit, 'durationMinutes': minutes, 'recoverMinutes': 0}},
                     {**base, 'name': f'{name}离线超过 30 分钟', 'type': 'OFFLINE', 'severity': 'MINOR', 'params': {'offlineMinutes': 30}}):
            ensure('/alarm-rules', rules, rule, '告警规则', 'name')

    boards = {d['name'] for d in api.pages('/dashboards')}
    ensure('/dashboards', boards, {'name': '设备运行看板', 'description': '演示数据：近 7 天运行情况', 'scope': {'type': 'TENANT'}, 'layout': layout(shown)}, '看板', 'name')
    reports = {r['name'] for r in api.pages('/report-schedules')}
    for title, kind, frequency, weekday in (('设备状态日报', 'DEVICE_STATUS', 'DAILY', None), ('告警周报', 'ALARM_SUMMARY', 'WEEKLY', 1)):
        ensure('/report-schedules', reports, {'name': title, 'type': kind, 'params': {}, 'scope': {'type': 'TENANT'}, 'frequency': frequency, 'weekday': weekday,
                                              'sendTime': '08:00', 'timezone': 'Asia/Shanghai', 'recipients': [],
                                              'extraEmails': [f'{code}-report@demo.conduit.local'], 'enabled': True}, '报表计划', 'name')
    users = {u['username'] for u in api.pages('/users')}
    for i, person in enumerate(people, 1):
        ensure('/users', users, {'username': f'{code.replace("-", "_")}_{i}', 'displayName': person,
                                 'role': 'TENANT_ADMIN' if i == 1 else 'TENANT_VIEWER', 'password': 'A1' + secrets.token_urlsafe(24)}, '成员', 'username')
    return created


def backfill(devices, host, port, days):
    """按时间顺序给新设备补传历史：每小时一条，个别设备有几段越限（触发演示规则），返回条数。"""
    now = int(time.time() * 1000)
    first = now // HOUR - days * 24
    hours = range(first, now // HOUR)
    clients, episodes, off = [], collections.defaultdict(dict), {}
    for n, (key, name, model, device, secret) in enumerate(devices):
        clients.append(Mqtt(host, port, device, secret))
        rnd = random.Random(device)
        for _ in range(rnd.choice((0, 0, 0, 1, 1, 2))):
            start = rnd.randrange(first, now // HOUR - 4)
            for h in range(start, start + rnd.choice((2, 2, 3))):
                episodes[n][h] = True
        gap = rnd.randrange(first, now // HOUR) if rnd.random() < 0.15 else None   # 个别设备有一段没有数据
        off[n] = range(gap, gap + 5) if gap else range(0)
    sent = 0
    for done, hour in enumerate(hours, 1):
        batch = []
        for n, (key, name, model, device, _) in enumerate(devices):
            if hour in off[n]:
                continue
            params = {}
            for p in model:
                v = value(p, n, hour, device)
                if v is not None:
                    params[p['identifier']] = round(v, p['decimals'] or 0) if isinstance(v, float) else v
            if hour in episodes[n]:
                _, identifier, op, limit, _, _ = RULES[name]
                over = abs(limit) * random.Random(f'{device}{hour}').uniform(0.01, 0.04)
                params[identifier] = round(limit + over if op == 'GT' else limit - over, 3)
            ts = hour * HOUR + n % 500 * 1000
            clients[n].publish(f'conduit/{key}/{device}/up/property', {'id': f'{device}-{hour}', 'ts': ts, 'params': params})
            batch.append(n)
        for n in batch:
            clients[n].confirmed()
        sent += len(batch)
        if done % 24 == 0:
            print(f'  已补传 {done // 24}/{days} 天，{sent} 条', flush=True)
    for c in clients:
        c.close()
    return sent


def lose(stuck, host, port):
    """让消防水箱各报一次数据后断开：水位低的开出紧急告警，之后都因失联告警。"""
    clients = [(Mqtt(host, port, device, secret), key, device) for key, device, secret in stuck]
    for client, key, device in clients:
        client.publish(f'conduit/{key}/{device}/up/property', {'id': f'{device}-1', 'ts': int(time.time() * 1000), 'params': {
            'fireTankLevel': TANK_LEVELS[int(device[-3:]) - 1], 'fireTankTemp': 11.5}})
        client.confirmed()
    time.sleep(5)
    for client, _, _ in clients:
        client.close()


def handle_alarms(api):
    """处理一部分已恢复的告警：约六成确认、其中一成附带评论，留下的显示为待确认。返回确认条数。"""
    items = api.pages('/alarms?state=UNACKED')
    # 只处理本脚本的规则开出的，不动其他告警
    titles = {r[0] for r in RULES.values()}
    ids = [a['id'] for a in items if a['ruleName'] in titles and a.get('recoveredAt') and a['id'] % 5 < 3]
    for i in range(0, len(ids), 100):
        api('POST', '/alarms/ack', {'ids': ids[i:i + 100], 'note': '已现场检查，恢复正常'})
    for alarm in ids[::10]:
        api('POST', f'/alarms/{alarm}/comments', {'text': '已联系现场复核，列入下次巡检。'})
    return len(ids)


def main():
    parser = argparse.ArgumentParser(description='多租户演示数据')
    parser.add_argument('--base-url', required=True)
    parser.add_argument('--username', required=True, help='平台管理员')
    parser.add_argument('--mqtt-host', required=True)
    parser.add_argument('--mqtt-port', type=int, default=1883)
    parser.add_argument('--days', type=int, default=7, choices=range(1, 15))
    args = parser.parse_args()
    password = os.environ.get('CONDUIT_DEMO_PASSWORD')
    if not password:
        sys.exit('请先设置环境变量 CONDUIT_DEMO_PASSWORD')
    base = args.base_url.rstrip('/')

    def platform():
        return Api(base, Api(base)('POST', '/auth/login', {'username': args.username, 'password': password})['accessToken'])

    # 进入租户后会话属于那个租户，每个租户单独登录一次
    def enter(code):
        return Api(base, platform()('POST', f'/platform/tenants/{code}/enter')['accessToken'])

    known = {t['code'] for t in platform().pages('/platform/tenants')}
    created, seeded, stuck = [], [], []
    for code, spec in TENANTS.items():
        counts = collections.Counter()
        if code not in known:
            if spec[0] is None:
                print(f'{code}：没有这个租户，跳过')
                continue
            platform()('POST', '/platform/tenants', {'code': code, 'name': spec[0], 'admin': {
                'username': code.replace('-', '_') + '_admin', 'displayName': '管理员', 'password': 'A1' + secrets.token_urlsafe(24)}})
            counts['租户'] += 1
        new = seed(enter(code), code, spec, counts, stuck)
        created += new
        seeded.append(code)
        print(f'{code}：' + ('，'.join(f'新建{k} {v}' for k, v in counts.items()) or '都已存在'), flush=True)
    if created or stuck:
        time.sleep(12)   # 规则最长约 10 秒后生效
    if stuck:
        lose(stuck, args.mqtt_host, args.mqtt_port)
        print(f'{len(stuck)} 台消防水箱已上报并失联，约 5 分钟后出现失联告警', flush=True)
    if created:
        print(f'给 {len(created)} 台新设备补传近 {args.days} 天历史……', flush=True)
        print(f'补传完成，共 {backfill(created, args.mqtt_host, args.mqtt_port, args.days)} 条', flush=True)
        time.sleep(20)
        print('已确认告警：' + '，'.join(f'{c} {handle_alarms(enter(c))}' for c in seeded))
        print('请重启模拟器，让新设备开始实时上报。')


if __name__ == '__main__':
    main()
