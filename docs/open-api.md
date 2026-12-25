# 开放 API 接入说明

外部系统（MES、运维平台、数据中台等）用 **API 密钥** 直接调用 Conduit IoT 的业务接口，不需要用户名密码换令牌。文中 `<平台地址>` 指平台的访问地址（由平台管理员提供，与浏览器打开界面的地址相同）。设备经 MQTT 接入见「设备接入」（[设备接入指南](device-integration.md)）。

## 1. 创建密钥

1. 用租户用户登录界面，进入「系统管理 → API 密钥」→「创建密钥」。平台管理员与代入租户的平台管理员不能创建（菜单不显示，接口 403 `API_KEY_NOT_ALLOWED`）。
2. 填写：
   - 名称：1～64 个字符，不含控制字符，本人未吊销的密钥中不能重名；
   - 访问级别：「同用户权限」（`FULL`）或「只读」（`READ_ONLY`），见第 4 节；
   - 限流：每秒请求数，缺省 20，上限为 1000 与租户合计上限（由平台管理员配置，缺省 200）的较小值；
   - 有效期：30 天 / 90 天 / 1 年（缺省）/ 2 年 / 不过期。
3. 完整密钥形如 `cdk_<keyId>_<secret>`，**只在创建成功后显示一次**，关闭对话框后平台也无法找回（平台只保存 keyId 与 secret 的 SHA-256 哈希），请立即保存到安全位置。丢失只能吊销后重建。
4. 上限：每个用户 10 把未吊销的密钥（含已过期未吊销的），每个租户 200 把，超过 409 `TOO_MANY_API_KEYS`。

也可以用接口创建（只能用登录得到的 JWT 调用，不能用密钥）：

```bash
curl -X POST https://<平台地址>/api/v1/me/api-keys \
  -H "Authorization: Bearer <JWT>" -H "Content-Type: application/json" \
  -d '{"name":"MES 集成","access":"READ_ONLY","rateLimit":20,"expiresInDays":365}'
```

`expiresInDays` 取 30 / 90 / 365 / 730；省略为 365，显式 `null` 为不过期。请求体严格读取：未知字段 400 `UNKNOWN_FIELD`，取值不合格 400 `INVALID_REQUEST`（带出错字段 `path`）。响应 201 `{key: <视图>, token: "cdk_…"}`，`token` 只出现这一次。

### 集成账号建议

密钥属于创建它的用户，权限永远是该用户**当前**的权限：人员停用、撤权、删除，其密钥随之失效或删除。需要不随人员变动的集成时：

- 管理员在「用户」页新建一个专用的**集成账号**，起可识别的名称（如 `mes-integration`、显示名「MES 集成」），**不填邮箱**（集成账号会出现在告警指派候选人、报表收件人候选等用户列表中，不填邮箱就不会收到告警与报表邮件）；
- 按需绑定角色与项目 / 站点范围，只给集成需要的最小权限；
- 新账号首次必须登录一次并修改密码，之后密钥才可用：被要求改密码的账号（新建、被管理员重置密码）用密钥调用一律 403 `PASSWORD_CHANGE_REQUIRED`；
- 用集成账号登录创建密钥。

## 2. 调用方式

```bash
curl -H "Authorization: Bearer cdk_<keyId>_<secret>" https://<平台地址>/api/v1/devices
```

- 只有 `Authorization: Bearer cdk_…` 一种传法，不支持查询参数或 Cookie。请求发到平台地址即可（与界面同一入口），入口原样透传该头。
- **公网暴露时必须在入口配置 TLS（HTTPS）**：密钥经请求头明文传输，平台不做请求签名。平台默认是 HTTP，需由平台管理员在入口前加 TLS 终结（负载均衡、反向代理等）。
- 密钥调用以所属用户的身份执行：业务日志中的「操作人」是该用户名，需要区分是不是密钥调用时查调用记录（第 6 节）。
- 吊销、过期、用户停用、租户停用、撤权都在**下一次请求**即生效（每次请求都重新校验，不缓存）。

## 3. 开放接口

密钥只能访问下列前缀（`/api/v1/` 之后等于该前缀，或以「前缀 + `/`」开头）：

