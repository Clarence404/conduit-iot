# 设备接入指南

本文面向设备厂商与现场集成人员，说明一台设备从开通、连接、可靠数据上报到接收平台指令的完整流程，以及对接时需要遵守的约定，覆盖：数据上报、平台指令、设备影子、批量导入、在线轮换密钥与退役、OTA 固件升级、网关与子设备。第三方业务系统经 REST 接口接入见「系统接入」（[API 密钥接入说明](open-api.md)）。

文中 `<平台地址>` 指平台的访问地址（由平台管理员提供）。通过管理接口创建或移动设备时，操作者必须具备目标站点内的 `device.manage` 权限；建议显式传 `siteCode`（可选 `assetCode`），未传站点时只有操作者在默认站点有权限才能成功。设备最新值、历史、密钥重置和指令下发 / 查询都会先校验设备是否在操作者的数据范围内，无权时返回 404。MQTT 鉴权和设备上报按设备自己的身份处理，与登录用户的数据范围无关。

## 1. 整体流程

设备接入分两段：先开通和鉴权，之后才能上报数据。

1. 管理员在平台（界面或接口）新建设备，得到 deviceKey 与一次性显示的设备密钥。
2. 设备向平台的 MQTT 接入点发起 CONNECT：clientId = 用户名 = deviceKey，密码 = 设备密钥。
3. 平台比对密钥，允许或拒绝连接；设备收到 CONNACK。

连接成功后，每条数据按下面的链路流转。MQTT 的 PUBACK 只确认接入点（broker）收到消息；设备必须保留本地副本，直到收到平台业务回执。该回执在平台把消息持久写入内部消息队列后发出，表示“平台已持久接收”，不表示测点已经通过校验或写入时序库。

![端到端可靠上报链路](../../images/reliable-uplink.svg)

设备上下线不需要设备自己上报：平台根据 MQTT 连接、断开事件自动更新在线状态。

平台指令走反方向：平台经 MQTT 把指令发给设备，设备的执行回执再经上行 topic 回到平台，见第 6 节。设备影子（期望属性）也走这条下行链路，设备离线时平台保存期望值、上线后补发，见第 7 节。在线轮换密钥同样经下行链路把加密的新密钥发给设备，见第 8 节。OTA 固件升级经下行链路发升级通知，设备再经 HTTP 从平台的 web 入口下载固件，见第 9 节。不能自己连 MQTT 的设备可以挂在网关下，由网关批量代报、转发指令与影子，见第 10 节。只需要上报数据、不方便保持连接的设备可以用 HTTP 或 CoAP，见 4.4、4.5。

## 2. 准备：产品和设备

设备必须挂在某个产品下。可以在 Web 界面操作（「产品」页新建产品，「设备」页新建设备），也可以直接调用 REST 接口：

```bash
API=http://<平台地址>   # 平台 Web 地址；第三方系统也可用 API 密钥代替登录令牌，见「系统接入」

TOKEN=$(curl -s -X POST "$API/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d '{"username":"<管理员用户名>","password":"<管理员密码>"}' | jq -r .accessToken)

# 新建产品，记下返回的 productKey（可选 "codec":"flat-json"，缺省为 standard-json）
curl -s -X POST "$API/api/v1/products" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"name":"三相电表"}'

# 新建设备，记下返回的 device.deviceKey 和 deviceSecret
curl -s -X POST "$API/api/v1/devices" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"productKey":"<productKey>","name":"1 号表"}'
```

> deviceSecret 只在新建、导入或重置密钥时返回一次，平台只保存它的哈希。丢失后只能在设备详情「凭据」标签点「重置密钥」，重置后旧密钥立即失效；不派人到现场换密钥用在线轮换（第 8 节）。

**批量导入**：「设备」页「批量导入」上传 CSV（UTF-8，可带 BOM；≤ 1 MiB、1～1000 行），先校验预览、再整批创建（有任一行错误则一台都不建），成功后浏览器自动下载 `设备密钥-<产品名>-<时间>.csv`（明文密钥只出现这一次）。也可直接调用接口：

```bash
# 预览（dryRun 缺省 true，不创建）；提交时加 -F dryRun=false，响应 201 带每台设备的 deviceSecret
curl -s -X POST "$API/api/v1/device-imports" -H "Authorization: Bearer $TOKEN"   -F productKey=<productKey> -F file=@devices.csv
```

CSV 第一行为表头（不区分大小写）：`name`（必填，≤ 128 字符）、`siteCode`（空 = 默认站点）、`assetCode`（可空，须属于该站点）、`deviceKey`（空 = 平台生成）、`gatewayKey`（可空，填网关的 deviceKey 即导入时绑定为该网关的子设备，见 10.1）。出现未声明的列整个文件被拒（`UNKNOWN_COLUMN`），行错误带文件行号（表头为第 1 行）与列名。「批量导入」对话框可下载带示例的模板。

**接口错误响应**：上面这些 HTTP 接口（以及 OTA 固件下载的 404）出错时返回 `application/problem+json;charset=UTF-8`，**每个错误都带稳定的 `code`**（如 `DEVICE_KEY_CONFLICT`、`IMPORT_INVALID`、`INVALID_REQUEST`），程序按 `code` 判断；`detail` 是给人看的说明，语言随请求头 `Accept-Language`（首选为英文时英文，其余与不带该头时中文），可能调整。导入行错误的 `message` 同样随该请求头。完整说明见 [`open-api.md`](open-api.md) 第 8 节。

**自定义 deviceKey**（例如用出厂序列号）：4～32 位，字母或数字开头，只含字母、数字与 `_` `.` `-`，不能以 `conduit` 开头（不区分大小写，为平台内部连接保留），全平台唯一，且不能是已删除的退役设备用过的 Key（退役设备的 Key 永不复用）。

## 3. 连接参数

| 参数 | 取值 |
|---|---|
| 地址 | 平台地址（由平台管理员提供） |
| 端口 | 以平台管理员提供的为准。加密（TLS 1.2 及以上）缺省 8883，不加密缺省 1883；平台提供加密端口时应使用它，否则设备密钥在网络上是明文 |
| 协议 | MQTT 3.1.1 或 5 |
| clientId | deviceKey |
| 用户名 | deviceKey（必须与 clientId 相同） |
| 密码 | deviceSecret |
| 建议 keepalive | 60 秒 |

设备详情页的「连接参数」会显示同样的内容，可以直接照抄。用加密端口时，设备要信任签发平台证书的机构，并校验证书里的地址与自己填的一致。

设备被停用、退役、删除或重置密钥后，平台会立即断开它的连接，之后的连接被拒绝。

**权限**：设备只能向自己的上行 topic `conduit/+/{deviceKey}/up/#` 发布，只能订阅自己的下行 topic `conduit/+/{deviceKey}/down/#`。往别的设备 topic 发会被拒绝。

## 4. 上报格式

**Topic**：`conduit/{productKey}/{deviceKey}/up/property`，QoS 使用 1。

**Payload**（UTF-8 JSON）：

```json
{
  "id": "dev01-000123",
  "ts": 1760400000000,
  "params": { "Ua": 220.1, "Ia": 5.2, "EPimp": 12345.6, "mode": "auto", "alarm": false }
}
```

| 字段 | 规则 |
|---|---|
| `id` | 可选字符串，1～128 个字符；同一设备内唯一。带上即启用可靠上报，建议使用“设备标识 + 单调序号” |
| `ts` | 采样时间，**毫秒**时间戳。可靠上报时必填，且重发必须保持不变；普通上报可省略。必须在 `[当前时间 − 30 天, 当前时间 + 5 分钟]` 之内 |
| `params` | 非空对象，值只能是数字、字符串、布尔，不能是 null、数组或嵌套对象 |
| 测点名 | 不能为空，不能以 `__` 开头（平台保留） |
| 数字 | 产品没有物模型时一律按浮点数存储（`220` 与 `220.0` 等价）；有物模型时按属性类型存储，见第 5 节 |
| 类型一致 | 同一测点一旦以数字写入，之后就不能再报字符串，反之亦然 |

同一设备、同一 `ts` 重复上报会覆盖为同样的值，因此设备重发是安全的。补传的旧数据会写入历史，但不会覆盖页面上的最新值。

### 4.1 扁平 JSON

产品的解码器选「扁平 JSON」（`flat-json`）时，测点直接放在顶层：

```json
{ "id": "可选", "ts": 1760400000000, "Ua": 220.1, "Ia": 5.2 }
```

顶层 `ts` 和 `id` 的规则与标准 JSON 相同，其余键都是测点，至少要有一个。解码器在「产品详情 → 基本信息」中选择，修改后立即生效。

### 4.2 平台业务回执

可靠上报设备连接后应订阅 `conduit/{productKey}/{deviceKey}/down/ack`。平台对每条带有效 `id` 的属性上报发送一条 QoS 0 回执：

```json
{ "id": "dev01-000123", "ts": 1760400000123 }
```

其中 `ts` 是平台接收上行的时间。设备按 `id` 删除本地待确认副本；超时未收到时，必须使用完全相同的 `id`、`ts` 和测点值重发。QoS 0 回执可能丢失，这是正常情况，重发会由同设备同时间戳的存储幂等性吸收。

设备侧待确认队列必须持久化到本地存储，并设置容量上限；队列满时应暂停采集新上报，不能删除最旧消息。

### 4.3 断网恢复后的重连与补传

站点停电或断网恢复时，往往成千上万台设备同时重连、同时补传积压，形成洪峰。实测：2.5 万台设备断网 5 分钟后同时恢复、每台每秒补 5 条时，平台没有丢数，但洪峰期间 PUBACK 时延 p99 升到约 1.7 秒，接入层出现过载告警。为此设备须遵守：

