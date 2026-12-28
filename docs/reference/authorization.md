# 项目与站点授权（B2）

已交付五个预置角色、自定义角色、租户/项目/站点绑定、SQL 数据范围、用户页的「资源权限」与「角色管理」、组织页的项目「成员」委派。邀请、会话注册/吊销与持久化审计仍按 B3、B4 推进；`device.command` 已用于设备指令下发（V0.4-A1）；`batch.read` / `batch.manage` 用于批量任务（V0.4-A3）；`dashboard.read` / `dashboard.manage` 用于仪表盘（V0.6-A）；`report.read` / `report.manage` 用于报表计划（V0.6-C）；权限目录中预留的审计与租户重放权限不代表对应租户接口已开放。

![项目与站点授权链路](../images/authorization-flow.svg)

## 使用

租户管理员在「用户 → 资源权限」添加多条绑定，例如项目 A 的「项目管理员」、项目 B 的「只读成员」。站点运维可只绑定一个站点。多个绑定取并集，产品是租户共享模板，仅租户级管理员可修改。新建项目需要租户级 project.manage；新建设备应明确选择可管理的站点。无权设备不进入列表和总数，直接访问其详情、最新值、历史、重置密钥、下发或查询指令返回 404。

设备与组织响应在 enforce 下含 `permissions`，界面据此显示行内操作；shadow 下为 null 并兼容旧角色。菜单与按钮只是提示，实际访问由后端统一授权。变更他人的权限不要求重新登录；其下一次业务请求重新读数据库。用户自己的界面提示在重新登录、刷新会话或重新加载页面后同步。

| 角色 | 范围 | 能力 |
|---|---|---|
| TENANT_OWNER | 租户 | 所有已开放的租户管理能力，管理所有者绑定 |
| TENANT_ADMIN | 租户 | 组织、产品、设备、用户及普通角色绑定；不能变更所有者 |
| PROJECT_ADMIN | 项目 | 查看项目与共享产品，管理项目内站点、资产、设备；不修改共享产品或租户用户 |
| OPERATOR | 项目 / 站点 | 查看范围内资源，管理设备、重置设备密钥、下发设备指令 |
| VIEWER | 租户 / 项目 / 站点 | 只读范围内资源与遥测 |

租户管理员在「用户 → 角色管理」创建自定义角色，角色键以 `CUSTOM_` 开头，只能选择权限目录中的权限码且不能授予自己没有的权限；`tenant.manage` 保留给内置 OWNER。内置角色的权限不可编辑，绑定中的自定义角色不能删除；停用角色后绑定保留但权限从下一次请求失效。变更绑定中角色的可用作用域时若有不兼容的绑定会返回 409。角色元数据沿用 V8 预留表，本阶段无需新迁移。

项目管理员在「组织 → 项目 → 成员」给租户内已有账号委派本项目或项目下站点的角色。只能委派自己在此项目已拥有、且属于项目管理员可委派集合的权限；不能改租户级或其他项目的绑定，也不能操作租户管理员/所有者。首次给兼容 viewer 分配项目授权会接管旧全租户 viewer 权限，界面明确提示；空列表只撤销当前项目的绑定。邀请新账号属于 B3，当前必须由租户管理员先建账号。租户重放与审计接口本阶段仍未新增。停用项目或站点不阻断设备遥测，停用组织内的设备/资产管理操作被拒绝；租户管理员仍可恢复组织状态。

## 设备指令