| 前缀 | 内容 |
|---|---|
| `products` | 产品、物模型、服务定义、固件包 |
| `codecs` | 解码器列表 |
| `devices` | 设备、最新值、历史、指令、影子、凭据轮换、OTA 升级、网关子设备、批量调整归属 |
| `device-imports` | 设备批量导入 |
| `device-stats` | 设备统计 |
| `device-exports` | 设备 CSV 导出 |
| `telemetry` | 多设备最新值、历史 CSV 导出 |
| `alarms` | 告警查询、确认、指派、评论、关闭、重新打开、导出 |
| `alarm-rules` | 告警规则 |
| `batch-jobs` | 批量任务 |
| `organization` | 组织树 |
| `customers`、`projects`、`sites`、`assets` | 客户、项目、站点、资产 |
| `dashboards` | 仪表盘 |
| `report-schedules`、`report-runs` | 报表计划、运行记录与文件下载 |
| `config-export`、`config-import` | 配置导出、导入（第 13 节），不含角色 |
| `overview` | 首页总览 |

清单内另**排除**项目成员管理 `/api/v1/projects/{code}/members` 及其下。

**不开放**（清单外一律 403 `API_KEY_PATH_NOT_ALLOWED`）：`auth`、`me`（含 `/me/api-keys`）、`api-keys`、`platform`、`users`、`roles`、`authorization`、`invitations` 等，以及上面没有列出的任何路径。原因：密钥不能管理身份、权限与密钥本身，防止泄露的密钥自我扩权或续命。

另外两条规则：