- **重连加随机延迟**：网络恢复后先等待 0～60 秒内的随机时长再连接；连接失败按指数退避重试（如 2、4、8… 秒，上限 5 分钟），同样加随机抖动。
- **控制补传节奏**：积压按时间顺序补传，每台每秒不超过 1 条；补传与新采集的数据共用同一个待确认队列，新数据排在积压之后。
- **积压使用可靠上报**：补传的每条报文都带 `id`，并保持原始 `ts` 不变，收到业务回执才删除本地副本。洪峰中平台第一次没收下的报文，设备会因为收不到回执而重发；不带 `id` 的报文在过载时可能静默丢失。
- **不要以 PUBACK 判断补传完成**：PUBACK 只说明接入点收到了报文，以业务回执为准。

### 4.4 用 HTTP 上报

不方便保持 MQTT 连接的设备、采集器或已有系统，可以用 HTTP 请求上报。数据进来之后的处理与 MQTT 完全相同。**只能上报，不能接收指令、影子、新密钥与固件升级**；需要这些功能的设备请用 MQTT。

```bash
curl -u '<deviceKey>:<设备密钥>' "$API/api/v1/device-data" \
  -H 'Content-Type: application/json' \
  -d '{"id":"a-1001","ts":1760400000000,"params":{"temp":23.5,"humidity":61}}'
```

| 请求 | 正文 |
|---|---|
| `POST /api/v1/device-data` | 一条上报（格式同本节开头，或产品选用的扁平 JSON），或由它们组成的数组，最多 200 条 |
| `POST /api/v1/device-data/sub-devices` | 网关代子设备上报，用网关自己的 Key 与密钥，正文同 10.4 的批量属性上报，最多 200 个条目 |

认证用 HTTP Basic：用户名是 deviceKey，密码是设备密钥。正文不超过 256 KB，可以加 `Content-Encoding: gzip`，解压后同样不超过 256 KB。

| 状态 | 含义 | 设备该怎么做 |
|---|---|---|
| 200 | 平台已持久接收（与 4.2 的业务回执同义）。`received` 为收下的条数，`rejected` 列出不能用的条目（从 0 数起的序号与原因） | 删除本地副本，`rejected` 里的重发也不会成功 |
| 400 | 整个正文不能用 | 不要重发，修正格式 |
| 401 | Key 或密钥不对，或设备已停用、退役 | 停止上报，检查配置 |
| 413 | 正文太大 | 拆小再发 |
| 429 | 发得太快：同一台设备每秒超过 10 个请求就可能被拒 | 按 `Retry-After` 等待后再发 |
| 503 或超时 | 平台暂时收不了 | 按 `Retry-After` 等待后原样重发 |

- 没有收到 200 就保留本地副本，下次与新数据合成一个数组一起发；重发时 `ts` 不变，同一时刻的数据只留一份。
- 每条都要带设备自己的 `ts`；补传时尤其重要，不带就会按平台收到的时间记。
- 测点未定义、类型不符等内容问题仍回复 200，不合格的测点记为异常数据，与 MQTT 相同。
- 在线状态按「多久没有上报」判断：超过产品设置的「离线判断」时间（缺省 10 分钟，可设 1～1440 分钟）即离线，应大于上报间隔的 2 倍。同一台设备又用 MQTT 连上时，以连接为准。
- 设备密钥随每个请求发送，请使用 `https` 地址。重置密钥后，旧密钥最长约 1 分钟内仍可能被接受。

### 4.5 用 CoAP 上报

电池供电、经 NB-IoT 联网的设备常用 CoAP（基于 UDP，报文小）。规则与 4.4 的 HTTP 上报相同：**只能上报，不能接收指令**，每个请求都带设备 Key 与密钥，不用登录，设备睡醒后直接发。平台部署时要打开 CoAP；地址与端口见设备详情的「连接参数」。

```bash
coap-client -m post -t application/json \
  -e '{"ts":1760400000000,"params":{"temp":23.5,"humidity":61}}' \
  "coap://<平台地址>:5683/device-data?key=<deviceKey>&secret=<设备密钥>"
```

正文与 `POST /api/v1/device-data` 相同：一条，或最多 200 条的数组。超过一个报文的正文用标准的分块传输（Block1），总共不超过 256 KB。

| 回复 | 含义 | 设备该怎么做 |
|---|---|---|
| 2.04 | 平台已持久接收。平常没有正文；有几条不能用时，正文的 `rejected` 列出序号与原因 | 删除本地副本 |
| 4.00 | 整个正文不能用 | 不要重发，修正格式 |
| 4.01 | Key 或密钥不对，或设备已停用、退役 | 停止上报，检查配置 |
| 4.13 | 正文太大 | 拆小再发 |
| 4.29 | 发得太快：同一台设备每秒超过 10 个请求就可能被拒 | 按 `Max-Age` 等待后再发 |
| 5.03 或没有回复 | 平台暂时收不了，或报文丢了 | 过一会儿原样重发 |

- 用 CON（需要确认）报文，丢包时由 CoAP 库自动重传。每次上报换一个本地端口更稳妥：平台的某个实例停掉时，新端口会马上换到别的实例。
- 重发时 `ts` 不变，同一时刻的数据只留一份；离线判断与 4.4 相同。
- **加密**：平台打开加密接入后，用 `coaps://<平台地址>:5684`（DTLS 1.2，设备要信任平台的证书，不需要自己的证书）。不加密时密钥是明文。第一个握手包（ClientHello）不能拆成多个 UDP 包发，用 openssl 测试时加 `-mtu 1400`。

## 5. 物模型

在「产品详情 → 物模型」中为产品定义属性（测点），也可以导入/导出 JSON（导入格式与界面导出的文件相同）。每个产品最多 200 个属性。

| 类型 | 接受的值 | 存储 |
|---|---|---|
| 浮点数 `DOUBLE` | 有限数值 | float |
| 整数 `INT` | 整数（`220.0` 也算），在 long 范围内 | integer |
| 布尔 `BOOL` | `true` / `false` | boolean |
| 文本 `TEXT` | 字符串，最长 1024 | string |
| 枚举 `ENUM` | 已定义的整数枚举值 | integer |

- 产品**没有**任何属性时，不做校验，数值一律按浮点接收。
- 有物模型时逐测点校验：合格的测点照常入库；不合格的测点被剔除，并写一条 `FIELD_REJECTED` 死信记录，字段 `rejected` 列出每个被剔除的测点、原值（最多 64 个字符）和原因：`UNDEFINED`（未定义）、`TYPE_MISMATCH`（类型不符）、`OUT_OF_RANGE`（超出范围）、`TOO_LONG`（文本超长）、`ENUM_VALUE`（不是定义的枚举值）、`COMPUTED`（该测点由平台计算，不采用设备上报的值）。全部测点都被剔除时整条消息进死信。
- 数据类型定义后不可修改；已经以浮点数写入过的测点请保持「浮点数」，定义为整数/枚举会与历史数据类型冲突（`FIELD_TYPE_CONFLICT`）。平台所有产品的测点存在同一张时序表中，同名测点在不同产品中也应使用相同类型。
- 物模型里可以有「计算得出」的属性：平台用同一条上报里的其他测点按公式算出，设备不需要上报。公式用到的测点必须在同一条报文里，缺一个就没有结果。
- 修改物模型立即生效（多实例部署时最多延迟 60 秒）。

## 6. 接收平台指令

平台可以对**在线**设备调用产品物模型中定义的「服务」（在「产品详情 → 物模型 → 服务」中定义，最多 16 个输入参数，超时 5～60 秒）。设备离线或停用时平台直接拒绝下发，不排队。

### 6.1 订阅与下发格式

设备连接后订阅 `conduit/{productKey}/{deviceKey}/down/service`，QoS 1。平台以 QoS 1 发布，并带 MQTT 5 消息过期间隔（等于剩余有效期），使用持久会话（`cleanStart=false` / `clean_session=false`）的设备刚离线时，指令在 MQTT 会话里到期即丢弃，不会在设备很久之后上线时才送达；不保留会话的设备离线后不会收到任何指令。

```json
{ "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "service": "setValve", "params": { "open": false }, "ts": 1764000000000, "expiresAt": 1764000010000 }
```

| 字段 | 含义 |
|---|---|
| `id` | 指令 id，`c-` 加 26 位 ULID，全局唯一 |
| `service` | 服务标识 |
| `params` | 输入参数，平台已按服务定义校验过类型、必填、上下限、小数位和枚举 |
| `ts` | 平台下发时间（毫秒） |
| `expiresAt` | 过期时间（毫秒），等于 `ts` 加服务超时 |

设备必须遵守：

- **按 `id` 去重**：同一 `id` 可能收到不止一次（平台接入节点故障切换后会重发）。已执行过的 `id` 不再执行，直接重发上次的回执。`id` 与回执至少缓存 60 秒（最长超时），建议更长：设备时钟有偏差时，首次收到的时刻可能已晚于 `expiresAt`。
- **过期不执行**：收到时已过 `expiresAt` 的指令不执行，回执 `code = -1`。设备时钟偏差大时应先校时。

### 6.2 回执

执行后向 `conduit/{productKey}/{deviceKey}/up/reply` 发布回执，QoS 1：

```json
{ "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "code": 0, "message": "ok", "data": { "valve": "closed" } }
```

| 字段 | 规则 |
|---|---|
| `id` | 必填，原样带回下发的 `id`（1～64 字符） |
| `code` | 必填整数：0 成功，非 0 失败，`-1` 表示设备判定已过期、未执行 |
| `message` | 可选字符串，最长 256 字符 |
| `data` | 可选 JSON 对象，序列化后不超过 4 KiB；平台原样保存与展示，不校验 |

