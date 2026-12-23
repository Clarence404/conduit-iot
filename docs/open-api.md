# 开放 API 接入说明（V0.7-A）

外部系统（MES、运维平台、数据中台等）用 **API 密钥** 直接调用 Conduit IoT 的业务接口，不需要用户名密码换令牌。设计依据见 [spec](superpowers/specs/2026-12-23-conduit-v0.7a-open-api-design.md)。

## 1. 创建密钥

1. 用租户用户登录界面，进入「系统管理 → API 密钥」→「创建密钥」。平台管理员与代入租户的平台管理员不能创建（菜单不显示，接口 403 `API_KEY_NOT_ALLOWED`）。
2. 填写：
   - 名称：1～64 个字符，不含控制字符，本人未吊销的密钥中不能重名；
   - 访问级别：「同用户权限」（`FULL`）或「只读」（`READ_ONLY`），见第 4 节；
   - 限流：每秒请求数，缺省 20，上限为 1000 与租户上限（部署变量 `CONDUIT_API_TENANT_RATE_LIMIT`，缺省 200）的较小值；
   - 有效期：30 天 / 90 天 / 1 年（缺省）/ 2 年 / 不过期。
3. 完整密钥形如 `cdk_<keyId>_<secret>`，**只在创建成功后显示一次**，关闭对话框后平台也无法找回（库中只存 keyId 与 secret 的 SHA-256），请立即保存到安全位置。丢失只能吊销后重建。
4. 上限：每个用户 10 把未吊销的密钥（含已过期未吊销的），每个租户 200 把，超过 409 `TOO_MANY_API_KEYS`。

也可以用接口创建（只能用登录得到的 JWT 调用，不能用密钥）：

```bash
curl -X POST https://<站点>/api/v1/me/api-keys \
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
curl -H "Authorization: Bearer cdk_<keyId>_<secret>" https://<站点>/api/v1/devices
```

- 只有 `Authorization: Bearer cdk_…` 一种传法，不支持查询参数或 Cookie。请求经过 web 入口（独立部署 8090 端口、分布式部署 VIP）即可，nginx / HAProxy 原样透传该头。
- **公网暴露时必须在入口配置 TLS（HTTPS）**：密钥经请求头明文传输，平台不做请求签名。部署包默认是 HTTP，由使用者在前面加 TLS 终结（负载均衡、nginx 等）。
- 密钥调用以所属用户的身份执行：业务日志中的「操作人」是该用户名，需要区分是不是密钥调用时查调用记录（第 6 节）。
- 吊销、过期、用户停用、租户停用、撤权都在**下一次请求**即生效（每次请求回源数据库，不缓存）。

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
| `overview` | 首页总览 |

清单内另**排除**项目成员管理 `/api/v1/projects/{code}/members` 及其下。

**不开放**（清单外一律 403 `API_KEY_PATH_NOT_ALLOWED`）：`auth`、`me`（含 `/me/api-keys`）、`api-keys`、`platform`、`users`、`roles`、`authorization`、`invitations` 等，以及上面没有列出的任何路径。原因：密钥不能管理身份、权限与密钥本身，防止泄露的密钥自我扩权或续命。

另外两条规则：