- OpenAPI 文档 `/api/v1/openapi.json` 不在清单内，但已认证的密钥可以下载（第 7 节）。
- 固件下载 `/api/v1/ota/download/**` 是设备用升级令牌调用的接口，密钥过滤器完全不处理它；`/actuator/**` 等 `/api/v1/` 以外的路径也不认密钥，按未认证处理。
- 带 `..`、编码的 `.` `/` `\`、分号等路径变形的请求在认证之前就被平台以 400 拒绝。

## 4. 访问级别

**密钥的权限 = 所属用户当前权限 ∩ 访问级别 ∩ 开放清单。**

- `FULL`（同用户权限）：用户在界面上能做的业务操作，密钥都能做（只读成员的 `FULL` 密钥等同只读）。平台的授权模式（兼容模式 shadow、细粒度授权 enforce、只读 read-only）与项目 / 站点数据范围，都与该用户登录界面时完全相同。
- `READ_ONLY`（只读）：写请求一律 403 `API_KEY_READ_ONLY`，与授权模式无关。读 / 写的判定：
  - `GET`、`HEAD` 为读；但两个按写处理的 GET 例外：告警候选被指派人 `GET /api/v1/alarms/{id}/assignees`、报表收件人候选 `GET /api/v1/report-schedules/recipients`；
  - `POST /api/v1/telemetry/latest/batch`（多设备最新值）为读；
  - 只读密钥另可调用 `POST /api/v1/batch-jobs/preview`（批量任务预览，只算匹配台数、不建任务）与 `POST /api/v1/config-import/preview`（配置导入预览，不留改动）；
  - **设备导入预览 `POST /api/v1/device-imports` 即使 `dryRun=true` 也按写处理**（判断要解析 multipart 表单），只读密钥不能预览导入；
  - 其他方法（`POST`、`PUT`、`PATCH`、`DELETE`，以及 `OPTIONS`）都按写处理。带只读密钥的 `OPTIONS` 请求会得到 403；浏览器的跨域预检请求不带 `Authorization` 头，不受影响。

## 5. 限流

- 每把密钥每秒最多 `rateLimit` 次；同一租户全部密钥合计每秒最多「租户合计上限」次（由平台管理员配置，缺省 200），不同租户互不影响。按**自然秒**固定窗口计数，计数在平台全部实例间共享。
- 正常响应带头：`X-RateLimit-Limit`（本密钥每秒上限）、`X-RateLimit-Remaining`（本秒剩余，不小于 0）。
- 超出任一上限：429 `RATE_LIMITED`「请求过于频繁」，带 `Retry-After: 1`、`X-RateLimit-Limit` 与 `X-RateLimit-Remaining: 0`。被拒的请求同样计入本密钥的计数，持续狂刷不会获得额度；但超出本密钥自身上限的请求**不计入租户合计**，一把密钥狂刷不会挤占同租户其他密钥的额度。客户端应在收到 429 后至少等 1 秒再重试。
- 被开放清单或只读拒绝的 403 发生在限流之前，不消耗额度。
- 限流计数服务出错时放行（不带限流头）。
- 限流发生在认证之后：它保护的是业务接口，挡不住大量带密钥（包括无效密钥）的请求对数据库认证查询的压力（见第 10 节）。
- 固定窗口在秒边界可能短时达到 2 倍上限；导出与普通列表都只算一次请求。

## 6. 调用记录

- 每次通过认证的密钥调用（含 403、429 与业务错误）都异步记一条：方法、路径（不含查询串，最长 256 字符）、HTTP 状态、耗时、来源 IP、调用时刻。**不记查询串、请求体、响应体与任何请求头**。认证失败的 401 与 503 没有可信身份，不记。
- 查看：界面「API 密钥」页每行「调用记录」（可按 2xx / 4xx / 5xx 筛选）；接口 `GET /api/v1/me/api-keys/{id}/calls`（本人），租户管理员 `GET /api/v1/api-keys/{id}/calls`。按时间倒序，缺省每页 20 条。
- 列表同时显示每把密钥的最后使用时间与来源 IP：只在请求通过开放清单、访问级别与限流之后更新，距上次记录不足 60 秒不重复写（认证时已读出上次时间，不多发更新语句）。
- 保留 30 天。审计是尽力而为的：进程崩溃会丢最多一批（约 1 秒）的记录，队列满时丢弃新记录。
- 来源 IP 取连接地址：经平台入口的反向代理或负载均衡时显示的是代理地址（转发头可伪造，暂不解析）。

## 7. OpenAPI 文档

- 地址 `GET /api/v1/openapi.json`（OpenAPI 3），登录用户的 JWT 或任一有效密钥都可下载；未认证 401。界面「API 密钥」页右上角「下载 OpenAPI 文档」保存为 `conduit-openapi.json`。
- 在线文档：界面「系统管理 → 接入中心」的「接口文档」标签（「API 密钥」页右上角「在线文档」也可进入）以 swagger-ui 渲染同一份文档，按资源分组，平台管理员、租户用户与代入身份登录后都能看。
  - 在线试调（Try it out）以**当前登录身份**执行（请求自动带登录令牌，权限与界面一致）；在页面「Authorize」中填写完整的 `cdk_…` 密钥后改用密钥，可验证密钥的访问级别与开放清单。
  - 平台管理员没有租户，试调租户接口会得到 401 / 403：请先代入租户，或使用租户用户的密钥。
  - 试调请求不经界面的自动续期：登录过期（15 分钟）后试调返回 401，刷新页面即可。页面不保存令牌与填写的密钥，离开页面即失效。
- 同一份内容的 YAML 形式 `GET /api/v1/openapi.json.yaml`（同样只含开放清单内的接口）只对租户用户的 JWT 开放：它不在开放清单内，**用密钥访问返回 403 `API_KEY_PATH_NOT_ALLOWED`**；平台管理员 403；平台启用细粒度授权（enforce）时一律 403 `FORBIDDEN`。集成方请用 JSON 地址。
- 文档只包含第 3 节开放清单内的接口，与认证用同一份清单；安全方案为 HTTP Bearer（`cdk_…`），`servers` 固定为 `/`，导入后把服务器地址改成实际站点地址。
- 标题、介绍与分组名同错误说明一样随请求头 `Accept-Language`（第 8 节），路径、参数与数据结构不随语言变化。
- 导入 Postman：Import → 选择文件 → `conduit-openapi.json` → 生成集合；在集合的 Authorization 选 Bearer Token，填完整密钥。导入 Apifox：项目设置 → 导入数据 → OpenAPI / Swagger → 选择文件；在环境中设置前置 URL 与 Bearer 鉴权。
- 文档的已知不足：
  - 接口摘要与说明还不完整，按资源分组已覆盖开放清单内全部接口；
  - 服务端**严格读取**的请求体（未知字段 400 `UNKNOWN_FIELD` 的接口：告警处理、告警规则、批量任务、设备批量调整归属、多设备最新值、仪表盘、报表计划等）在文档中显示为没有字段的空结构，字段说明待补全，需要时向平台管理员索取。

## 8. 错误码

错误响应为 `application/problem+json;charset=UTF-8`，**每个错误都带 `code`**，用它区分；`detail` 是给人看的说明，可能调整，不要据此判断。

- `detail` 的语言随请求头 `Accept-Language`：首选语言为英文（`en`、`en-US`、`en-GB` 等排在第一位）时为英文，其余与不带该头时为中文。例如 `curl -H "Accept-Language: en" …` 得到英文 `detail`；码不随语言变化。告警说明、恢复原因等系统文字与 CSV 导出的列名、状态同样随该头，不带时为中文；程序解析 CSV 请固定发送同一个值。
- 请求参数或请求体不合格（缺字段、类型不符、JSON 无法解析、取值超出范围）为 400 `INVALID_REQUEST`，带出错字段 `path`；请求体含未声明的字段（严格读取的接口）为 400 `UNKNOWN_FIELD`。
- 没有专门码的通用错误用按状态的通用码：`BAD_REQUEST`、`UNAUTHENTICATED`、`FORBIDDEN`、`NOT_FOUND`、`METHOD_NOT_ALLOWED`、`CONFLICT`、`UNSUPPORTED_MEDIA_TYPE`、`PAYLOAD_TOO_LARGE`、`TOO_MANY_REQUESTS`、`INTERNAL_ERROR`、`SERVICE_UNAVAILABLE` 等。

| 状态 | `code` | 含义 |
|---|---|---|
| 401 | `API_KEY_INVALID` | 「API 密钥无效、已吊销或已过期」：格式不对、不存在、已吊销、已过期、所属用户或租户已停用、secret 不符，一律同一个码，不透露原因 |
| 503 | `API_KEY_AUTH_UNAVAILABLE` | 「认证服务暂时不可用，请稍后重试」：校验密钥时平台内部存储暂时不可用；稍后重试即可，不记调用记录 |
| 403 | `API_KEY_PATH_NOT_ALLOWED` | 接口不在开放清单内 |
| 403 | `API_KEY_READ_ONLY` | 只读密钥执行写操作 |
| 403 | `PASSWORD_CHANGE_REQUIRED` | 所属用户须先登录修改密码（新建或被重置密码的账号） |
| 403 | `FORBIDDEN` | 「无权限」：所属用户没有该接口要求的权限（集合接口与动作），或被访问控制规则拒绝 |
| 404 | `NOT_FOUND` | 「资源不存在」：资源不存在或在用户的范围之外（两者不区分）；接口另有自己的码时以那个码为准 |
| 401 | `UNAUTHENTICATED` | 「未认证或登录已过期」：请求根本没有可识别的凭据（不带 `Authorization`，或带的不是 `Bearer cdk_…` 而又不是有效登录令牌） |
| 429 | `RATE_LIMITED` | 「请求过于频繁」，超过密钥或租户的每秒上限，带 `Retry-After: 1` |
| 400 | — | 路径含 `..`、编码的分隔符、分号等变形，被防火墙在认证之前拒绝 |
| 其他 | 各接口自己的码 | 与登录用户调用相同（409 状态冲突、400 参数错误等） |

管理密钥时（`/api/v1/me/api-keys`、`/api/v1/api-keys`，只能用 JWT）另有：

| 状态 | `code` | 含义 |
|---|---|---|
| 403 | `API_KEY_NOT_ALLOWED` | 「平台管理员与代入身份不能创建 API 密钥」：平台管理员或代入身份访问 `/me/api-keys` 下任何接口（含列表与调用记录） |
| 409 | `TOO_MANY_API_KEYS` | 超过每用户 10 把或每租户 200 把未吊销的密钥 |
| 409 | `API_KEY_NAME_EXISTS` | 本人未吊销的密钥中已有同名的 |
| 409 | `API_KEY_REVOKED` | 吊销已吊销的密钥 |
| 400 | `INVALID_REQUEST` / `UNKNOWN_FIELD` | 取值不合格（带 `path`）/ 请求体含未知字段 |

## 9. 管理与吊销

- 本人：「API 密钥 → 我的密钥」查看、吊销、看调用记录；接口 `GET /api/v1/me/api-keys`、`POST /api/v1/me/api-keys/{id}/revoke`、`GET /api/v1/me/api-keys/{id}/calls`。不是本人的密钥 404。
- 租户管理员（权限点 `apikey.manage`，租户级持有；内置角色 TENANT_OWNER、TENANT_ADMIN）：「API 密钥 → 全部密钥」查看与吊销本租户任何人的密钥，不能替他人创建；接口 `GET /api/v1/api-keys`（`keyword` 匹配名称或 keyId、`status` = `ACTIVE` / `REVOKED`、`username`）、`POST /api/v1/api-keys/{id}/revoke`、`GET /api/v1/api-keys/{id}/calls`。代入租户的平台管理员也可调用这三个接口吊销泄露的密钥（界面对代入身份不显示该页）。
- 吊销立即生效、不可恢复。密钥泄露时立即吊销并重建；集成账号的口令泄露时，重置其密码会暂停它的全部密钥（见第 1 节），改密码后恢复。
- 用户删除时其密钥与调用记录一并删除；用户停用期间密钥认证失败，重新启用后恢复。

## 10. 已知限制

- 只有两档访问级别，没有按接口细分的作用域；没有请求签名（HMAC）、幂等键（`Idempotency-Key`）、OAuth2（后续版本规划）。
- 限流是固定窗口，秒边界可短时达到 2 倍；租户合计上限不区分接口轻重（导出与列表同算一次）。
- 调用记录尽力而为：进程崩溃丢最多一批，队列满时丢弃。
- 来源 IP 经代理时是代理地址；没有按密钥的 IP 白名单（后续版本规划）。
- 每次密钥调用都有一次数据库认证查询（与登录会话校验同量级）；最后使用时间每把密钥每 60 秒最多多一条更新。高频集成的数据库开销未压测。
- 限流在认证之后，挡不住大量带密钥（含无效、已吊销密钥）的请求冲击数据库认证查询；需要防护时由平台管理员在入口（反向代理 / 负载均衡）按来源限速。
- OpenAPI 文档摘要不完整，严格读取的请求体显示为空结构（在线文档同样如此）；在线文档只有浅色样式，深色主题下文档区保持白底。
- 集成账号会出现在指派候选人、报表收件人候选等用户列表中（它就是一个用户）。

## 11. 接收事件推送

不想反复查询时，可以让平台主动推：告警或设备上下线发生时，平台向你的地址发一个 HTTP `POST`。由租户管理员在「系统管理 → 数据推送 → 事件推送」配置，不能用 API 密钥管理。

### 11.1 配置

1. 准备一个能接收 `POST` 的地址。公网地址必须是 `https` 且证书有效；内网地址可以用 `http`，但要先由平台的部署人员放行。
2. 新建推送：选择内容（告警开启与恢复、告警处理、设备上下线）、告警级别与范围；你的地址需要认证时填写 `Authorization`。
3. 保存后显示一次**签名密钥**（`whsec_…`），请立即保存，用它验证消息。
4. 点「测试」，平台当场发一条 `test` 事件并显示结果。

### 11.2 消息

```http
POST /hook HTTP/1.1
Content-Type: application/json; charset=UTF-8
X-Conduit-Event: alarm.opened
X-Conduit-Delivery: 5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11
X-Conduit-Timestamp: 1798106065
X-Conduit-Signature: v1=5f2c…
```

```json
{
  "id": "5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11",
  "event": "alarm.opened",
  "occurredAt": "2026-12-24T09:41:05.120Z",
  "tenant": "acme",
  "device": {"key": "tr-01", "name": "T1", "productKey": "p1", "siteCode": "default", "projectCode": "default"},
  "alarm": {
    "id": 1006, "ruleId": 1, "ruleName": "R1", "ruleType": "THRESHOLD", "severity": "CRITICAL", "state": "ACTIVE",
    "openedAt": "2026-12-24T09:41:05.120Z", "recoveredAt": null, "closedAt": null,
    "value": "94.3", "message": "94.3 > 90", "operator": null, "note": null
  }
}
```

| `event` | 含义 |
|---|---|
| `alarm.opened`、`alarm.recovered` | 告警开启、恢复。规则停用、设备退役等引起的自动恢复也会推送 |
| `alarm.acknowledged`、`alarm.closed`、`alarm.reopened` | 告警被确认、关闭、重新打开，`operator` 为操作人，`note` 为备注 |
| `device.online`、`device.offline` | 设备上线、离线，没有 `alarm` |
| `test` | 测试，只有前四个字段 |

- `state` 为生成报文那一刻的状态：`ACTIVE` 活跃、`UNACKED` 已恢复待确认、`CLOSED` 已关闭。以 `event` 判断发生了什么。
- `message` 是给人看的说明，语言与创建推送的人的界面语言相同，可能调整；程序请用其他字段。
- 时刻一律为 UTC。以后可能增加字段，请忽略不认识的字段。

### 11.3 验证签名

签名为 `HMAC-SHA256(签名密钥, 时间戳 + "." + 请求正文原文)` 的十六进制。先验证再解析，并拒绝时间戳与当前相差超过 5 分钟的请求。请求头里可能有多个以逗号分隔的签名，任意一个相符即可。

```python
import hashlib, hmac, time