V0.4-A1 起，`POST /api/v1/devices/{deviceKey}/commands` 需要 `device.command`，查询指令记录（`GET …/commands`、`GET …/commands/{id}`）需要 `device.read`；服务定义读需要 `product.read`、写需要 `product.manage`。内置角色中 TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN、OPERATOR 有 `device.command`，VIEWER 没有。enforce 下按设备的项目 / 站点范围执行，范围外设备或缺少权限一律 404（与重置密钥一致，不泄露设备是否存在）；shadow 下按旧路径矩阵放行，即租户管理员可对本租户全部设备下发，只读用户不能下发。界面按 `device.command` 显示「控制」标签的发送区，只读身份只看记录。协议与状态见[设备接入指南](../guides/zh/device-integration.md#6-接收平台指令)。

## 设备影子

V0.4-A2 起，读影子 `GET /api/v1/devices/{deviceKey}/shadow` 需要 `device.read`，修改期望值 `PATCH …/shadow/desired` 与重新下发 `POST …/shadow/resync` 需要 `device.command`，不新增权限点；属性「可写」标记属于物模型，需要 `product.manage`。影子中的上报值、上报时间与同步状态另需读最新值的权限（与 `GET …/latest` 相同，enforce 下为设备所在范围的 `telemetry.latest.read`），没有时这些字段为 null、界面只显示期望值，避免借影子接口绕过最新值权限。enforce 下范围外设备或缺少权限一律 404；shadow 模式（授权灰度模式，与设备影子无关）下按旧路径矩阵，租户管理员可改、只读用户只能看。界面按 `device.command` 显示「影子」标签的编辑、设置与重新下发按钮。协议见[设备接入指南](../guides/zh/device-integration.md#7-设备影子期望属性)。


## 批量任务

V0.4-A3 新增两个权限点：`batch.read`（查看任务与明细）与 `batch.manage`（预览、创建、暂停、继续、取消）。内置角色中 TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN 两者都有；OPERATOR 与 VIEWER 只有 `batch.read`（批量操作影响面大，留给管理员）。内置角色权限只在代码的权限目录里，`role_permission` 只存自定义角色，所以迁移不写授予行；自定义角色可以勾选这两项。

- 创建：`batch.manage` 必须覆盖圈选范围（选项目 / 站点 / 资产时在该项目或站点上持有；选「全租户」须在租户级持有），并且只圈调用者有 `device.command` 的设备；范围外或无权一律 404。
- 任务的范围 = 圈选范围（`scope_project_id` / `scope_site_id`，资产取其所属站点，全租户为空）。列表在 SQL 中按范围过滤；详情与控制先取出任务，再在 Java 中按任务范围检查（详情要 `batch.read`，控制要 `batch.manage`），范围外 404。项目授权能看到该项目下项目级与站点级任务，站点授权只能看到该站点的任务，全租户任务须租户级；设备明细另按 `device.read` 过滤。控制成功后直接返回任务视图，不再要求 `batch.read`（只有 `batch.manage` 的自定义角色也得到 200）。
- 后台执行以「执行身份」调用单设备逻辑：每轮检查账号、租户、`read-only` 与 `batch.manage`，不满足则任务暂停（`PERMISSION`）；enforce 下对某台设备已无 `device.command` 则该台跳过（`PERMISSION_REVOKED`）。撤权在下一轮生效。
- `shadow` 模式按旧路径矩阵：租户管理员可管理，只读用户只能看；`read-only` 模式下整个平台只读，任务暂停而不是逐台跳过。
- `PermissionGateFilter` 把 `/api/v1/batch-jobs` 的 GET 映射到 `batch.read`、其他方法映射到 `batch.manage`，`/batch-jobs/{id}` 加入资源 404 规则。

## 设备开通与凭据

V0.4-B 不新增权限点（详见 spec `2026-12-04-conduit-v0.4b-device-provisioning-design.md` 第 6 节）：

- 批量导入 `POST /api/v1/device-imports` 与退役 `POST /api/v1/devices/{deviceKey}/retire` 需要 `device.manage`。导入在网关登记，无权直接 403；enforce 下还逐行检查目标站点，站点不存在与无权报同一句行错误「站点不存在或无权限」，不透露站点是否存在。
- 在线轮换的发起与取消（`POST …/credential-rotations`、`POST …/credential-rotations/{id}/cancel`）需要 `device.secret.rotate`，轮换记录 `GET …/credential-rotations` 需要 `device.read`。enforce 下范围外设备或缺少 `device.secret.rotate` 一律 404（与指令、影子一致）；shadow 模式按旧路径矩阵，租户管理员可写，只读用户的写操作 403、可查看记录。「重置密钥」仍为 `device.secret.rotate`。
- 批量轮换（批量任务类型 `ROTATE_SECRET`）：创建与控制需要 `batch.manage`；圈选只取调用者有 `device.secret.rotate` 的设备（另两种类型为 `device.command`），预览请求带 `type` 以选用对应权限点；执行身份每轮检查同上，enforce 下对某台设备已无 `device.secret.rotate` 则该台跳过（`PERMISSION_REVOKED`）。
- 内置角色：OPERATOR 有 `device.manage` 与 `device.secret.rotate`，可单台导入、退役、轮换，但没有 `batch.manage`，不能建批量轮换任务。界面按这些权限点隐藏（而不是禁用）「批量导入」「凭据」标签操作与「更多 → 退役」。

## OTA 固件升级

V0.4-C 不新增权限点（详见 spec `2026-12-04-conduit-v0.4c-ota-design.md` 第 6 节）：

- 固件包：列表 `GET /api/v1/products/{productKey}/firmware` 需要 `product.read`，上传与删除需要 `product.manage`（与物模型相同，产品级、不按项目 / 站点限定范围）。
- 单台升级：发起与取消（`POST …/devices/{deviceKey}/ota-upgrades`、`POST …/ota-upgrades/{id}/cancel`）需要 `device.command`，升级记录 `GET …/ota-upgrades` 需要 `device.read`。enforce 下范围外设备或缺少 `device.command` 一律 404（与指令、影子一致）；shadow 模式按旧路径矩阵，租户管理员可写，只读用户的写操作 403、可查看记录。
- 固件下载 `GET /api/v1/ota/download/{id}` 不走用户令牌与权限网关：设备凭一次性下载令牌（`Authorization: Bearer`）访问，经 `callAsSystem("ota-download")` 按升级 id 查出租户后校验令牌哈希，令牌无效、升级已结束或过期、设备停用或退役一律 404，不区分原因。
- 批量升级（批量任务类型 `UPGRADE_FIRMWARE`）：创建与控制需要 `batch.manage`；圈选与执行身份要求每台设备的 `device.command`（与 `INVOKE_SERVICE`、`SET_DESIRED` 相同），enforce 下对某台设备已无 `device.command` 则该台跳过（`PERMISSION_REVOKED`）。
- 内置角色：OPERATOR 有 `device.command`，可单台升级，但没有 `batch.manage`、也没有 `product.manage`，不能建批量升级任务、不能上传或删除固件包。界面按这些权限点隐藏（而不是禁用）「上传固件」「删除」「升级固件」「取消升级」与批量入口。

## 资产工作台与仪表盘

V0.6-A 新增两个权限点 `dashboard.read`（随只读集合给全部内置角色）与 `dashboard.manage`（TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN；OPERATOR 与 VIEWER 没有）；只写在代码的权限目录里，迁移不写授予行，自定义角色可勾选。其余接口复用已有权限码（详见 spec `2026-12-15-conduit-v0.6a-assets-dashboards-design.md` 第 2.4、5.5 节）。enforce 下的范围判断统一经 `authorization.ScopeAccess`（`allows` / `grants` / `withPermission`，批量任务的 `BatchAccess` 已改为委托它）与 SQL 范围拦截器。

- 组织树 `GET /api/v1/organization/tree`：网关为 `asset.read`；项目、站点、资产分别按各自的 `project.read` / `site.read` / `asset.read` 过滤，设备计数只计调用者有 `device.read` 的设备。只绑定站点的用户看到所属项目的占位节点（只有编码与名称，不可选、无计数）。
- 设备列表、设备统计 `GET /api/v1/device-stats` 与告警列表的范围参数（`projectCode` / `siteCode` / `assetCode`）按请求自身的权限码（`device.read` / `alarm.read`）查组织对象，看不到的编码与不存在一样返回 400 `ORGANIZATION_NOT_FOUND`。
- 批量调整归属 `POST /api/v1/devices/assignment/batch`：网关显式登记为 `device.manage`（无权 403，不走资源 404 规则）；每台源设备与目标站点都须在 `device.manage` 范围内且站点、项目启用，任何一台不满足整体 400 `ASSIGNMENT_INVALID`（不存在与无权都记 `DEVICE_NOT_FOUND`，不区分），目标站点无权与不存在同为 404 `SITE_NOT_FOUND`。shadow 下按旧矩阵只许租户管理员。
- 多设备最新值 `POST /api/v1/telemetry/latest/batch`：需要 `telemetry.latest.read`，虽是 POST 但**按读请求处理**（`read-only` 模式放行，shadow 下只读用户也可调用）。不存在、其他租户与无权的设备一律放进 `missing`，响应不区分。
- 仪表盘 `/api/v1/dashboards`：GET 为 `dashboard.read`，其他为 `dashboard.manage`，`/dashboards/{id}` 加入资源 404 规则。仪表盘只有在调用者于其范围上持有 `dashboard.read` 时可见：全租户看板要租户级绑定，项目看板要该项目或租户级，站点看板要该站点、其项目或租户级——只绑定站点的用户看不到项目级与全租户看板。修改范围要求新旧两端都有 `dashboard.manage`；复制要求源可读、目标范围可管理。只有 `dashboard.manage` 没有 `dashboard.read` 的自定义角色：列表 403、详情 404，修改 / 删除 / 复制照常执行并返回视图。shadow 下租户管理员可管理、只读用户只能看。
- **看得到看板 ≠ 看得到数据**：组件取数走最新值批量、设备统计、告警列表与历史接口，按查看者自己的设备权限执行；引用了查看者无权或已删除的设备时，该组件（或该序列、该柱、该行）显示「无权查看或已删除」，其余组件正常。同一张看板对不同的人可能显示不同内容。
- 界面按 `dashboard.manage` 与行级 `permissions` 显示「新建」「编辑」「复制」「删除」，按 `device.manage` 显示工作台的「调整归属」，只读身份隐藏而不是禁用。
## 告警处理与导出

V0.6-B 不新增权限点（详见 spec `2026-12-16-conduit-v0.6b-alarm-workbench-export-design.md` 第 3.6、4 节）。

- 指派、评论、手工关闭、重新打开都要求告警设备上的 `alarm.ack`（OPERATOR 及以上），与确认相同；行级 `canAck` 同时表示这四种操作可用。
- `POST /api/v1/alarms/assign|close|reopen` 与 `/alarms/ack` 同为集合入口：缺权限 403，范围外的告警逐条进 `skipped`（`NOT_FOUND`）。
- `POST /api/v1/alarms/{id}/comments` 与 `GET /api/v1/alarms/{id}/assignees` 走告警详情的资源规则：范围外或无权 404。
- 单条候选人 `GET /alarms/{id}/assignees` 虽是 GET，网关按写请求处理（权限码 `alarm.ack`）；shadow 下只给租户管理员。只读模式下返回 403（其他资源路径为 404），只在调用者持有 `alarm.ack` 时出现，与告警是否存在无关。
- 租户级候选人 `GET /alarms/assignees` 与「我的待处理」计数 `GET /alarms/mine/count` 为集合读（`alarm.read`），只读模式可用。enforce 下候选人只列与调用者共享授权位置的用户：调用者租户级持有 `alarm.read` 时列出任意位置持有的用户；否则列出租户级持有、或在调用者某个项目 / 站点授权上（含项目与其站点的重叠）持有 `alarm.read` 的用户。shadow 下为本租户全部启用用户。
- 被指派人须同租户、账号启用，且对告警设备有 `alarm.read`（`AuthorizationService` 与告警收件人同一判断），否则该条跳过 `ASSIGNEE_NO_ACCESS`；指派邮件发送时再复核一次。用户之后失权不自动解除指派。
- 导出：`GET /api/v1/device-exports` 为 `device.read`，`GET /api/v1/alarms/export` 为 `alarm.read`，`GET /api/v1/telemetry/history/export` 为 `telemetry.history.read`；三者都在网关显式登记为集合读入口（缺权限 403），范围由同一 SQL 拦截器施加，只读模式允许。只有 `device.read` 的角色导出历史得到 403，而 `/devices/{key}/history` 为 404：权限码相同，状态码按入口类型不同。
- 界面按 `canAckAlarm` 与行级 `canAck` 显示指派 / 关闭 / 重新打开 / 评论，按 `device.read`、`alarm.read`、`telemetry.history.read` 显示导出入口，只读身份隐藏而不是禁用。

## 报表计划

V0.6-C 新增两个权限点 `report.read`（随只读集合给全部内置角色）与 `report.manage`（TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN；OPERATOR 与 VIEWER 没有）；只写在代码的权限目录里，迁移不写授予行，自定义角色可勾选（详见 spec `2026-12-16-conduit-v0.6c-report-schedules-design.md` 第 6～8 节）。

- `/api/v1/report-schedules`：GET 为 `report.read`，其他为 `report.manage`；`/api/v1/report-runs` 与其下全部路径（含 `/report-runs/{id}/file`）按前缀登记为 `report.read`；`/report-schedules/{id}` 与 `/report-runs/{id}` 加入资源 404 规则（按数字 id），列表与创建是集合入口（缺权限 403）。
- 可见性同仪表盘：在计划范围上持有 `report.read` 即可见（全租户要租户级，项目要该项目或租户级，站点要该站点、其项目或租户级）。列表在 SQL 中按范围过滤，详情与写操作取出后复核，不满足 404。
- 写（创建、修改、删除、启用、停用、立即运行）要求计划范围上的 `report.manage` **且**该类型的数据权限（告警汇总 `alarm.read`、设备状态 `device.read`、遥测 `telemetry.history.read`）；修改范围要求新旧两端都满足。创建时不满足为 404 `SCOPE_NOT_FOUND`。
- 下载 `GET /api/v1/report-runs/{id}/file`：网关为 `report.read`；服务内要求计划**当前**范围上的 `report.read`，**且**在该运行**快照**范围（`report_run.definition.scope`）上持有快照类型的数据权限（`report.read` 给了全部内置角色，只凭它下载会绕过数据权限；按快照范围判断是因为计划范围可被改窄，窄范围用户不能借此下载以前宽范围生成的文件）；快照读不出范围或站点已删除时按全租户要求；不满足 404。运行记录列表只要 `report.read`，视图 `canDownload` 逐行按同一规则判断。有内容的运行（含发送重试耗尽的 `FAILED(SEND_ERROR)`）都可下载。
- 收件人候选 `GET /report-schedules/recipients` 虽是 GET，网关按写请求处理（`report.manage`）；只读模式下持有权限时 403；shadow 下只给租户管理员。
- 执行身份 = 负责人（创建、最后修改或启用者；代入时为该平台管理员）。每次生成前复核：负责人停用或不属于该租户 → 跳过并自动停用计划（`OWNER_DISABLED`）；enforce 下负责人在计划范围上已无 `report.manage` 或数据权限、shadow 下已不是租户管理员 → `OWNER_NO_ACCESS` 并自动停用；租户停用只跳过不停用。复核用 `ScopeAccess.holds`（不看只读模式），**只读授权模式下报表照常生成发送**；`holds` 不得用于请求路径的写判断。
- 收件人在发送时按计划范围上的数据权限过滤（`UserScopes.allowedAtScope`，enforce 下全租户范围要求租户级持有），不需要 `report.read`、不看 `alarm_email_enabled`；另填邮箱不经权限判断。
- shadow 下租户管理员可管理，只读用户可看列表、详情、运行记录并下载。界面按 `report.manage` 与行级 `permissions` 显示写按钮与开关，只读身份隐藏而不是禁用。

## API 密钥

V0.7-A 新增权限点 `apikey.manage`（查看与吊销本租户全部密钥），只随全部权限集合给 TENANT_OWNER、TENANT_ADMIN，其他内置角色没有；只写在代码的权限目录里，迁移不写授予行，自定义角色可勾选（详见 spec `2026-12-23-conduit-v0.7a-open-api-design.md` 第 9 节、接入说明 [`open-api.md`](../guides/zh/open-api.md)）。

- **密钥的权限 = 所属用户当前权限 ∩ 访问级别 ∩ 开放清单。** 密钥认证（`ApiKeyAuthFilter`，在 `JwtAuthFilter` 之前）把请求认证为密钥所属用户（权限 `ROLE_<角色>`、绑定租户、无会话 id），之后的改密码闸门、shadow 下的路径矩阵、enforce 下的权限网关与 SQL 范围过滤全部照常执行；每次请求回源 PostgreSQL，停用、撤权、吊销下一请求即生效。被要求改密码的用户其密钥一律 403 `PASSWORD_CHANGE_REQUIRED`。
- 开放清单外的路径 403 `API_KEY_PATH_NOT_ALLOWED`（身份、权限、密钥、平台接口都不开放，含 `/me`、`/api-keys`、`/users`、`/roles`、`/authorization`、项目成员管理）；只读密钥的写请求 403 `API_KEY_READ_ONLY`，读 / 写判定与权限网关同一规则（`PermissionGateFilter.isRead`），另允许只读密钥调用 `POST /api/v1/batch-jobs/preview`；两项都与授权模式无关。
- 为自己创建、吊销、查看密钥（`/api/v1/me/api-keys`）不需要权限点：任何租户用户都可以，权限天然不超过本人；只读成员也能创建。平台管理员与代入身份 403 `API_KEY_NOT_ALLOWED`。
- `/api/v1/api-keys`（本租户全部密钥）：enforce 下读写都要求**租户级**持有 `apikey.manage`（加入 `tenantOnly`；单个密钥 `/api-keys/{id}…` 越权 404、集合 403）；shadow 下 `SecurityConfig` 含 GET 在内只放行租户管理员（不落入「GET 只读成员可调」的通用规则）。代入的平台管理员按权限照常可用（吊销泄露密钥是合理的支持操作），界面对代入身份不显示该页。
- OpenAPI 文档 `GET /api/v1/openapi.json`：任何已认证身份（含平台管理员与密钥），权限网关跳过该路径、不映射权限码。

## 数据推送

V0.7-B 新增权限点 `push.manage`（查看与管理本租户的数据推送，含事件推送 `/api/v1/webhooks` 与数据转发 `/api/v1/data-forwards`），只给 TENANT_OWNER、TENANT_ADMIN，且必须**租户级**持有（加入 `tenantOnly`，缺权限 403）：配置推送等于把数据发到外部。读写同码，只读成员与运维人员看不到；shadow 下只给租户管理员。进入租户的平台管理员可用。不在 API 密钥的开放清单里。

## 配置迁移

V0.7-C 新增权限点 `config.transfer`（`/api/v1/config-export`、`/api/v1/config-import`），只给 TENANT_OWNER、TENANT_ADMIN，且必须**租户级**持有（加入 `tenantOnly`，缺权限 403）；shadow 下只给租户管理员。进入租户的平台管理员可用。项目管理员不开放（2026-12-25 所有者决定）：导入会改动整个租户的产品与规则。

- 自定义角色拿到 `config.transfer` 后，还要有所选内容的查看权限（导出）或管理权限（导入），缺的话 403 `CONFIG_SECTION_FORBIDDEN` 并列出权限码；导入时各业务服务仍逐项检查。
- 自定义角色可以随文件导入，沿用角色管理的规则：需要 `role.manage`，且不能授出自己没有的权限。**API 密钥不能带角色**（403 `API_KEY_PATH_NOT_ALLOWED`），否则泄露的密钥可以借导入扩权。
- 只读授权模式可以导出，不能预览和导入。

## 兼容迁移

Flyway V8 只扩展表，不删除旧 `app_user.role` 或 JWT role。`authz_managed=false` 的用户继续按数据库当前旧角色获得兼容权限：最早创建且启用的未接管管理员为兼容 OWNER，其他管理员为 TENANT_ADMIN，旧 viewer 为租户级 VIEWER。新建账号同样适用，直到显式保存资源权限。

保存绑定在同一事务内设置 `authz_managed=true` 并替换全部绑定。之后空绑定意味着无资源权限，不能回落为旧全租户 viewer。界面显示的旧角色是兼容账号字段，不再代表已接管账号的数据范围。角色绑定校验用户、角色、项目、站点属于同租户，站点属于指定项目；组合外键再次约束。所有者授予、降级、禁用、删除与密码重置受保护，至少保留一个启用所有者；授权替换在租户行锁内串行化。

这是对原 spec「迁移时一次性生成旧用户绑定」的实施细化：启动管理员可能晚于 Flyway，新用户兼容路径必须同时覆盖；故以显式接管标志区分兼容与最终授权，避免迁移后新增管理员没有授权，也避免撤权后旧角色复活。未来收缩旧角色前必须完成剩余兼容账号的显式接管。

## 发布开关

独立部署 `.env` 使用 `CONDUIT_AUTHORIZATION_MODE`，开发环境等价配置 `conduit.authorization.mode`：

- `shadow`（默认）：仍由旧角色放行，只比较新内核并记录拒绝差异，不装载 SQL 数据范围；用于切换前观察。不能把它当作新授权的安全回退。
- `enforce`：新权限码和 SQL 范围正式生效。SecurityConfig 保留登录、平台与租户粗边界；未知业务入口默认拒绝。
- `read-only`：保留新数据范围，拒绝业务写入；用于故障保护，不能回退到旧管理员全权。

先备份 PostgreSQL，再升级应用执行 V8；shadow 下校验存量用户兼容行为，检查日志 `Authorization shadow denied`。确认后改为 enforce 并重建 server 容器。需要保护时切 read-only 并重建 server。旧版应用回滚仅适用于仍为 shadow 且尚未依赖新授权的阶段；启用范围授权后禁止回退旧版本以免恢复全租户权限。新表和新字段保留，不执行破坏性 down migration。

本阶段权限每请求直接回源 PostgreSQL，未启用 Redis 权限缓存，不增加 Redis 前缀或 InfluxDB 组织标签。访问两个存储前先经 SQL 验证设备归属；遥测查询仍固定包含 tenant_id。后台接入不使用用户作用域，不改变设备鉴权与上报链路。一事务一租户断言保持原样。

本次业务表超过 10 张，已重新评估 RLS：继续采用可迁移的 MyBatis-Plus 强制租户/范围条件、受控系统 Mapper 与组合外键；不引入 PostgreSQL 专属 RLS。此边界约束应用访问路径，不承诺对持有数据库凭据的直连 SQL 提供范围隔离。业务 Mapper 的豁免由架构测试限定，接口权限登记由映射覆盖测试守护。

## API

| 方法 / 路径 | 语义 |
|---|---|
| GET /api/v1/authorization/me | 当前模式、有效绑定与权限并集 |
| GET /api/v1/roles | 当前租户角色定义与权限；新租户幂等补齐预置角色元数据 |
| GET /api/v1/roles/permissions | 稳定权限目录 |
| POST /api/v1/roles | 创建自定义角色 |
| PUT /api/v1/roles/{key} | 修改自定义角色及启用状态 |
| DELETE /api/v1/roles/{key} | 仅删除未绑定的自定义角色 |
| GET /api/v1/users/{username}/bindings | 用户的显式绑定；空列表可能仍处于兼容授权 |
| PUT /api/v1/users/{username}/bindings | 全量替换并接管账号，最多 100 条；重复/非法绑定整体拒绝 |
| GET /api/v1/projects/{code}/members | 此项目已显式绑定的成员 |
| GET /api/v1/projects/{code}/members/roles | 操作者在此项目可委派的角色 |
| GET /api/v1/projects/{code}/members/{username}/bindings | 目标在此项目的绑定 |
| PUT /api/v1/projects/{code}/members/{username}/bindings | 仅替换此项目绑定，最多 100 条 |

PUT 的条目为 `{roleKey, scopeType, projectCode, siteCode}`。TENANT 不指定项目/站点；PROJECT 只指定项目；SITE 必须指定匹配的项目与站点。角色/绑定管理需要租户级 role.manage，不能授予操作者没有的权限。授权变更记录 INFO（操作者、租户、目标用户、条数），不记录密码、密钥或请求体；完整审计在 B4 实施。

## 可复现演示

独立演示初始化脚本 `deploy/demo/authorization-demo.py` 通过正式 API 创建关系数据，避免在 Flyway 中嵌入可登录账号或绕过首次改密。V8 负责授权表结构和预置角色；演示脚本仅在显式 `--demo` 时执行，限定默认演示租户。首次新增账号先绑定范围，再完成初始密码修改；重跑不覆盖既有账号的密码、状态或人工授权，也不移动已有设备。遇到同编码对象的归属不符，明确报错并保留现场。

设置 `CONDUIT_DEMO_ADMIN_PASSWORD`（现有默认租户管理员密码）、`CONDUIT_DEMO_PASSWORD`（A/B/C 演示管理员）与 `CONDUIT_DEMO_INSPECTOR_PASSWORD`（自定义巡检员），按需设置 `CONDUIT_DEMO_ADMIN_USERNAME`，执行：

```sh
python3 deploy/demo/authorization-demo.py --demo --url http://127.0.0.1:8091 --verify
```

`--verify` 要求 enforce 模式，会实测 A 可写、B 写入 404、C 详情与写入 404、用户管理 403，并核对列表恰含 A/B。初始化本身也可在 shadow 期间先执行；不开 `--verify` 不代表完成权限验收。

- 演示账号：`rbac-demo`；首次初始化密码由 `CONDUIT_DEMO_PASSWORD` 指定，不在仓库内置；已有密码不重置。
- 扩展演示账号：`rbac-inspector`；`CUSTOM_INSPECTOR` 角色仅有设备读取与最新值、历史读取权限，由 `rbac-demo` 在项目 A 委派。登录密码由 `CONDUIT_DEMO_INSPECTOR_PASSWORD` 指定。A 设备可读不可写，B/C 不可见；已有账号或角色被人工调整时脚本不覆盖，验收会明确失败。
- 管理员入口：「用户 → rbac-demo → 资源权限」，可看到 A 的 PROJECT_ADMIN 与 B 的 VIEWER。
- 演示账号入口：「组织」能看到「权限演示 A（可写）」「权限演示 B（只读）」；「设备」有「权限演示设备 A/B」，A 有写按钮，B 仅查看。
- C 的项目/站点/资产/设备只供管理员查看，演示账号不可见，直接复制其 URL 返回 404。
- 脚本创建 1 客户、3 项目、3 站点、3 资产、1 产品、3 测点、3 设备、2 用户、1 自定义角色及 3 绑定；组织编码均以 `authz-demo` 开头。
- 动态遥测由现有多租户模拟器在发现新产品后生成；初始化后重启演示模拟器即可发现三台新设备，间隔仍为 `SIM_INTERVAL_MS`（默认 10000）。脚本不会伪造 Redis 在线状态、最近上报或历史数据。实时链路故障需单独处理，不能用静态写库掩盖。