- OpenAPI 文档 `/api/v1/openapi.json` 不在清单内，但已认证的密钥可以下载（第 7 节）。
- 固件下载 `/api/v1/ota/download/**` 是设备用升级令牌调用的接口，密钥过滤器完全不处理它；`/actuator/**` 等 `/api/v1/` 以外的路径也不认密钥，按未认证处理。
- 带 `..`、编码的 `.` `/` `\`、分号等路径变形的请求在认证之前就被 Spring Security 的防火墙以 400 拒绝。

## 4. 访问级别

**密钥的权限 = 所属用户当前权限 ∩ 访问级别 ∩ 开放清单。**

- `FULL`（同用户权限）：用户在界面上能做的业务操作，密钥都能做（只读成员的 `FULL` 密钥等同只读）。授权模式（shadow / enforce / read-only）、项目 / 站点范围、SQL 范围过滤与登录用户完全相同，见 [授权说明](authorization.md)。
- `READ_ONLY`（只读）：写请求一律 403 `API_KEY_READ_ONLY`，与授权模式无关。读 / 写的判定：
  - `GET`、`HEAD` 为读；但两个按写处理的 GET 例外：告警候选被指派人 `GET /api/v1/alarms/{id}/assignees`、报表收件人候选 `GET /api/v1/report-schedules/recipients`；
  - `POST /api/v1/telemetry/latest/batch`（多设备最新值）为读；
  - 只读密钥另可调用 `POST /api/v1/batch-jobs/preview`（批量任务预览，只算匹配台数、不建任务）；
  - **设备导入预览 `POST /api/v1/device-imports` 即使 `dryRun=true` 也按写处理**（判断要解析 multipart 表单），只读密钥不能预览导入；
  - 其他方法（`POST`、`PUT`、`PATCH`、`DELETE`，以及 `OPTIONS`）都按写处理。带只读密钥的 `OPTIONS` 请求会得到 403；浏览器的跨域预检请求不带 `Authorization` 头，不受影响。

## 5. 限流

- 每把密钥每秒最多 `rateLimit` 次；同一租户全部密钥合计每秒最多 `CONDUIT_API_TENANT_RATE_LIMIT` 次（缺省 200），不同租户互不影响。按**自然秒**固定窗口计数，计数存 Redis、全部 server 实例共享。
- 正常响应带头：`X-RateLimit-Limit`（本密钥每秒上限）、`X-RateLimit-Remaining`（本秒剩余，不小于 0）。
- 超出任一上限：429 `RATE_LIMITED`「请求过于频繁」，带 `Retry-After: 1`、`X-RateLimit-Limit` 与 `X-RateLimit-Remaining: 0`。被拒的请求同样计入本密钥的计数，持续狂刷不会获得额度；但超出本密钥自身上限的请求**不计入租户合计**，一把密钥狂刷不会挤占同租户其他密钥的额度。客户端应在收到 429 后至少等 1 秒再重试。
- 被开放清单或只读拒绝的 403 发生在限流之前，不消耗额度。
- Redis 出错时放行（不带限流头）。
- 限流发生在认证之后：它保护的是业务接口，挡不住大量带密钥（包括无效密钥）的请求对数据库认证查询的压力（见第 10 节）。
- 固定窗口在秒边界可能短时达到 2 倍上限；导出与普通列表都只算一次请求。

## 6. 调用记录

- 每次通过认证的密钥调用（含 403、429 与业务错误）都异步记一条：方法、路径（不含查询串，最长 256 字符）、HTTP 状态、耗时、来源 IP、调用时刻。**不记查询串、请求体、响应体与任何请求头**。认证失败的 401 与 503 没有可信身份，不记。
- 查看：界面「API 密钥」页每行「调用记录」（可按 2xx / 4xx / 5xx 筛选）；接口 `GET /api/v1/me/api-keys/{id}/calls`（本人），租户管理员 `GET /api/v1/api-keys/{id}/calls`。按时间倒序，缺省每页 20 条。
- 列表同时显示每把密钥的最后使用时间与来源 IP：只在请求通过开放清单、访问级别与限流之后更新，距上次记录不足 60 秒不重复写（认证时已读出上次时间，不多发更新语句）。
- 保留 30 天。审计是尽力而为的：进程崩溃会丢最多一批（约 1 秒）的记录，队列满时丢弃新记录（有指标）。
- 来源 IP 取连接地址：经 web 入口的 nginx 或分布式部署的 HAProxy 时显示的是代理地址（转发头可伪造，暂不解析）。

## 7. OpenAPI 文档

- 地址 `GET /api/v1/openapi.json`（OpenAPI 3），登录用户的 JWT 或任一有效密钥都可下载；未认证 401。界面「API 密钥」页右上角「下载 OpenAPI 文档」保存为 `conduit-openapi.json`。
- 在线文档（2026-12-23 补充）：界面「系统管理 → 接口文档」（`/api-docs`，「API 密钥」页右上角「在线文档」也可进入）以 swagger-ui 渲染同一份文档，按中文标签分组，平台管理员、租户用户与代入身份登录后都能看。
  - 在线试调（Try it out）以**当前登录身份**执行（请求自动带登录令牌，权限与界面一致）；在页面「Authorize」中填写完整的 `cdk_…` 密钥后改用密钥，可验证密钥的访问级别与开放清单。
  - 平台管理员没有租户，试调租户接口会得到 401 / 403：请先代入租户，或使用租户用户的密钥。
  - 试调请求不经界面的自动续期：登录过期（15 分钟）后试调返回 401，刷新页面即可。页面不保存令牌与填写的密钥，离开页面即失效。
- 同一份内容的 YAML 形式 `GET /api/v1/openapi.json.yaml`（同样只含开放清单内的接口）只对租户用户的 JWT 开放：它不在开放清单内，**用密钥访问返回 403 `API_KEY_PATH_NOT_ALLOWED`**；平台管理员 403；授权模式为 enforce 时一律 403 `FORBIDDEN`。集成方请用 JSON 地址。
- 文档只包含第 3 节开放清单内的接口，与认证用同一份清单；安全方案为 HTTP Bearer（`cdk_…`），`servers` 固定为 `/`，导入后把服务器地址改成实际站点地址。
- 导入 Postman：Import → 选择文件 → `conduit-openapi.json` → 生成集合；在集合的 Authorization 选 Bearer Token，填完整密钥。导入 Apifox：项目设置 → 导入数据 → OpenAPI / Swagger → 选择文件；在环境中设置前置 URL 与 Bearer 鉴权。
- 文档的已知不足：
  - 接口摘要与中文说明还不完整，按资源分组（`@Tag`）已覆盖开放清单内全部控制器；
  - 服务端**严格读取**的请求体（以 `JsonNode` 接收、未知字段 400 `UNKNOWN_FIELD` 的接口：告警处理、告警规则、批量任务、设备批量调整归属、多设备最新值、仪表盘、报表计划等）在文档中显示为没有字段的空结构，字段说明以本仓库的设计文档为准（补全记入 backlog）。

## 8. 错误码

错误响应为 `application/problem+json`，用其中的 `code` 字段区分；`detail` 是给人看的中文说明，可能调整，不要据此判断。

| 状态 | `code` | 含义 |
|---|---|---|
| 401 | `API_KEY_INVALID` | 「API 密钥无效、已吊销或已过期」：格式不对、不存在、已吊销、已过期、所属用户或租户已停用、secret 不符，一律同一个码，不透露原因 |
| 503 | `API_KEY_AUTH_UNAVAILABLE` | 「认证服务暂时不可用，请稍后重试」：校验密钥时数据库不可用；稍后重试即可，不记调用记录 |
| 403 | `API_KEY_PATH_NOT_ALLOWED` | 接口不在开放清单内 |
| 403 | `API_KEY_READ_ONLY` | 只读密钥执行写操作 |
| 403 | `PASSWORD_CHANGE_REQUIRED` | 所属用户须先登录修改密码（新建或被重置密码的账号） |
| 403 | `FORBIDDEN` | 「无权限」：所属用户没有该接口要求的权限（集合接口与动作），或被访问控制规则拒绝 |
| 404 | `NOT_FOUND` | 「资源不存在」：资源不存在或在用户的范围之外（两者不区分）；接口另有自己的码时以那个码为准 |
| 401 | `UNAUTHENTICATED` | 「未认证或登录已过期」：请求根本没有可识别的凭据（不带 `Authorization`，或带的不是 `Bearer cdk_…` 而又不是有效登录令牌） |
| 429 | `RATE_LIMITED` | 「请求过于频繁」，超过密钥或租户的每秒上限，带 `Retry-After: 1` |
| 400 | — | 路径含 `..`、编码的分隔符、分号等变形，被防火墙在认证之前拒绝 |
| 其他 | 各接口自己的码 | 与登录用户调用相同（409 状态冲突、400 参数错误等）；个别业务层的 404 目前还没有码，按 HTTP 状态处理 |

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

- 只有两档访问级别，没有按接口细分的作用域；没有请求签名（HMAC）、幂等键（`Idempotency-Key`）、OAuth2，记入 roadmap V0.7。
- 限流是固定窗口，秒边界可短时达到 2 倍；租户合计上限不区分接口轻重（导出与列表同算一次）。
- 调用记录尽力而为：进程崩溃丢最多一批，队列满时丢弃。
- 来源 IP 经代理时是代理地址；没有按密钥的 IP 白名单（backlog）。
- 每次密钥调用都有一次 PostgreSQL 认证查询（与登录会话校验同量级）；最后使用时间每把密钥每 60 秒最多多一条更新。高频集成的数据库开销未压测。
- 限流在认证之后，挡不住大量带密钥（含无效、已吊销密钥）的请求冲击数据库认证查询；需要防护时在入口（nginx / HAProxy）按来源限速。
- OpenAPI 文档摘要不完整，严格读取的请求体显示为空结构（在线文档同样如此）；在线文档只有浅色样式，深色主题下文档区保持白底。
- 集成账号会出现在指派候选人、报表收件人候选等用户列表中（它就是一个用户）。