def verify(secret: str, headers, body: bytes) -> bool:
    timestamp = headers["X-Conduit-Timestamp"]
    if abs(time.time() - int(timestamp)) > 300:
        return False
    expected = "v1=" + hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return any(hmac.compare_digest(expected, s.strip()) for s in headers["X-Conduit-Signature"].split(","))
```

```java
static boolean verify(String secret, String timestamp, String signatures, byte[] body) throws Exception {
    if (Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(timestamp)) > 300) {
        return false;
    }
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected = ("v1=" + HexFormat.of().formatHex(mac.doFinal(body))).getBytes(StandardCharsets.UTF_8);
    return Arrays.stream(signatures.split(","))
            .anyMatch(s -> MessageDigest.isEqual(expected, s.strip().getBytes(StandardCharsets.UTF_8)));
}
```

重新生成密钥后 24 小时内，每条消息同时带新旧两个签名，请在此期间换上新密钥。

### 11.4 响应、重试与去重

- 收到后在 10 秒内返回 `2xx` 即为成功，耗时的处理请放到之后。其他状态码（含重定向）、超时与连接失败都算失败。
- 失败后依次在 10 秒、30 秒、1 分钟、5 分钟、15 分钟、30 分钟后重试，之后每小时一次，直到事件发生后 72 小时。地址正常、只有某一条一直被拒时，这一条试满 10 次后记为失败。
- **同一条消息可能收到多次**，重试与重新发送的 `id` 和正文都不变，请按 `id` 去重。
- 同一条告警（或同一台设备）的事件按先后到达；不同告警之间不保证先后。人工重新发送的旧消息会晚于后面的事件，请以 `occurredAt` 判断新旧。
- 连续失败 10 次后推送显示为「异常」，平台只每隔 1～30 分钟试探一条，恢复后自动补发积压。
- 每次推送的结果见「推送记录」，保留 30 天；失败的可以重新发送。单个推送最多积压 1 万条，超出时放弃最早的。

## 12. 接收设备数据

设备上报的数据也可以由平台持续送出，用于存进你自己的数据库或做分析。由租户管理员在「系统管理 → 数据推送 → 数据转发」配置，不能用 API 密钥管理。数据到达平台后约 5～10 秒送出。

### 12.1 选择方式

| 方式 | 适合 | 你需要准备 |
|---|---|---|
| HTTP | 数据量不大，接入最简单 | 一个能接收 `POST` 的地址 |
| Kafka | 设备多、数据量大 | 服务器地址与主题；需要登录时提供账号（PLAIN、SCRAM-SHA-256 或 SCRAM-SHA-512） |
| MQTT | 已有自己的 MQTT 服务器 | 服务器地址与主题，协议版本 3.1.1；主题里的 `{deviceKey}`、`{productKey}` 会换成每条数据的值 |

- 公网地址必须加密且证书有效；内网地址可以不加密，但要先由平台的部署人员放行。Kafka 各台服务器对外公布的地址也须满足这一条。
- 可以只转发一个产品、其中几个测点，或某个项目、站点的设备。

### 12.2 数据格式

每条数据：

```json
{"deviceKey": "inv-01", "deviceName": "INV 1", "productKey": "p1", "ts": 1798106065120, "values": {"pac": 42.5, "eday": 120.3}}
```

- `ts` 是设备上报的时间（UTC 毫秒）。设备断网后补传的旧数据照常送出。
- `values` 只含这一次上报的测点。**没有上报的测点不会出现**，请不要当作 0。
- 点「测试」发出的数据带 `"test": true`，请忽略。以后可能增加字段，请忽略不认识的字段。

HTTP 一个请求最多 500 条，请求头与签名验证方法同第 11 节，`X-Conduit-Event` 为 `telemetry`（测试为 `test`）：

```json
{"id": "5b0c3c1e-6a5e-4f0e-9d57-0a3f1f6f2b11", "event": "telemetry", "tenant": "acme", "records": [{"deviceKey": "inv-01", "ts": 1798106065120, "values": {"pac": 42.5}}]}
```

Kafka 与 MQTT 每条数据一条消息。Kafka 的消息键为 `deviceKey`，消息头带 `id`（批次编号）、`event` 与 `tenant`。

### 12.3 重复、乱序与缺失

- **可能重复**：请按 `deviceKey` 与 `ts` 去重，或直接覆盖。
- **可能乱序**：请以 `ts` 判断新旧。
- 失败后的重试间隔与期限同第 11.4 节：最长 72 小时，恢复后自动补发。HTTP 须在 10 秒内返回 `2xx`。
- 积压有大小上限（由部署人员设定），超出时丢弃最早的，因此设备很多时能补发的时长会短于 72 小时。
- 「转发记录」中失败的批次保留 30 天，数据还在时可以重新发送；已清理的，请用历史数据接口补取，最近 30 天可查。

## 13. 搬运配置

把一个租户的产品、物模型、告警规则、仪表盘、报表计划与组织结构导出成一个 JSON 文件，再导入另一个租户或另一套环境，例如从测试环境搬到正式环境。界面在「系统管理 → 配置导入导出」。需要租户级权限 `config.transfer`，以及所选内容的查看权限（导出）或管理权限（导入）。

文件不含设备、用户、密钥、告警邮箱与报表收件人。**密钥不能导出或导入自定义角色**，需要时请在界面操作。

### 13.1 导出

```bash
curl -H "Authorization: Bearer $KEY" "$BASE/api/v1/config-export?sections=PRODUCTS,ALARM_RULES" -o config.json
```

- `sections` 可选 `ORGANIZATION`、`PRODUCTS`、`ALARM_RULES`、`DASHBOARDS`、`REPORT_SCHEDULES`，逗号分隔，缺省全部。
- `products` 可选，逗号分隔的产品 Key：只带这些产品与它们的规则。

### 13.2 预览与导入

先预览，再把预览返回的 `digest` 带上导入：

```bash
jq -n --slurpfile f config.json '{file: $f[0], mode: "KEEP"}' > request.json
DIGEST=$(curl -s -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" -d @request.json "$BASE/api/v1/config-import/preview" | jq -r .digest)
jq --arg d "$DIGEST" '. + {digest: $d}' request.json > apply.json
curl -X POST -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" -d @apply.json "$BASE/api/v1/config-import"
```

- `mode`：`KEEP` 保留现有的（缺省），`OVERWRITE` 用文件覆盖。两种都不删除任何东西。
- `enableRules`：缺省 `false`，新建的告警规则一律停用；`true` 时按来源的启停状态。
- 每一项的 `action` 为 `CREATE`、`UPDATE`、`UNCHANGED`、`SKIP`（保留现有）或 `PROBLEM`（不导入，原因见 `problems`）。**有问题的项不影响其余项**，自动化脚本请检查 `counts.PROBLEM`。
- `notes` 是需要留意的事。产品 Key 在平台上已被占用时会生成新的，设备端要跟着改；导入另一套环境一般可以沿用。
- 仪表盘引用的设备不存在时照常导入，建好同一 Key 的设备后组件恢复；**遥测报表里的设备必须先存在**，否则这份报表是 `PROBLEM`。

| 状态 | `code` | 含义 |
|---|---|---|
| 409 | `CONFIG_PREVIEW_STALE` | 预览之后配置有变化，请重新预览 |
| 400 | `CONFIG_FILE_INVALID` | 不是平台导出的文件、没有内容，或超过 3,000 项 |
| 400 | `CONFIG_VERSION_UNSUPPORTED` | 文件由更新版本的平台导出，请先升级 |
| 409 | `CONFIG_CONCURRENT_CHANGE` | 配置正在被别人修改，没有导入，请重试 |
| 429 | `CONFIG_IMPORT_BUSY` | 正在处理其他的预览或导入，请稍后重试 |
| 403 | `CONFIG_SECTION_FORBIDDEN` | 缺少所选内容的权限 |