`id`、`message`、`data` 中不得含 NUL 字符（U+0000）。不合法的回执进死信 `INVALID_REPLY`，找不到对应指令（`id` 不属于本设备或已过保留期）进死信 `UNKNOWN_COMMAND`，两者都不改变指令状态。回执不会触发 `down/ack` 业务回执；收不到平台对它的确认是正常的，设备不需要为回执重发。

### 6.3 平台侧状态

| 状态 | 界面文字 | 含义 |
|---|---|---|
| `PENDING` / `SENT` | 待发送 / 已发送 | 平台已受理 / MQTT 接入点已确认收到发布 |
| `SUCCEEDED` / `FAILED` | 成功 / 失败 | 设备回执 `code = 0` / 非 0（含 `-1`） |
| `NOT_SENT` | 未下发 | 确定没发出：发送前已过期（`EXPIRED_BEFORE_SEND`）或首次发布时设备没有订阅下发 topic（`NO_SUBSCRIBER`）；之后若收到已发出的报告或设备回执，仍会改为已发送或成功 / 失败 |
| `TIMED_OUT` | 结果未知 | 到期没收到回执，设备可能执行了也可能没有；之后到达的回执仍会把它改为成功或失败，回执栏注明「超时后回执」 |

因此「结果未知」不等于「没执行」，重试前应先确认设备状态，或依靠设备按 `id` 去重。指令记录保留 90 天，在设备详情的「控制」标签查看。

### 6.4 示例（paho-mqtt 2.x）

```python
import json, time
from collections import OrderedDict
import paho.mqtt.client as mqtt

HOST, PORT = "<平台地址>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
DOWN = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/down/service"
REPLY = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/up/reply"
handled = OrderedDict()                  # id -> 回执，最近 1000 条

def execute(service, params):
    if service == "setValve":
        set_valve(params["open"])        # 设备自己的执行逻辑
        return 0, "ok", {"valve": "open" if params["open"] else "closed"}
    return 1, f"不支持的服务 {service}", None

def on_message(client, userdata, message):
    cmd = json.loads(message.payload)
    reply = handled.get(cmd["id"])
    if reply is None:                    # 第一次收到才执行
        if int(time.time() * 1000) >= cmd["expiresAt"]:
            code, msg, data = -1, "指令已过期，未执行", None
        else:
            code, msg, data = execute(cmd["service"], cmd.get("params", {}))
        reply = {"id": cmd["id"], "code": code, "message": msg}
        if data is not None:
            reply["data"] = data
        handled[cmd["id"]] = reply
        if len(handled) > 1000:
            handled.popitem(last=False)
    client.publish(REPLY, json.dumps(reply), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(DOWN, qos=1)    # 每次（重）连接后都订阅：不保留会话时重连会丢掉订阅

client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_forever()
```

`on_message` 在网络线程中执行，耗时的动作应放到工作线程，执行完再发回执。

### 6.5 演示

演示环境的产品已预置服务：智能水表 `setValve`（开关阀，关阀后上报的瞬时流量为 0）与 `selfTest`；光伏逆变器 `setPowerLimit`（0～100 %，之后功率按额定功率 × 百分比截顶）与 `diagnose`；两个三相电表演示产品的 `selfTest`。演示设备模拟器的 `selfTest` 固定回执失败（`code = 2`），`diagnose` 不回执，用于观察「失败」和「结果未知」。

## 7. 设备影子（期望属性）

指令是「现在做一件事」，只能发给在线设备；设备影子是「这台设备应该处于什么状态」，例如阀门应关闭、有功限值应为 60 %。平台为每台设备保存一份期望值文档，设备在线时立即下发，离线时保存、上线后自动补发，并把期望值与设备上报的最新值对比，显示是否已同步。

只有物模型中标为「可写」的属性能设期望值（「产品详情 → 物模型 → 属性」的「可写」开关）。

### 7.1 订阅与下发格式

设备每次（重）连接后订阅 `conduit/{productKey}/{deviceKey}/down/shadow`，QoS 1。平台总是下发**完整文档**，不是增量：

```json
{ "version": 7, "desired": { "valve": 0, "powerLimit": 60 }, "ts": 1764800000000 }
```

| 字段 | 含义 |
|---|---|
| `version` | 本设备期望值文档的版本号，每次修改加 1；从未设置过期望值时为 0 |
| `desired` | 当前全部期望值（属性标识 → 值），值已按物模型校验过类型、范围、小数位和枚举项 |
| `ts` | 平台下发时间（毫秒） |

平台在这些时机下发：修改期望值时设备在线；设备上线且还没确认当前版本；收到设备的 `get`；设备在线但一直不确认时定期重发（同一版本间隔 30 秒起翻倍，最长 10 分钟）。设备拒绝了当前版本后平台不再自动重发它，等用户改值或设备发 `get`。下发的 MQTT 消息带 60 秒过期间隔。

设备必须遵守：

- **只应用版本更大的文档**：`version` 大于自己已处理的版本才应用；等于或更小的不再应用，直接重发自己对该版本的上次回应（确认或拒绝）。重复投递与乱序都靠这条吸收，旧文档不会覆盖新设置。
- **整份原子应用**：要么全部生效并确认，要么一个都不改并拒绝。
- **不在文档里的属性 = 平台不再管理**：设备保持当前值，**不要**恢复默认值。清除某个期望值不应触发设备动作。
- **持久化已处理的版本号与回应**：按 deviceKey 存到非易失存储；做不到时，重启后从 0 算起也安全，只是会把当前文档重新应用一次。若设备保存的版本高于平台（例如平台数据从备份恢复），平台的文档都会被当作旧版本、设备的确认进死信 `INVALID_SHADOW`；协议上不做特殊处理，清除设备保存的版本（恢复出厂设置 / 删除状态文件）即可恢复。
- **应用后照常上报**：经 `up/property` 上报这些属性的实际值。平台只有在「设备已确认该版本」且「最新上报值等于期望值」时才显示「已同步」；只确认不上报会一直显示「待同步」。

### 7.2 确认、拒绝与请求

都发布到 `conduit/{productKey}/{deviceKey}/up/shadow`，QoS 1：

```json
{ "method": "ack", "version": 7, "code": 0, "message": "ok" }
{ "method": "ack", "version": 7, "code": 3, "message": "低于设备最小限值", "property": "powerLimit" }
{ "method": "get" }
```

| 字段 | 规则 |
|---|---|
| `method` | 必填，`ack` 或 `get`（区分大小写） |
| `version` | `ack` 必填，非负整数，原样带回所处理文档的版本 |
| `code` | `ack` 必填整数：0 表示已应用，非 0 表示拒绝（如超出设备能力） |
| `message` | 可选字符串，最长 256 字符；拒绝时显示在界面上 |
| `property` | 可选，导致拒绝的属性标识，须符合属性标识规则（字母开头，字母、数字、下划线，最长 64 字符；不合法则整条报文进 `INVALID_SHADOW`）；界面把原因显示在该属性行上，同一文档中其他新改的属性提示「同批修改被设备拒绝」 |

- `get`：平台收到后下发当前文档，不论是否已确认；没有期望值时下发 `desired` 为空对象的文档（从未设置过时 `version` 为 0；产品没有任何可写属性时不下发）。同一版本 5 秒内已下发给该设备时，平台不再响应 `get`（防止反复请求放大流量；设备会收到那一次或之后的重发），因此不要用 `get` 轮询。**设备每次连上后都应先发一次 `get`**，不依赖平台检测到上线（上线补发是平台侧的兜底）。
- 字符串不得含 NUL 字符（U+0000）。不合法的报文（不是 JSON 对象、`method` 未知、`version` 或 `code` 缺失或类型不对、超长）进死信 `INVALID_SHADOW`，不影响影子状态；`version` 大于平台当前版本的确认同样进 `INVALID_SHADOW`。
- 平台对 `up/shadow` 不发 `down/ack` 业务回执；设备的回应丢失时，平台会按 7.1 重发同一版本，设备重发上次回应即可。
- 已确认版本只增不减：较旧版本的确认或拒绝不会让状态倒退；确认了更高版本后，旧的拒绝随之清除。

### 7.3 平台侧状态

设备详情的「影子」标签显示整台设备状态与每个期望属性的状态：

| 状态 | 含义 |
|---|---|
| 已同步 | 设备已确认包含这次修改的版本，且最新上报值等于期望值（浮点按物模型小数位比较，不比较时间） |
| 待同步 | 设备离线（上线后自动下发）、等待设备确认，或已确认但上报值与期望不符（含尚未上报） |
| 设备拒绝 | 这次修改落在设备拒绝的文档里，且还没被更高版本的确认覆盖 |
| 属性已不可写 | 属性已从物模型删除或改为只读；不再下发，可清除 |

设备确认后实际值又被改掉（例如调用了服务），平台不自动纠正，显示「待同步：上报值与期望不符」；在界面点「重新下发」（版本加 1、内容不变）即可让设备重新应用。

### 7.4 示例（paho-mqtt 2.x）

```python
import json, os
import paho.mqtt.client as mqtt

HOST, PORT = "<平台地址>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
BASE = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}"
STATE_FILE = "shadow-state.json"         # 真实设备存到非易失存储

def load_state():
    if os.path.exists(STATE_FILE):
        with open(STATE_FILE) as f:
            return json.load(f)
    return {"version": 0, "response": None}

state = load_state()

def save_state():
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, STATE_FILE)          # 原子替换，掉电不留半个文件

def apply_all(desired):
    """先整体校验，再整体应用；返回 (code, message, property)。"""
    limit = desired.get("powerLimit")
    if limit is not None and limit < 10:
        return 3, "低于设备最小限值", "powerLimit"
    if "valve" in desired:
        set_valve(desired["valve"])      # 设备自己的执行逻辑
    if limit is not None:
        set_power_limit(limit)
    return 0, "ok", None                 # 不在 desired 里的属性保持原值

def on_message(client, userdata, message):
    doc = json.loads(message.payload)
    version = doc["version"]
    if version > state["version"]:       # 只应用更新的版本
        code, msg, prop = apply_all(doc.get("desired", {}))
        resp = {"method": "ack", "version": version, "code": code, "message": msg}
        if prop:
            resp["property"] = prop
        state["version"], state["response"] = version, resp
        save_state()
    else:                                # 重复或更旧：只重发上次回应
        resp = state["response"]
        if resp is None:                 # 从未处理过（如 version 0 的空文档）：无需回应
            return
    client.publish(f"{BASE}/up/shadow", json.dumps(resp), qos=1)
    report_properties(client)            # 照常经 up/property 上报实际值

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(f"{BASE}/down/shadow", qos=1)
        client.publish(f"{BASE}/up/shadow", json.dumps({"method": "get"}), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_forever()
```

