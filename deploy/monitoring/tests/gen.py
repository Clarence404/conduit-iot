"""生成 promtool 规则测试：每条规则一组「应触发」与一组「不应触发」，只比较触发的标签，说明文字由 check.py 检查。
用法：python3 gen.py 输出目录 目录下的规则文件...
"""
import json, sys

OUT, RULES = sys.argv[1], sys.argv[2:]
UP = {'conduit-server': 1, 'conduit-transport': 2, 'emqx': 1, 'influxdb': 1, 'redis': 1}


def up(**override):
    """正常的一套环境；override 用 job 名（下划线代替连字符）改某个 job 各份的取值。"""
    s = {}
    for job, n in UP.items():
        vals = override.get(job.replace('-', '_'), ['1+0x60'] * n)
        for i, v in enumerate(vals):
            s[f'up{{job="{job}",instance="{job}-{i}"}}'] = v if job != 'redis' else '1+0x60'
            if job == 'redis':
                s[f'redis_up{{job="redis",instance="{job}-{i}"}}'] = v
    return s


STREAMS = {f'conduit_pipeline_lag{{instance="s",stream="conduit:stream:up:e1:{i}"}}': '0+0x300' for i in range(16)}
OLD = {f'conduit_pipeline_lag{{instance="s",stream="conduit:stream:up:e2:{i}"}}': '0+0x300' for i in range(32)}


def lag(v):
    return {f'redis_stream_group_lag{{group="conduit-server",stream="conduit:stream:up:e1:{i}"}}': f'{v}+0x60' for i in range(16)}


def fs(avail, ro=0, fstype='xfs'):
    l = f'{{instance="a",mountpoint="/",fstype="{fstype}"}}'
    return {'node_filesystem_avail_bytes' + l: f'{avail}+0x60', 'node_filesystem_size_bytes' + l: '100+0x60', 'node_filesystem_readonly' + l: f'{ro}+0x60'}


