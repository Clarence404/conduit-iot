# 平台接口与平台密钥

面向平台运维人员：用脚本或运维系统开租户、看平台状态、扩总线、重放数据。租户内的业务接口（设备、遥测、告警等）用租户的 API 密钥，见 [`open-api.md`](open-api.md)；两类密钥不能互相调对方的接口。

## 1. 创建密钥

平台管理员登录后，「开放集成 → 平台密钥 → 创建密钥」。代入租户期间看不到该页，要先退出租户。

- **访问级别**：「只读」只能查询；「完整」另可执行第 3 节的写操作。
- **有效期**：7、30、60、90 天，缺省 30 天，没有「不过期」。
- **限流**：每把 1～50 次/秒，缺省 10；全部平台密钥合计每秒 100 次。
- 全平台最多 20 把有效密钥，已过期的不占数量与名称。
- 完整密钥只在创建后显示一次，形如 `cdp_<12 位标识>_<43 位秘密>`，平台只保存哈希。

密钥以创建人的身份调用。创建人被停用、删除或不再是平台管理员时，密钥下一次请求即失效；创建人被要求修改密码时，改完之前返回 403 `PASSWORD_CHANGE_REQUIRED`。

## 2. 调用

```bash
curl -H "Authorization: Bearer $CONDUIT_PLATFORM_KEY" https://<平台地址>/api/v1/platform/overview
```

密钥在请求头里明文传输，经公网调用必须用 HTTPS。密钥放在环境变量或密钥管理系统里，不要写进脚本与命令历史。

## 3. 能调哪些接口

| 接口 | 用途 | 只读 | 完整 |
|---|---|---|---|
| `GET /api/v1/platform/overview` | 平台总览 | ✓ | ✓ |
| `GET /api/v1/platform/overview/status` | 平台首页：系统状态、需要关注的租户、租户概况、上报量；最多约一分钟前的数据 | ✓ | ✓ |
| `GET /api/v1/platform/tenants` | 租户列表 | ✓ | ✓ |
| `POST /api/v1/platform/tenants` | 新建租户与首个管理员 | | ✓ |
| `PUT /api/v1/platform/tenants/{code}` | 修改租户名称 | | ✓ |
| `GET /api/v1/platform/rules-runtime` | 规则引擎状态 | ✓ | ✓ |
| `POST /api/v1/platform/bus/layout` | 总线扩容（只能翻倍，**不能缩回**） | | ✓ |
| `GET /api/v1/platform/telemetry/replay` | 最近一次重放任务 | ✓ | ✓ |
| `POST /api/v1/platform/telemetry/replay` | 发起数据重放 | | ✓ |
| `DELETE /api/v1/platform/telemetry/replay` | 取消数据重放 | | ✓ |

其余一律 403 `API_KEY_PATH_NOT_ALLOWED`。停用、启用、删除、进入租户，重置租户管理员密码，查看租户用户名单，以及管理平台密钥本身，只能由平台管理员在界面上操作。

请求与响应格式见接口文档：界面「接入中心 → 接口文档」选「平台接口」，或 `GET /api/v1/openapi.json/platform`。在线试调会真实执行。

## 4. 限流与错误

响应头 `X-RateLimit-Limit` / `X-RateLimit-Remaining` 给出额度，超限返回 429 `RATE_LIMITED` 与 `Retry-After: 1`。错误为 `application/problem+json`，按 `code` 判断；`detail` 的语言随 `Accept-Language`（缺省中文）。

| 状态 | `code` | 含义 |
|---|---|---|
| 401 | `API_KEY_INVALID` | 密钥无效、已吊销、已过期，或创建人已失去平台管理员身份；不说明具体原因 |
| 403 | `API_KEY_PATH_NOT_ALLOWED` | 接口不对平台密钥开放 |
| 403 | `API_KEY_READ_ONLY` | 只读密钥执行写操作 |
| 403 | `PASSWORD_CHANGE_REQUIRED` | 创建人须先登录修改密码 |
| 429 | `RATE_LIMITED` | 超过密钥自身或全部平台密钥合计的每秒上限 |
| 503 | `API_KEY_AUTH_UNAVAILABLE` | 暂时无法校验密钥，稍后重试 |

## 5. 更换与吊销

- 到期前换新：新建一把 → 换到调用方 → 确认「最后使用」不再更新后吊销旧的。新旧可以同时有效。
- 任一平台管理员都能吊销任何一把，下一次请求即失效，不可恢复。疑似泄露时先吊销再排查；泄露的是「完整」密钥时，还要在租户列表核对它新建过哪些租户——对方知道那些租户的初始管理员口令，吊销密钥收不回，须在界面停用或删除。
- 每把密钥的「调用记录」保留 30 天：时间、方法、路径、状态、耗时、来源 IP，不含查询参数与请求内容。它是尽力而为的，异常退出可能丢最后一小批；放行的写操作另记在服务日志中。

## 6. 已知限制

没有 IP 白名单（来源 IP 经反向代理时是代理地址）、没有到期邮件提醒、不能按接口单独授权。