同时订阅指令与影子时，在 `on_message` 中按 `message.topic` 的结尾（`down/service` / `down/shadow`）分别处理。设备发 `get` 后收到的若是已处理过的版本，示例同样重发上次回应；平台按版本幂等处理，无害。

### 7.5 演示

演示环境已预置可写属性与期望值：智能水表 `valve`（关闭 / 开启）、光伏逆变器 `powerLimit`「有功限值」（0～100 %，小于 10 时演示设备拒绝）、变压器温控器 `alarmThreshold`「超温阈值」（60～120 ℃，演示设备据此上报 `overTemp`）。每个产品设备 Key 最后的一台是「间歇在线」设备，每 10 分钟离线 2 分钟，用于演示离线设置、上线补发。

## 8. 在线轮换密钥

不派人到现场就能换掉设备密钥：平台生成新密钥，用**当前密钥**派生的对称密钥加密后经 MQTT 下发；设备保存新密钥、回确认、再用新密钥重连。平台在鉴权时第一次看到新密钥匹配，就把它提升为当前密钥，旧密钥随之失效。期间新旧密钥并存，设备用新密钥连不上时回退旧密钥，不会把自己锁在外面。

单台在设备详情「凭据」标签点「在线轮换」，或调用 `POST /api/v1/devices/{deviceKey}/credential-rotations`（需要 `device.secret.rotate`，只对在线设备）；一批设备用批量任务的「批量轮换密钥」类型，可灰度、限速。

> **在线轮换不能用于已泄露的密钥**：拿到旧密钥的人同样能解出新密钥，并抢先用它连上、把真设备锁在外面。怀疑泄露时只能用「重置密钥」：旧密钥立即失效，新密钥线下写入设备。不支持本协议的设备也只能用重置密钥。

### 8.1 订阅与下发格式

设备每次（重）连接后订阅 `conduit/{productKey}/{deviceKey}/down/credential`，QoS 1。下发的 MQTT 消息带 60 秒过期间隔：

```json
{"id":"r-01JEXAMPLE0000000000000000","alg":"A256GCM-SHA256-v1","salt":"<当前密钥的盐>","nonce":"<Base64>","ciphertext":"<Base64>","ts":1764800000000,"expiresAt":1764886400000}
```

| 字段 | 含义 |
|---|---|
| `id` | 轮换 id（`r-` + ULID），设备按它去重，确认时原样带回 |
| `alg` | 算法标识，目前只有 `A256GCM-SHA256-v1`；不认识时拒绝（回非 0 确认） |
| `salt` | 平台为**当前密钥**保存的盐（十六进制字符串），按原样参与派生 |
| `nonce` | 12 字节随机数，标准 Base64（带填充），每条不同 |
| `ciphertext` | 新密钥的密文，标准 Base64，末尾含 16 字节 GCM 认证标签 |
| `ts` | 平台下发时间（毫秒） |
| `expiresAt` | 本次轮换的截止时间（毫秒）；过了它新密钥作废 |

解密步骤（全部按 UTF-8 编码字符串）：

1. `h = hex(SHA-256(salt + 当前密钥))`：小写十六进制，`salt` 与当前密钥按字符串直接拼接。这正是平台存储的密钥哈希。
2. `key = SHA-256("conduit-credential-v1:" + h)`，得到 32 字节。
3. AES-256-GCM 解密：nonce 为 Base64 解码后的 12 字节，附加认证数据 `aad = deviceKey + "|" + id`，`ciphertext` Base64 解码后最后 16 字节为认证标签。解出的明文就是新密钥（32 位字符串）。

认证标签不符说明用错了密钥或报文不是给本设备的，按解密失败回拒绝确认。平台总是用平台侧的当前密钥（设备最近一次鉴权成功所用的密钥）加密，所以设备应先用自己当前连接所用的密钥解密；只有同时还保存着另一把密钥（例如上一次轮换的新密钥尚未确认生效）且第一次解密失败时，才用另一把重试。

### 8.2 确认

发布到 `conduit/{productKey}/{deviceKey}/up/credential`，QoS 1：

```json
{"id":"r-01JEXAMPLE0000000000000000","code":0,"message":"ok"}
{"id":"r-01JEXAMPLE0000000000000000","code":1,"message":"解密失败"}
```

| 字段 | 规则 |
|---|---|
| `id` | 必填，1～64 字符的字符串，原样带回下发报文的 `id` |
| `code` | 必填整数：0 表示新密钥已持久保存；非 0 表示拒绝，值由设备定义（如解密失败 1、存储失败 2） |
| `message` | 可选字符串，最长 256 字符，显示在平台的轮换记录里 |

- 字符串不得含 NUL 字符。不合法的确认（不是 JSON 对象、缺 `id`、`code` 不是整数、超长）进死信 `INVALID_CREDENTIAL_ACK`；按租户、设备与 `id` 找不到轮换进 `UNKNOWN_ROTATION`。
- 平台只处理「等待确认」的轮换：0 → 已保存待重连，非 0 → 设备拒绝（新密钥作废）。对已确认或已结束轮换的重复、迟到确认不改任何状态。平台对 `up/credential` 不发 `down/ack` 业务回执。

### 8.3 设备侧要求

1. 收到后解密，**先持久保存新密钥（不删旧密钥）**，再回确认，然后断开并用新密钥重连（clientId、用户名仍为 deviceKey，密码为新密钥）。
2. 新密钥鉴权失败（CONNACK 未授权）时改用旧密钥重连；用新密钥成功连上之后才删除旧密钥。
3. 按 `id` 去重：重复收到同一 `id` 只重发上次的确认，不再解密、不再切换密钥。
4. 已过 `expiresAt` 的报文不处理（平台届时已作废）。
5. 用新密钥被拒、回退旧密钥后，每 60 秒最多再试一次新密钥，直到 `expiresAt`；之后丢弃新密钥；若旧密钥也被拒（例如平台已提升新密钥而放行应答丢失），则继续用新密钥重试，不受 `expiresAt` 限制。
6. 新旧密钥都按 deviceKey 存到非易失存储；不得把密钥写进日志。

平台侧的时限：下发后 2 分钟内没有收到确认，轮换记为已过期（原因「设备未确认」），新密钥作废；确认后到 `expiresAt`（单台默认 24 小时，批量时不晚于任务跟踪截止）仍没用新密钥连上，同样过期（原因「设备未用新密钥重连」）。过期后设备继续用旧密钥即可。

### 8.4 平台侧状态

设备详情的「凭据」标签显示当前密钥生效时间、进行中的轮换与轮换记录：

| 状态 | 含义 |
|---|---|
| 等待确认 | 已下发，等设备确认 |
| 已保存待重连 | 设备已确认，等它用新密钥连上 |
| 已完成 | 设备用新密钥连上，旧密钥已失效 |
| 设备拒绝 | 设备回了非 0 确认，新密钥作废，旧密钥继续有效 |
| 已过期 | 确认超时或有效期内没用新密钥连上，旧密钥继续有效 |
| 已取消 | 人工取消，或因重置密钥、退役、停用而结束 |
| 已被取代 | 又发起了新的轮换 |

每台设备同时最多一个进行中的轮换；发起新的会取代旧的（旧的新密钥立即作废）。平台不保存新密钥明文，所以不会自动重发：下发失败时接口返回 503 `CREDENTIAL_DISPATCH_FAILED`、本次轮换作废，重新发起即可。

### 8.5 示例（Python，`cryptography` 库）

```python
import base64, hashlib, json

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

def decrypt_new_secret(msg: dict, device_key: str, current_secret: str) -> str:
    if msg["alg"] != "A256GCM-SHA256-v1":
        raise ValueError("unsupported alg")
    h = hashlib.sha256((msg["salt"] + current_secret).encode("utf-8")).hexdigest()
    key = hashlib.sha256(("conduit-credential-v1:" + h).encode("utf-8")).digest()
    aad = f"{device_key}|{msg['id']}".encode("utf-8")
    plain = AESGCM(key).decrypt(base64.b64decode(msg["nonce"]), base64.b64decode(msg["ciphertext"]), aad)
    return plain.decode("utf-8")

def on_credential(client, msg: dict):
    if msg["id"] in replied:                       # 同一 id 只重发上次的确认
        client.publish(ACK_TOPIC, json.dumps(replied[msg["id"]]), qos=1)
        return
    if now_millis() > msg["expiresAt"]:            # 已作废，不处理
        return
    reply = {"id": msg["id"], "code": 0, "message": "ok"}
    try:
        new_secret = try_decrypt(msg)              # 先用当前连接所用的密钥解密；失败时再试另一把保存着的密钥
        store.save(pending_secret=new_secret, pending_until=msg["expiresAt"])  # 先持久化，旧密钥保留
    except Exception:
        reply = {"id": msg["id"], "code": 1, "message": "解密失败"}
    replied[msg["id"]] = reply
    client.publish(ACK_TOPIC, json.dumps(reply), qos=1)
    if reply["code"] == 0:
        reconnect_with(store.pending_secret)       # CONNACK 未授权则回退旧密钥，60 秒后再试新密钥
```

