"""试验：边写边复制 InfluxDB 数据目录，恢复到新实例后，备份开始前已确认的点是否一条不少。
用苛刻参数放大竞争：WAL 每 100ms 一个文件、每 10 个做一次快照、快照后只留 1 个 WAL。
用法（Linux + Docker，需 root）：python3 influx_backup_check.py 5 harsh。official 为官方文档的顺序（预期会缺），walfirst 为
deploy/backup/backup.sh 采用的顺序（必须一条不缺）。升级 InfluxDB 后重跑；只用自己建的两个临时容器与临时目录。"""
import json, os, random, shutil, subprocess, sys, tempfile, threading, time, urllib.request, urllib.parse
IMG = 'influxdb:3.12.0-core'
ROOT = tempfile.mkdtemp(prefix='influx-backup-check-')
ORDERS = {'official': ['snapshots', 'dbs', 'wal', 'catalog'], 'walfirst': ['wal', 'snapshots', 'dbs', 'catalog']}
def sh(*a, **k): return subprocess.run(a, check=k.pop('check', True), capture_output=True, text=True)
def start(name, d, port, harsh):
    sh('docker', 'rm', '-f', name, check=False)
    os.makedirs(d, exist_ok=True); sh('chown', '-R', '1500:1500', d)
    opts = ['--wal-flush-interval', '100ms', '--wal-files-per-snapshot', '10', '--snapshotted-wal-files-to-keep', '1', '--gen1-duration', '1m'] if harsh else ['--gen1-duration', '1m']
    sh('docker', 'run', '-d', '--name', name, '-m', '1g', '--user', '0', '-p', f'127.0.0.1:{port}:8181', '-v', f'{d}:/data', IMG,
       'influxdb3', 'serve', '--node-id', 'node0', '--object-store', 'file', '--data-dir', '/data', '--without-auth', *opts)
    for _ in range(120):
        try:
            urllib.request.urlopen(f'http://127.0.0.1:{port}/health', timeout=2); return
        except Exception: time.sleep(.25)
    raise SystemExit('not up: ' + sh('docker', 'logs', '--tail', '20', name).stdout)
def sql(port, q):
    u = f'http://127.0.0.1:{port}/api/v3/query_sql?' + urllib.parse.urlencode({'db': 't', 'q': q, 'format': 'json'})
    return json.load(urllib.request.urlopen(u, timeout=60))
class Writer(threading.Thread):
    acked = 0; stop = False; errors = 0
    def run(self):
        i = 0
        while not self.stop:
            now = time.time_ns()
            col = f'c{i // 20000}'  # 不断出现新列，让目录（catalog）也在变
            body = '\n'.join(f'm,d=d{(i+k) % 50} i={i+k}i,{col}=1.5 {now + k}' for k in range(200))
            try:
                urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:28181/api/v3/write_lp?db=t&precision=nanosecond', body.encode()), timeout=20)
                i += 200; self.acked = i
            except Exception: self.errors += 1; time.sleep(.2)
def copy(src, dst, order, gap):
    os.makedirs(dst)
    for part in order:
        if os.path.isdir(f'{src}/{part}'):
            r = sh('cp', '-a', f'{src}/{part}', f'{dst}/{part}', check=False)
            if r.returncode: print('   cp', part, r.stderr.strip().splitlines()[0][:140])
        time.sleep(random.uniform(0, gap))
def main():
    rounds = int(sys.argv[1]); harsh = sys.argv[2] == 'harsh'
    start('spike-src', ROOT + '/src', 28181, harsh)
    w = Writer(daemon=True); w.start(); time.sleep(15)
    for r in range(rounds):
        for name, order in ORDERS.items():
            before = w.acked; t0 = time.time()
            d = f'{ROOT}/dst'; shutil.rmtree(d, ignore_errors=True)
            copy(ROOT + '/src/node0', d + '/node0', order, 2 if harsh else 1)
            took = time.time() - t0
            start('spike-dst', d, 28182, False)
            try:
                got = sql(28182, f'select count(distinct i) n, count(*) c, max(i) mx from m where i < {before}')[0]
                body = b'm,d=new i=-1i 1'
                urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:28182/api/v3/write_lp?db=t&precision=nanosecond', body), timeout=20)
                wr = '可写'
            except Exception as e: got = {'n': 0, 'err': str(e)[:150]}; wr = '?'
            print(f'{r+1} {name:8} 应有 {before} 实有 {got.get("n")} 缺 {before - got.get("n", 0)} {wr} 复制 {took:.1f}s {got.get("err", "")}', flush=True)
        time.sleep(1)
    w.stop = True; w.join(); print('写入错误', w.errors)
    sh('docker', 'rm', '-f', 'spike-src', 'spike-dst')
    shutil.rmtree(ROOT, ignore_errors=True)
main()