CRIT, WARN = 'critical', 'warning'
# (规则, 说明, 数据, 判断时刻, 触发的标签列表)
CASES = [
    ('HostDown', '抓不到 2 分钟', {'up{job="node",instance="a"}': '0+0x60'}, '3m', [dict(job='node', instance='a')]),
    ('HostDown', '其他机器也算', {'up{job="node-extra",instance="b"}': '0+0x60'}, '3m', [dict(job='node-extra', instance='b')]),
    ('HostDown', '只断 1 分钟', {'up{job="node",instance="a"}': '1 0 0 0 0 1+0x60'}, '3m', []),
    ('ServiceDown', '唯一的 server 停了', up(conduit_server=['0+0x60']), '4m', [dict(job='conduit-server')]),
    ('ServiceDown', '两个 transport 都停了', up(conduit_transport=['0+0x60'] * 2), '4m', [dict(job='conduit-transport')]),
    ('ServiceDown', 'Redis 不应答', up(redis=['0+0x60']), '4m', [dict(job='redis')]),
    ('ServiceDown', '只停一个 transport', up(conduit_transport=['0+0x60', '1+0x60']), '4m', []),
    ('ServiceDown', '一切正常', up(), '15m', []),
    ('ServiceDown', '升级重启一分半', up(conduit_server=['1 1 1 1 0 0 0 0 0 0 1+0x60']), '4m', []),
    ('DatabaseUnavailable', '连接数归零', {'hikaricp_connections{job="conduit-server",instance="s"}': '0+0x60'}, '3m', [{}]),
    ('DatabaseUnavailable', '持续取不到连接', {'hikaricp_connections{job="conduit-server",instance="s"}': '10+0x60', 'hikaricp_connections_timeout_total{job="conduit-server",instance="s"}': '0+3x60'}, '5m', [{}]),
    ('DatabaseUnavailable', '正常', {'hikaricp_connections{job="conduit-server",instance="s"}': '10+0x60', 'hikaricp_connections_timeout_total{job="conduit-server",instance="s"}': '7+0x60'}, '5m', []),
    ('ReplicaMissing', '少一个 transport', up(conduit_transport=['0+0x60', '1+0x60']), '7m', [dict(job='conduit-transport')]),
    ('ReplicaMissing', '全停归另一条管', up(conduit_transport=['0+0x60'] * 2), '7m', []),
    ('ReplicaMissing', '一切正常', {**up(), 'emqx_cluster_nodes_stopped{job="emqx",instance="e"}': '0+0x60', 'redis_connected_slaves{job="redis",instance="r"}': '0+0x60'}, '10m', []),
    ('ReplicaMissing', 'EMQX 集群少一个节点', {**up(), 'emqx_cluster_nodes_stopped{job="emqx",instance="e"}': '1+0x60'}, '7m', [dict(job='emqx')]),
    ('IngestStalled', '在收但没入库', {'emqx_messages_received{job="emqx"}': '0+100x120', 'conduit_pipeline_processed_total{type="property"}': '500+0x120'}, '12m', [{}]),
    ('IngestStalled', '正常入库', {'emqx_messages_received{job="emqx"}': '0+100x120', 'conduit_pipeline_processed_total{type="property"}': '0+100x120'}, '12m', []),
    ('IngestStalled', '没有设备上报', {'emqx_messages_received{job="emqx"}': '500+0x120', 'conduit_pipeline_processed_total{type="property"}': '500+0x120'}, '12m', []),
    ('BacklogHigh', '合计 16 万', lag(10000), '7m', [{}]),
    ('BacklogHigh', '合计 8 万', lag(5000), '7m', []),
    ('BacklogNearLimit', '有一条流过半', {**lag(100), 'redis_stream_group_lag{group="conduit-server",stream="conduit:stream:up:e1:3"}': '32000+0x60'}, '3m', [{}]),
    ('BacklogNearLimit', '都没过半', lag(30000), '3m', []),
    ('RulesNotProcessing', '16 条流只处理 8 条（2026-12-25 实况）', {**STREAMS, 'conduit_rules_runtime_streams_held{instance="s"}': '8+0x60'}, '5m', [{}]),
    ('RulesNotProcessing', '两个 server 各一半', {**STREAMS, 'conduit_rules_runtime_streams_held{instance="s"}': '8+0x60', 'conduit_rules_runtime_streams_held{instance="t"}': '8+0x60'}, '5m', []),
    ('RulesNotProcessing', '扩容后旧流还留着', {**STREAMS, **OLD, 'conduit_rules_runtime_streams_held{instance="s"}': '32+0x60'}, '5m', []),
    ('RulesNotProcessing', '没有开启规则引擎', STREAMS, '5m', []),
    ('RulesLagging', '落后过半', {'conduit_rules_runtime_lag_ratio{stream="a"}': '0.6+0x60'}, '2m', [{}]),
    ('RulesLagging', '略有落后', {'conduit_rules_runtime_lag_ratio{stream="a"}': '0.2+0x60'}, '2m', []),
    ('MessagesDropped', '在丢', {'conduit_transport_session_mqueue_dropped{client="a"}': '0+5x60'}, '3m', [{}]),
    ('MessagesDropped', '以前丢过', {'conduit_transport_session_mqueue_dropped{client="a"}': '500+0x60'}, '3m', []),
    ('DeadLettersHigh', '10 分钟 4000 条', {'conduit_pipeline_dead_total{reason="X"}': '0+100x120'}, '11m', [{}]),
    ('DeadLettersHigh', '10 分钟 400 条', {'conduit_pipeline_dead_total{reason="X"}': '0+10x120'}, '11m', []),
    ('RollupStale', '一直没算好', {'conduit_rollup_pending_days{instance="s"}': '2+0x3000'}, '12h5m', [{}]),
    ('RollupStale', '刚结束的一天正在算', {'conduit_rollup_pending_days{instance="s"}': '0x2000 1x20 0x900'}, '10h', []),
    ('PushAbnormal', '推送异常半小时', {'conduit_push_abnormal{instance="s"}': '1+0x200', 'conduit_forward_abnormal{instance="s"}': '0+0x200'}, '32m', [dict(kind='push')]),
    ('PushAbnormal', '异常 20 分钟', {'conduit_forward_abnormal{instance="s"}': '1+0x200'}, '20m', []),
    ('BackupFailed', '历史备份失败', {'conduit_backup_last_run_ok{kind="history"}': '0+0x60', 'conduit_backup_last_run_ok{kind="db"}': '1+0x60'}, '3m', [dict(kind='history')]),
    ('BackupStale', '数据库 3 小时没备份', {'conduit_backup_last_success_timestamp_seconds{kind="db"}': '0+0x900', 'conduit_backup_last_success_timestamp_seconds{kind="history"}': '0+0x900'}, '3h10m', [dict(kind='db')]),
    ('BackupStale', '2 小时前备过', {'conduit_backup_last_success_timestamp_seconds{kind="db"}': '0+0x900'}, '2h', []),
    ('BackupMissing', '从来没有备份', {}, '3h5m', [dict(job='backup')]),
    ('BackupMissing', '有备份', {'conduit_backup_last_success_timestamp_seconds{kind="db"}': '0+0x900'}, '3h5m', []),
    ('CertificateExpiring', '还有 13 天', {'conduit_tls_certificate_expires{endpoint="web:443",instance="s"}': f'{13 * 86400}+0x80'}, '12m', [dict(endpoint='web:443')]),
    ('CertificateExpiring', '还有 20 天', {'conduit_tls_certificate_expires{endpoint="web:443",instance="s"}': f'{20 * 86400}+0x80'}, '12m', []),
    ('DiskLow', '剩 14 %', fs(14), '12m', [dict(instance='a', mountpoint='/', fstype='xfs')]),
    ('DiskLow', '剩 18 %', fs(18), '12m', []),
    ('DiskLow', '只读盘不算', fs(0, ro=1), '12m', []),
    ('DiskLow', '内存盘不算', fs(1, fstype='tmpfs'), '12m', []),
    ('DiskCritical', '剩 4 %', fs(4), '3m', [dict(instance='a', mountpoint='/', fstype='xfs')]),
    ('DiskCritical', '剩 14 %', fs(14), '12m', []),
    ('MemoryLow', '剩 3 %', {'node_memory_MemAvailable_bytes{instance="a"}': '3+0x60', 'node_memory_MemTotal_bytes{instance="a"}': '100+0x60'}, '12m', [dict(instance='a')]),
    ('MemoryLow', '剩 20 %', {'node_memory_MemAvailable_bytes{instance="a"}': '20+0x60', 'node_memory_MemTotal_bytes{instance="a"}': '100+0x60'}, '12m', []),
    ('Watchdog', '一直触发', {}, '1m', [{}]),
]
SEV = {'ReplicaMissing': WARN, 'BacklogHigh': WARN, 'DeadLettersHigh': WARN, 'PushAbnormal': WARN, 'RollupStale': WARN, 'DiskLow': WARN, 'CertificateExpiring': WARN, 'MemoryLow': WARN, 'Watchdog': 'none'}

tests = []
for rule, name, series, at, want in CASES:
    # promtool 会连说明文字一起比较，因此用 ALERTS 序列判断是否触发
    tests.append({'name': f'{rule}：{name}', 'interval': '15s',
                  'input_series': [{'series': k, 'values': v} for k, v in series.items()],
                  'promql_expr_test': [{'expr': f'ALERTS{{alertname="{rule}",alertstate="firing"}}', 'eval_time': at,
                                        'exp_samples': [{'labels': 'ALERTS{' + ','.join(f'{k}="{v}"' for k, v in {**w, 'alertname': rule, 'alertstate': 'firing', 'severity': SEV.get(rule, CRIT)}.items()) + '}', 'value': 1} for w in want]}]})
with open(OUT, 'w', encoding='utf-8') as f:
    json.dump({'rule_files': RULES, 'evaluation_interval': '15s', 'tests': tests}, f, ensure_ascii=False)
json.dump(sorted({c[0] for c in CASES}), sys.stdout)