### 8.6 演示

演示设备模拟器订阅 `down/credential`，按本节解密、确认（随机延迟 200～800 毫秒）、用新密钥重连，失败回退旧密钥；光伏逆变器产品按设备 Key 排序的第一台始终回 `code = 1`「设备不支持在线轮换」，用于演示设备拒绝。演示租户西北新能源预置了已完成的批量任务「逆变器季度轮换密钥」。

## 9. OTA 固件升级

设备装到现场后，靠远程升级修缺陷、加功能。管理员先在产品详情「固件」标签上传固件包（版本号 + 文件，≤ 64 MiB，平台计算 SHA-256，可附厂商签名）；之后对一台在线设备发起升级（设备详情「固件」标签或 `POST /api/v1/devices/{deviceKey}/ota-upgrades`，需要 `device.command`），或用批量任务的「批量升级固件」类型分批、灰度升级。

平台经 MQTT 下发**升级通知**，设备经 **HTTP** 从平台下载固件（支持断点续传）、校验后安装，按步骤上报进度；重启后用新固件连上并上报版本，**平台以上报的版本等于目标版本判成功**（只报「安装完成」而版本没变不算成功）。

1. 平台 → 设备：`down/ota` 升级通知（id、url、一次性令牌、size、sha256）。
2. 设备 → 平台：HTTP GET url（`Authorization: Bearer 令牌`，可带 Range）。
3. 设备 → 平台：`up/ota` progress `DOWNLOADING` / `VERIFYING` / `INSTALLING`。
4. 设备：校验 SHA-256（与签名）→ 安装 → 重启。
5. 设备 → 平台：重连后 `up/ota` inform（新版本）。
6. 平台：版本 = 目标版本 → 成功。

### 9.1 上报当前版本（inform）

设备**每次连上后**（包括升级重启后）发布一次 `conduit/{productKey}/{deviceKey}/up/ota`，QoS 1：

```json
{"method":"inform","version":"1.0.0"}
```

- `version` 规则同固件包：字母或数字开头，只含字母、数字和 `. _ + -`，最多 32 位。
- 平台保存版本并显示在设备列表「固件版本」列与设备详情；版本没变的重复上报不写库。平台**不比较版本大小**：允许降级，但不会对已上报为目标版本的设备发起升级（单台 409 `ALREADY_AT_VERSION`，批量跳过）。
- 没有业务回执。没有上报过版本的设备也能升级，只是平台无法判断「已是此版本」。

### 9.2 升级通知与下载

设备每次（重）连接后订阅 `conduit/{productKey}/{deviceKey}/down/ota`，QoS 1。通知带 60 秒 MQTT 消息过期间隔：

```json
{"id":"u-01JEXAMPLE0000000000000000","version":"1.1.0","url":"http://<平台 web 入口>/api/v1/ota/download/u-01JEXAMPLE0000000000000000","token":"<一次性令牌>","size":262144,"sha256":"<小写十六进制>","sign":null,"signAlg":null,"ts":1764800000000,"expiresAt":1764803600000}
```

| 字段 | 含义 |
|---|---|
| `id` | 升级 id（`u-` + ULID），设备按它去重，进度上报原样带回 |
| `version` | 目标版本 |
| `url` | 下载地址，由平台管理员配置的下载入口拼出，设备须能访问该地址 |
| `token` | 一次性下载令牌（Base64URL），只放在请求头里，**不得写进日志或 URL** |
| `size` | 文件字节数 |
| `sha256` | 文件 SHA-256（小写十六进制） |
| `sign` / `signAlg` | 厂商签名与算法，原样转发；没有为 null。平台不验签，由设备用自己的厂商公钥验证 |
| `ts` | 平台下发时间（毫秒） |
| `expiresAt` | 本次升级的截止时间（毫秒）；过了它下载 404，平台记为结果未知 |

下载：`GET url`，请求头 `Authorization: Bearer <token>`。

- 不带 `Range` 返回 200 与全文件；支持单段 `Range: bytes=a-b` / `bytes=a-`，返回 206 与 `Content-Range`，用于断点续传；多段 Range 按不支持处理、返回 200 全文件；越界 416。
- `Content-Type: application/octet-stream`，`ETag` 为 `"<sha256>"`。
- 令牌无效、升级已结束（成功、失败、取消、被取代、结果未知）、已过 `expiresAt`、设备已停用 / 退役或所属租户已停用一律 404，不区分原因。取消升级后令牌立即失效。
- 下载中途服务端出错时连接被直接中断（不会返回「成功」的截断文件），设备按断点续传重试或报失败。

断点续传示例（已下载 `n` 字节后断网，恢复后从第 `n` 字节续传）：

```bash
curl -H "Authorization: Bearer $TOKEN" -H "Range: bytes=${n}-" -o part2.bin "$URL"   # 206，Content-Range: bytes n-(size-1)/size
cat part1.bin part2.bin > firmware.bin && sha256sum firmware.bin                      # 与通知里的 sha256 比对
```

### 9.3 进度上报（progress）

发布到 `up/ota`，QoS 1：

```json
{"method":"progress","id":"u-01JEXAMPLE0000000000000000","step":"DOWNLOADING","percent":50}
{"method":"progress","id":"u-01JEXAMPLE0000000000000000","step":"FAILED","code":3,"message":"存储空间不足"}
```

| 字段 | 规则 |
|---|---|
| `id` | 必填，1～64 字符，原样带回通知的 `id` |
| `step` | 必填：`DOWNLOADING`、`VERIFYING`、`INSTALLING`、`FAILED` |
| `percent` | 可选，0～100 的整数；平台显示的百分比不回退 |
| `code` | `FAILED` 时必填且非 0，值由设备定义（参考：下载失败 1、校验失败 2、存储空间不足 3） |
| `message` | 可选，最长 256 字符，显示在平台的升级记录里 |

- 字符串不得含 NUL。不合法（不是 JSON 对象、`method` 未知、缺字段、`FAILED` 时 `code` 为 0、超长）进死信 `INVALID_OTA`；按租户、设备与 `id` 找不到升级进 `UNKNOWN_UPGRADE`。没有业务回执。
- 平台只处理进行中的升级：已结束升级的迟到进度不改任何状态。
- 下载失败、SHA-256 或签名校验不通过时报 `FAILED`，**不安装**。设备侧回滚（如 A/B 分区）由设备自己实现：失败后照常以旧版本 `inform`。

### 9.4 设备侧要求

1. **每次连上后都订阅 `down/ota` 并发一次 `inform`**；升级重启后用新固件连上，发 `inform` 报新版本，平台以此判成功。
2. 按 `id` 去重：重复收到同一 `id` 不再下载、不再安装。
3. 收到的 `version` 等于当前版本时不安装，直接回一次 `inform`（平台记为成功）。
4. 已过 `expiresAt` 的通知不处理。
5. 先下载到临时存储、校验 SHA-256（有签名时验签），全部通过才安装；中途断网用 `Range` 续传。
6. **必须在开始下载前上报 `DOWNLOADING`**：通知后 2 分钟内没有任何进度也没有 `inform`，平台判为结果未知（原因「设备未响应升级」，批量任务里计为失败），令牌随即失效：续传返回 404、之后的进度被忽略。只有在此之前已下载完整文件的设备，装好后用新版本 `inform` 仍会被记为成功（迟到结果）。
7. 令牌、下载 URL 的完整请求头不得写进日志。

### 9.5 平台侧状态

设备详情「固件」标签显示当前版本、进行中的升级（等待设备响应 / 下载中 / 校验中 / 安装中，带百分比与剩余有效期）与升级记录：

| 状态 | 含义 |
|---|---|
| 已通知 | 已下发通知，等设备响应 |
| 升级中 | 收到进度（下载中 / 校验中 / 安装中） |
| 成功 | 设备上报的版本等于目标版本 |
| 失败 | 设备报 `FAILED`，记录里显示设备回执 `code message` |
| 结果未知 | 2 分钟内没有响应，或有效期（单台默认 60 分钟，5～1440 可选）内没有结果；之后上报目标版本会改写为成功（仅限该设备最新一次升级） |
| 已取消 | 人工取消、被新升级取代、设备退役 / 停用、或通知下发失败 |

每台设备同时最多一个进行中的升级，发起新的会取代旧的（旧令牌立即失效）。**取消不撤回设备上已开始的安装**：设备若已下载完成，仍可能装上并上报新版本。结果未知的升级只有在它仍是该设备最新一次升级时才会被之后的目标版本改写为成功。平台只保存令牌的哈希，不会自动重发通知：下发失败返回 503 `OTA_DISPATCH_FAILED`、本次升级作废，重新发起即可；平台未配置下载地址时单台发起与批量升级都返回 503 `OTA_NOT_CONFIGURED`。

### 9.6 示例（Python，paho-mqtt 2.x + requests）

```python
import hashlib, json, requests

def on_connect(client, userdata, flags, reason_code, properties):
    if reason_code.is_failure:
        return
    client.subscribe(f"conduit/{PK}/{DK}/down/ota", qos=1)
    client.publish(OTA_UP, json.dumps({"method": "inform", "version": store.version}), qos=1)

def progress(uid, step, percent=None, code=0, message=None):
    body = {"method": "progress", "id": uid, "step": step}
    if percent is not None: body["percent"] = percent
    if step == "FAILED": body.update(code=code, message=message)
    client.publish(OTA_UP, json.dumps(body), qos=1)

def on_ota(msg: dict):                              # 在单独线程里执行，不阻塞 MQTT 回调
    if msg["id"] in handled or now_millis() > msg["expiresAt"]:
        return
    handled.add(msg["id"])
    if msg["version"] == store.version:
        client.publish(OTA_UP, json.dumps({"method": "inform", "version": store.version}), qos=1)
        return
    data = bytearray()
    while len(data) < msg["size"]:                  # 断网时带 Range 从已下载处续传
        headers = {"Authorization": f"Bearer {msg['token']}"}
        if data: headers["Range"] = f"bytes={len(data)}-"
        try:
            r = requests.get(msg["url"], headers=headers, timeout=30)
        except requests.RequestException:
            continue                                # 实际设备应退避并限制重试次数
        if r.status_code not in (200, 206):
            return progress(msg["id"], "FAILED", code=1, message="固件下载失败")
        data = bytearray(r.content) if r.status_code == 200 else data + r.content
        progress(msg["id"], "DOWNLOADING", percent=min(100, len(data) * 100 // msg["size"]))
    progress(msg["id"], "VERIFYING")
    if hashlib.sha256(data).hexdigest() != msg["sha256"]:
        return progress(msg["id"], "FAILED", code=2, message="固件校验失败")
    progress(msg["id"], "INSTALLING")
    install_and_reboot(data, msg["version"])        # 重启后 on_connect 发 inform 报新版本
```

### 9.7 演示

演示环境的智能水表与光伏逆变器各有 `1.0.0`、`1.1.0` 两个固件包（约 256 KiB 的演示内容），西北新能源预置了已完成的批量任务「逆变器固件升级 1.1.0」（5 台，4 成功 1 设备报告失败）。演示设备模拟器每次连上后 `inform`（初始 `1.0.0`），收到通知后真实下载、校验，依次报下载中 → 校验中 → 安装中，等 2 秒断开、3 秒后用新版本重连；光伏逆变器按设备 Key 排序的第二台安装时报 `code = 3`「存储空间不足」。

## 10. 网关与子设备

现场设备不能自己连 MQTT（如经 Modbus、RS-485 挂在网关下）时，由一台**网关**统一接入平台，替它名下的**子设备**批量上报、接收指令与影子。经网关的子设备在平台上与直连设备完全一致：同样的设备详情、历史曲线、最新值、在线状态、规则、指令与影子。

**用网关还是直连**：设备自己能跑 MQTT 客户端、保存密钥、实现可靠上报的，用直连（第 3、4 节）；做不到的（Modbus 仪表、串口设备、电池供电的无线节点）挂在网关下。一台设备可以在两种方式之间切换，数据与历史连续（见 10.7）。

### 10.1 开通与绑定

1. 新建**网关产品**：产品的「节点类型」选「网关」（接口 `"nodeType":"GATEWAY"`，缺省 `DIRECT`；产品有设备后不能再改）。网关设备照常有密钥、照常按第 3 节连接；网关自身的属性（如信号强度）按直连方式发 `up/property`。
2. 子设备照常在任意**直连**产品下新建（电表产品不需要区分直连型与子设备型），按子设备产品的物模型与解码器解析数据。
3. 管理员把子设备**绑定**到网关：网关详情的「子设备」标签「绑定子设备」，或调用接口；批量导入 CSV 可填可选列 `gatewayKey`。

```bash
curl -s -X POST "$API/api/v1/devices/<网关 deviceKey>/sub-devices" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"deviceKeys":["meter-001","meter-002"]}'
# 解绑：POST /api/v1/devices/<网关 deviceKey>/sub-devices/unbind，请求体相同
```

- 绑定由平台管理，**网关不能自己注册或认领子设备**；网关只能替绑定给它的子设备说话。绑定需要 `device.manage`；启用细粒度授权时，网关与子设备都要在调用者的数据范围内。
- 每台网关最多 200 台子设备（超过 400 `TOO_MANY_SUB_DEVICES`）；一台子设备最多一个网关（已绑在别的网关 409 `ALREADY_BOUND`，须先解绑）；网关不能作为子设备（不支持多级网关）。
- 子设备经网关接入**不需要密钥**：平台信任网关、按绑定关系授权。子设备自己的密钥照常保留，用于直连。
- 绑定即时生效；解绑后旧网关立即失去代理权（平台对每条消息回源校验），并为该子设备写一条「经旧网关下线」。
- 网关被停用或退役时，绑定保留，但网关失去代理权：经它在线的子设备随之离线，平台也不再经它下发指令与影子；子设备可改用自己的密钥直连。

### 10.2 topic 一览

全部 topic 都在**网关自己**的 productKey / deviceKey 下，网关的 MQTT 权限与直连设备相同（只能发自己的 `up/#`、订阅自己的 `down/#`）。

| 方向 | topic | 用途 |
|---|---|---|
| 上行 | `conduit/{gwPk}/{gwDk}/up/sub/login` | 子设备上线 |
| 上行 | `conduit/{gwPk}/{gwDk}/up/sub/logout` | 子设备下线 |
| 上行 | `conduit/{gwPk}/{gwDk}/up/sub/property` | 批量属性上报 |
| 上行 | `conduit/{gwPk}/{gwDk}/up/sub/reply` | 子设备指令回执 |
| 上行 | `conduit/{gwPk}/{gwDk}/up/sub/shadow` | 子设备影子确认 / 拒绝 / get |
| 下行 | `conduit/{gwPk}/{gwDk}/down/sub/service` | 子设备指令 |
| 下行 | `conduit/{gwPk}/{gwDk}/down/sub/shadow` | 子设备影子文档 |
| 下行 | `conduit/{gwPk}/{gwDk}/down/sub/ack` | 批次可靠上报回执 |

上行一律 QoS 1。网关连接后订阅 `conduit/{gwPk}/{gwDk}/down/#`（QoS 1）。

**报文上限**（全部 `up/sub/*`）：`devices` 数组 1～200 个条目，整条报文 ≤ 256 KiB。超出、不是 JSON 对象、`devices` 缺失或为空、条目形状不对、条目缺 `deviceKey` 或 Key 不合规，**整条报文**进死信 `INVALID_GATEWAY_BATCH`，平台照常 PUBACK（避免网关无限重发坏报文），一个条目都不处理。条目内容（测点、`ts`）不合格不影响同批其他条目，按直连规则逐条处理（见第 13 节死信表）。

### 10.3 子设备上下线（login / logout）

```json
{ "devices": ["meter-001", "meter-002", "meter-003"] }
```

- 发到 `up/sub/login` 表示这些子设备经本网关上线，发到 `up/sub/logout` 表示下线；按顺序拆成每台一条上下线事件，时间取平台接收时间。
- **网关每次（重）连接后，都要对当前在线的子设备发一次 `login`**：平台不记忆网关重连前的子设备在线状态，网关重连后子设备保持离线，直到收到 `login`（或下一批数据把它复活，与直连的「数据复活」规则相同）。
- **先 `login`，再代报数据**：网关开始为某台子设备上报属性之前，必须先对它发 `login`。数据不能代替 `login`：子设备此刻在线、来源为「直连」（例如刚从直连改到网关、平台还没收到它的直连断开）时，经网关的数据只刷新最后上报时间、不改来源；之后网关掉线时平台为它写的级联下线因来源不同被忽略，子设备会一直显示「直连在线」，离线告警规则同样不会计时。只有 `login` 会把来源改为本网关。
- `logout` 的含义是「该子设备不再经本网关在线」（现场通信中断、被拆除等）。它只撤销**经本网关**的在线：子设备若此时已改为直连在线，网关的 `logout` 不影响它。
- **网关掉线 = 名下子设备全部离线**：平台处理网关的断开事件时，为它绑定的每台子设备写一条经该网关的下线，网关不需要（也来不及）先发 `logout`。只影响经该网关在线的子设备。
- 子设备未绑定到本网关时，`login` 进死信 `SUB_DEVICE_NOT_BOUND`；`logout` 不校验绑定（只能撤销经本网关的在线，无越权风险）。
- **不要在 1 秒左右内对同一子设备反复 login / logout**：login 与 logout 的时间取平台接收时间，平台有多个接入实例时，相隔很近的两条报文可能由不同实例收下，先后顺序不保证，最终状态可能与网关发出的顺序相反。子设备状态抖动时，网关应先在本地去抖，再上报稳定后的结果。

### 10.4 批量属性上报与可靠上报

发到 `up/sub/property`：

```json
{
  "id": "gw01-000123",
  "devices": [
    { "deviceKey": "meter-001", "ts": 1760400000000, "params": { "Ua": 220.1, "Ia": 5.2 } },
    { "deviceKey": "meter-002", "ts": 1760400000000, "params": { "Ua": 219.8, "Ia": 4.9 } },
    { "deviceKey": "meter-001", "ts": 1760400060000, "params": { "Ua": 220.3, "Ia": 5.1 } }
  ]
}
```

- 每个条目去掉 `deviceKey` 后就是直连 `up/property` 的报文（第 4 节），`ts` / `params` 规则完全相同，按**子设备产品**的解码器解析：`standard-json` 用 `params`，`flat-json` 产品的测点平铺在条目里（`{"deviceKey":"meter-009","ts":…,"Ua":220.1}`）。同一子设备可以在一批里出现多次（不同 `ts`）。条目不需要自己的 `id`。
- **可靠上报**：顶层带 `id`（1～128 字符的字符串，同一网关内唯一）即启用。平台把整批 N 个条目**全部**持久写入后，向网关发一条 QoS 0 回执到 `down/sub/ack`：

```json
{ "id": "gw01-000123", "ts": 1760400000123 }
```

- 含义与直连业务回执（4.2 节）相同：「平台已持久接收」，不是「已入库」。子设备条目不单独回执。网关按批保存待确认副本，超时未收到回执时用**完全相同**的 `id`、条目、`ts` 与测点值整批重发；平台按「子设备 + `ts`」幂等覆盖，重发不会多出数据。因此每个条目都必须带 `ts`，重发时不变。
- 不带 `id` 的批次只有逐跳 QoS 1 保证，MQTT 接入层重启或队列溢出时可能丢失（同直连）。网关的待确认队列应持久化并设上限，断网恢复后的重连与补传节奏同 4.3 节。
- 子设备未绑定到本网关（含已解绑、绑到别的网关、网关停用 / 退役）的条目进死信 `SUB_DEVICE_NOT_BOUND`；子设备本身停用或退役进 `DEVICE_DISABLED`。这些条目不影响同批其他条目，也不影响 `down/sub/ack`（回执只表示平台已收下整批）。

### 10.5 指令与回执

子设备经网关在线时，平台把指令发到网关的 `down/sub/service`，报文就是直连 `down/service`（6.1 节）加上 `deviceKey`：

```json
{ "deviceKey": "meter-001", "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "service": "selfTest", "params": {}, "ts": 1764000000000, "expiresAt": 1764000010000 }
```

网关负责把它转成现场协议（如 Modbus 写寄存器），执行后把回执发到 `up/sub/reply`，报文是直连 `up/reply`（6.2 节）的条目加上 `deviceKey`，放进 `devices` 数组（可一次回多台）：

```json
{ "devices": [ { "deviceKey": "meter-001", "id": "c-01JD3K9QZ7X4N2V8M5T6R1B0AC", "code": 0, "message": "ok" } ] }
```

按 `id` 去重、过期不执行（`code = -1`）、回执字段规则与直连完全相同。平台按子设备当前的接入方式选路：经网关在线发网关的 `down/sub/service`，直连在线发子设备自己的 `down/service`。路由在下发时刻确定，指令在途期间子设备切换了接入方式时，结果按「下发后设备掉线」处理（未下发或结果未知）。网关没有订阅 `down/sub/service` 时指令记为未下发（`NO_SUBSCRIBER`）。

### 10.6 设备影子

子设备的影子文档发到网关的 `down/sub/shadow`，报文是直连 `down/shadow`（7.1 节）加上 `deviceKey`：

```json
{ "deviceKey": "meter-001", "version": 7, "desired": { "relay": 1 }, "ts": 1764800000000 }
```

确认、拒绝与 `get` 发到 `up/sub/shadow`，报文是直连 `up/shadow`（7.2 节）的条目加上 `deviceKey`：

```json
{ "devices": [
  { "deviceKey": "meter-001", "method": "ack", "version": 7, "code": 0, "message": "ok" },
  { "deviceKey": "meter-002", "method": "get" }
] }
```

版本规则、整份原子应用、持久化已处理版本等要求按子设备分别遵守（第 7 节）。经网关的 `get` 由该网关收到回复，与子设备当前的在线来源无关；子设备经网关上线（`login`）后平台同样会补发未确认的影子。网关每次 `login` 子设备后宜为它们各发一次 `get`。

### 10.7 直连与经网关切换

- 一台设备绑定到网关后仍可用自己的密钥直连；两种来源的数据都被接受，落在同一个设备、同一条历史曲线上。
- 切换在**下一次 `login` 或直连连接**时生效：在线状态记录「经哪条路在线」（直连或经某网关），上线事件把它改为自己的来源。
- 下线只撤销同一来源的在线：直连断开不会让经网关在线的设备离线，网关掉线或 `logout` 也不会让直连在线的设备离线。
- 解绑或改绑后，旧网关立即失去代理权，平台为子设备写一条经旧网关的下线；换到新网关的设备等新网关发 `login` 后上线。

### 10.8 不支持的功能

- 子设备经网关在线时，**不支持在线轮换密钥与 OTA 升级**：单台发起返回 409 `SUB_DEVICE_VIA_GATEWAY`，批量任务把这类设备记为跳过（原因相同）。子设备直连在线时照常可用。
- 不支持网关自动注册子设备、多级网关、子设备事件（`up/event`）经网关上报、Sparkplug B。

### 10.9 示例（paho-mqtt 2.x）

```python
import json, time
import paho.mqtt.client as mqtt

HOST, PORT = "<平台地址>", 1883
GW_PK, GW_DK, SECRET = "<网关 productKey>", "<网关 deviceKey>", "<网关 deviceSecret>"
CHILDREN = ["meter-001", "meter-002"]     # 已在平台绑定到本网关的子设备
PREFIX = f"conduit/{GW_PK}/{GW_DK}/"
pending = load_pending_from_local_storage()   # 批次 id -> 整批报文

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:
        client.subscribe(PREFIX + "down/#", qos=1)
        # 每次（重）连接后都对在线子设备 login，平台不记忆重连前的状态
        client.publish(PREFIX + "up/sub/login", json.dumps({"devices": online_children()}), qos=1)

def on_message(client, userdata, message):
    body = json.loads(message.payload)
    if message.topic.endswith("/down/sub/ack"):
        if pending.pop(body["id"], None) is not None:
            persist_pending(pending)
    elif message.topic.endswith("/down/sub/service"):
        reply = execute_via_modbus(body["deviceKey"], body)   # 按 id 去重、过期回 -1，同 6.4 节
        client.publish(PREFIX + "up/sub/reply",
                       json.dumps({"devices": [dict(reply, deviceKey=body["deviceKey"])]}), qos=1)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=GW_DK)
client.username_pw_set(GW_DK, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_start()

while True:
    batch_id = next_monotonic_id()
    now = int(time.time() * 1000)
    entries = [{"deviceKey": dk, "ts": now, "params": read_meter(dk)} for dk in online_children()]
    payload = {"id": batch_id, "devices": entries}           # 1～200 个条目，≤ 256 KiB
    pending[batch_id] = payload
    persist_pending(pending)                                 # 先持久保存，再发送
    client.publish(PREFIX + "up/sub/property", json.dumps(payload), qos=1)
    resend_expired_pending_unchanged()                       # 超时未回执的批次原样重发
    time.sleep(60)
```

### 10.10 演示

演示租户华东电力有网关产品「配电房网关」与 2 台网关，名下各绑定若干台三相电表；演示设备模拟器按本节协议运行网关，其中一台网关每 10 分钟离线 2 分钟：期间名下电表全部离线，网关重连并 `login` 后恢复在线。在网关详情「子设备」标签查看绑定与在线状态，在电表详情查看「经网关」标识与连续的曲线，对经网关的电表下发 `selfTest` 由网关回执。

### 10.11 用平台的采集程序读 Modbus 设备

电表、PLC 只会 Modbus 时，不用自己写网关：在现场运行平台提供的采集程序，它以网关的身份连接平台，定时读取设备再上报。

1. 新建网关产品与网关设备，把要采集的设备绑定为它的子设备（10.1）。
2. 在设备所属产品的「采集点表」里填每个测点的寄存器区、地址（从 0 开始，保持寄存器 0 即说明书上的 40001）、数据类型、字节顺序与倍率，也可以用 CSV 导入。
3. 在网关详情的「采集」里填每台设备的 IP、端口、站号与读取间隔。
4. 按同一页的「安装说明」在现场运行采集程序。显示「采集程序在线」后点「试读」，核对原始字节与换算后的值。

- 改点表或地址后约 1 分钟内生效，不用去现场。
- 支持 Modbus TCP，以及经串口服务器透传的 RTU；只读，不写寄存器。
- 平台连不上时数据存在现场，最多 7 天或 1 GB，恢复后补传。
- 一台设备连续 3 次读不到才算离线；读不到的测点没有数据，不会报 0。
- 一个网关只能运行一个采集程序，最多 200 台设备。

### 10.12 用平台的采集程序读 OPC UA 服务器

PLC、SCADA 或网关软件带 OPC UA 服务时，用同一个采集程序读取，不用查寄存器地址，可以直接浏览变量来选。一个网关下 Modbus 与 OPC UA 的设备可以混用。

1. 在 PLC 或 SCADA 上启用 OPC UA 服务（有的型号要另买授权），给采集程序单独建一个**只读账号**，或允许匿名。
2. 网关详情的「采集」→「添加连接」，填 `opc.tcp://地址:4840`，点「测试连接」。第一次会列出服务器的证书，核对后点「信任这个证书」。
3. 提示「服务器还没有信任采集程序的证书」时，在 PLC 上把它设为信任（证书文件是采集程序数据目录的 `opcua/collector.der`），再测一次，成功后保存。
4. 用密码登录时，页面上只填账号名称（如 `plc1`），密码写在采集程序的 `collector.properties` 里，改完重启采集程序：

   ```properties
   COLLECTOR_OPCUA_PLC1_USERNAME=reader
   COLLECTOR_OPCUA_PLC1_PASSWORD=<密码>
   ```

5. 在产品的「采集点表」选「OPC UA」→「浏览选点」，勾选变量并对应到测点。把节点里的设备名（如 `Pump01`）换成 `{id}`，同型号的设备就能共用这份点表。
6. 在「采集」里给每台设备选连接，填设备标识（替换 `{id}` 的内容）与读取间隔，「试读」后保存。

- 按固定间隔读取，两次之间的瞬间变化看不到。数据时间是读取的时刻；变量最后一次变化的时间只在试读里显示。
- 服务器标为「坏」或「不确定」的值当作没有数据，不补 0，也不沿用旧值，页面上显示原因。
- 支持数值、开关与文字；数组和结构体要选里面的单个成员。只读，不写值、不调用方法。
- 加密缺省为「签名并加密」；不加密时不能用密码登录。
- 服务器的证书变了会停止读取，确认是同一台设备后重新信任。
- 一个产品只用一种采集方式；每个网关最多 20 个连接。
- 只有 OPC DA（Classic）的老系统，先用网关软件转成 OPC UA。

## 11. 对接示例

**命令行（mosquitto_pub）**

```bash
mosquitto_pub -h <平台地址> -p 1883 -q 1 \
  -i <deviceKey> -u <deviceKey> -P <deviceSecret> \
  -t conduit/<productKey>/<deviceKey>/up/property \
  -m "{\"ts\":$(date +%s%3N),\"params\":{\"Ua\":220.1,\"Ia\":5.2}}"
```

**Python（paho-mqtt 2.x）**

```python
import json, time
import paho.mqtt.client as mqtt

HOST, PORT = "<平台地址>", 1883
PRODUCT_KEY, DEVICE_KEY, SECRET = "<productKey>", "<deviceKey>", "<deviceSecret>"
TOPIC = f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/up/property"

pending = load_pending_from_local_storage()

def on_connect(client, userdata, flags, reason_code, properties):
    if not reason_code.is_failure:       # 每次（重）连接后都订阅：不保留会话时重连会丢掉订阅
        client.subscribe(f"conduit/{PRODUCT_KEY}/{DEVICE_KEY}/down/ack", qos=0)

def on_message(client, userdata, message):
    ack_id = json.loads(message.payload)["id"]
    if ack_id in pending:
        del pending[ack_id]
        persist_pending(pending)

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=DEVICE_KEY)
client.username_pw_set(DEVICE_KEY, SECRET)
client.on_connect = on_connect
client.on_message = on_message
client.connect(HOST, PORT, keepalive=60)
client.loop_start()

while True:
    message_id = next_monotonic_id()
    payload = {"id": message_id, "ts": int(time.time() * 1000),
               "params": {"Ua": 220.1, "Ia": 5.2}}
    pending[message_id] = payload
    persist_pending(pending)         # 先持久保存，再发送
    client.publish(TOPIC, json.dumps(payload), qos=1)
    resend_expired_pending_unchanged()
    time.sleep(10)
```

## 12. 核对结果

- **Web**：「设备」页能看到设备「在线」，「最后上报」时间在更新；进入设备详情，最新值表格每 5 秒刷新一次。
- **API**：`GET /api/v1/devices/{deviceKey}/latest` 返回 `{deviceKey, values}`，`values` 每项为一个测点：`identifier`（测点标识）、`name`（物模型中的名称）、`value`、`ts`（采样时间）、`unit`、`decimals`、`enumLabel`（枚举值对应的名称）；测点在物模型中未定义时 `name`、`unit`、`decimals`、`enumLabel` 为 null。注意测点标识在 `identifier` 字段（早期版本放在 `name` 字段）。

## 13. 常见问题

**连接被拒绝（CONNACK 返回未授权）**

- clientId 和用户名不一致，或者都不是 deviceKey。
- 密钥错误，或者已经重置过。
- 设备在平台上被禁用或已退役（退役不可逆，鉴权原因 `device_retired`）。
- 在线轮换后用新密钥连接被拒：轮换已被取消、取代或过期，设备应回退旧密钥（第 8.3 节）。
- 平台侧鉴权配置异常：请平台管理员排查（检查接入点与平台服务之间的内部鉴权配置）。

**能连上，但页面上看不到数据**

消息到达平台后如果校验不通过，会进入死信队列，不会重试。登录平台后，「首页」的「最近 1 小时死信」统计卡片显示死信总数与按原因分组的条数，可据此对照下表定位问题；需要查看某条死信的具体报文与时间时，请联系平台运维人员按设备与时间段查询。

| 死信原因 | 常见原因 |
|---|---|
| `MALFORMED_JSON` | payload 不是合法 JSON 对象，或有重复键 |
| `INVALID_PARAMS` | `params` 为空（扁平 JSON 为没有测点）、值类型不支持、测点名非法、数值溢出（无物模型时） |
| `TS_OUT_OF_RANGE` | 用了秒级时间戳、`ts` 不是整数，或设备时钟偏差过大 |
| `PRODUCT_MISMATCH` | topic 里的 productKey 和设备所属产品不一致 |
| `UNKNOWN_DEVICE` / `DEVICE_DISABLED` | 设备已删除、已禁用或已退役（禁用与退役都不会断开已有连接） |
| `TENANT_DISABLED` | 设备所属租户已停用（停用前已连上的设备，之后的上报进此死信，下一次连接被拒） |
| `FIELD_TYPE_CONFLICT` | 同一测点前后报了不同类型 |
| `FIELD_REJECTED` | 测点不符合物模型（部分剔除时原消息的合格测点已入库，见记录中的 `rejected`） |
| `UNKNOWN_CODEC` | 产品配置的解码器不存在（例如部署回退后），整条消息未处理 |
| `UNSUPPORTED_TYPE` | 发到了 `up/event`，暂不支持事件 |
| `INVALID_REPLY` | 指令回执不合法：不是 JSON 对象、缺 `id`、`code` 不是整数、超长或含 NUL 字符，见 6.2 |
| `UNKNOWN_COMMAND` | 指令回执的 `id` 找不到属于本设备的指令 |
| `INVALID_CREDENTIAL_ACK` | `up/credential` 确认不合法：不是 JSON 对象、缺 `id`、`code` 不是整数、超长或含 NUL，见 8.2 |
| `UNKNOWN_ROTATION` | 轮换确认的 `id` 找不到属于本设备的轮换 |
| `INVALID_OTA` | `up/ota` 报文不合法：不是 JSON 对象、`method` 未知、版本号不合规、`step` 未知、`FAILED` 时 `code` 为 0、超长或含 NUL，见 9.1、9.3 |
| `UNKNOWN_UPGRADE` | 升级进度的 `id` 找不到属于本设备的升级 |
| `INVALID_SHADOW` | `up/shadow` 报文不合法：不是 JSON 对象、`method` 未知、`version` / `code` 缺失或类型不对、超长、含 NUL，或确认的 `version` 大于平台当前版本，见 7.2 |
| `INVALID_GATEWAY_BATCH` | 网关 `up/sub/*` 整条报文不合格：超过 256 KiB、不是 JSON 对象、`devices` 缺失 / 为空 / 超过 200 个、条目形状不对、缺 `deviceKey` 或 Key 不合规，见 10.2 |
| `SUB_DEVICE_NOT_BOUND` | 网关替未绑定给它的子设备上报或 login（未绑定、绑在别的网关、跨租户、网关停用或退役），见 10.1 |
| `MALFORMED_ENVELOPE` | 平台内部消息缺少必要字段（平台内部问题，与设备 payload 无关） |
| `PROCESSING_ERROR` | 平台内部处理异常，只影响这一条消息 |
| `MAX_DELIVERY_EXCEEDED` | 同一条消息投递超过 5 次仍未处理成功 |

**收到 PUBACK，但没有收到平台业务回执**

> 不携带 `id` 的上报只有逐跳的 QoS 1 保证。在 MQTT 接入层（broker）重启或崩溃时，已 PUBACK 但尚未投递给平台的消息会丢失；在接入速率持续超过平台投递能力时，超出 broker 队列容量的消息会被丢弃（broker 会计入丢弃计数）。需要端到端不丢的设备必须携带 `id` 并实现本地持久化待确认队列，收到平台业务回执后才删除。

PUBACK 不能证明消息已持久进入平台。设备继续保留本地副本，并在自己的回执超时后原样重发。平台内部组件暂时不可用时也采用同一处理；收到业务回执后才可删除副本。

## 14. 当前限制

- 上行只支持属性上报（`up/property`）、指令回执（`up/reply`）、影子确认 / 请求（`up/shadow`）、轮换确认（`up/credential`）、固件版本 / 升级进度（`up/ota`）与网关的 `up/sub/*`（第 10 节），事件上报尚未支持。
- 网关：子设备须由平台绑定（不支持自动注册）、不支持多级网关；经网关在线的子设备不支持在线轮换密钥与 OTA；子设备上下线时间取平台接收时间，网关重连后子设备要等网关 `login` 才恢复在线；解绑或删除网关时写下线失败（平台内部存储暂时不可用），子设备可能停留在「经旧网关在线」，直到它的下一次上下线或数据。
- 指令只对在线设备下发，不排队、不能取消；需要离线下发的设置请用设备影子（第 7 节）。一批设备的下发请用「批量任务」（可灰度、限速）。
- 设备影子整台设备一个版本号，不支持按属性分别计版本或多人编辑合并（并发修改以版本冲突拒绝）；期望值修改只记日志，没有修改历史页面。
- 是否加密由平台部署方决定。没有打开时，凭证在网络中明文传输，只适合内网和演示环境；打开后请使用加密端口与 `https` 地址。
- 禁用、退役设备或重置密钥后，平台会断开它已有的 MQTT 连接，通常在 1 秒内完成；断开前后仍上报的数据不会入库，下一次连接被拒。
- 在线轮换不能用于已泄露的密钥（第 8 节），只能「重置密钥」。重置或轮换完成后，旧密钥在极少数并发情况下（另一个请求恰好在清缓存的同一时刻回填身份缓存）最长约 5 分钟仍可连接；吊销泄露密钥时请知悉这一窗口。
- 批量导入只支持 CSV（不支持 Excel），每次最多 1000 行、整批全有或全无，不能在导入时预置期望值；不支持动态注册、出厂身份认领与 X.509 证书认证。
- OTA 只支持整包升级（不支持差分包）、一台设备一个可升级固件（不支持模块级多固件）；平台不验签、不做密钥管理；不支持按固件版本圈选、维护窗口与定时升级；通知丢失不自动重发（2 分钟后记为结果未知，可重新发起）；单包上限 64 MiB，海量设备同时下载大文件的场景暂不适合（后续版本改进）。
- OTA 下载走平台的 web 入口，设备必须能访问平台配置的下载地址；令牌只防止越权下载，不能代替传输加密，固件完整性靠设备校验 SHA-256 与签名。
- 支持 MQTT（直连或经网关）与 HTTP、CoAP 上报（4.4、4.5，只上报、不下发）；只会 Modbus 的设备与 OPC UA 服务器由现场的采集程序读取（10.11、10.12，只读）。LwM2M 等协议计划在后续版本提供。
