# 界面英文术语表（国际化 A）

前端词条 `conduit-ui/src/locales/en.ts` 与后端错误目录 `conduit-server/src/main/resources/i18n/messages_en.properties` 的英文用词以本表为准。新增模块时在对应分组追加本模块术语；与本表冲突的旧译法直接改掉。

状态：随国际化 A（2026-12-23）提交，英文由开发方翻译，**待所有者审校**；审校改动的术语须同时改两份英文（前端词条与后端目录）。国际化 B（2026-12-24：邮件、CSV / 报表、接入说明英文版、OpenAPI 文档）沿用本表，同样待审校。

约定：
- 界面名词首字母大写只用于标题、菜单与按钮（如 "Batch jobs"），句中一律小写（"the batch job was cancelled"）。
- 产品名 `Conduit IoT` 与协议、技术名词（MQTT、OTA、CSV、EMQX、InfluxDB、API）不翻译。
- 语言名称用自称：「中文」「English」，不随界面语言翻译（`src/i18n/languages.ts`）。
- 错误句式：「X 不存在」→ "X not found"；「…，请稍后重试」→ "…; please try again later"；分句用分号连接。
- 确认框按钮「确定 / 取消」→ "OK" / "Cancel"（与 Element Plus 英文语言包一致）。

## 核心术语

| 中文 | English | 说明 |
|---|---|---|
| 产品 | Product | |
| 物模型 | Thing model | |
| 属性（物模型） | Property | 不用 attribute |
| 服务（物模型） | Service | |
| 设备 | Device | |
| 设备 Key | Device key | |
| 网关 | Gateway | |
| 子设备 | Sub-device | 带连字符 |
| 直连 | Direct | 接入方式 |
| 影子 / 设备影子 | Device shadow | 句中可简称 shadow |
| 期望值 | Desired value | 复数 desired values |
| 指令 | Command | |
| 参数 | Parameter | |
| 租户 | Tenant | |
| 项目 | Project | |
| 站点 | Site | |
| 资产 | Asset | |
| 客户 | Customer | |
| 告警 | Alarm | 不用 alert |
| 规则 | Rule | |
| 批量任务 | Batch job | 同一上下文内可简称 job |
| 来源任务 | Source job | |
| 目标设备 | Target devices | |
| 固件 | Firmware | |
| 固件包 | Firmware package | |
| 固件文件 | Firmware file | |
| OTA 升级 | OTA upgrade | |
| 校验值 | Checksum | |
| 签名算法 | Signature algorithm | |
| 轮换密钥 | Rotate secret | 名词 secret rotation，简称 rotation |
| 密钥（设备） | Secret | |
| 退役 | Retire | 状态「已退役」为 Retired |
| 在线状态 | Online status | |
| 调整归属 | Reassign | |
| 仪表盘 | Dashboard | |
| 组件（仪表盘） | Widget | |
| 布局 | Layout | |
| 报表 | Report | |
| 报表计划 | Report schedule | |
| 报表运行 | Report run | |
| 另填邮箱 | Extra email addresses | |
| 发送时间 | Send time | |
| API 密钥 | API key | |
| 平台密钥 | platform key | 平台管理员创建、只能调平台接口 |
| 死信 | Dead letter | |
| 代入租户 | Enter tenant | 动作（按钮、接口）用 Enter tenant；代入期间的状态说明用「operating (this / another) tenant」，如提示条 "Operating tenant X as platform admin"（2026-12-24 所有者确认）；不用 impersonate |
| 退出租户 | Exit tenant | |
| 规则引擎 | Rules engine | 界面与接口文档用此名；代码与设计文档中的组件名仍为「规则运行时」 |
| 数据推送 | Data push | 菜单与标题 Data Push；推送记录 Deliveries，签名密钥 Signing secret，接收方 receiver |
| 配置导入导出 | Import and export configuration | 菜单为 Import and export；结果 新建 New、更新 Update、保留现有 Kept、不变 Unchanged、有问题 Problem |
| 事件推送 / 数据转发 | Event push / Data forwarding | 数据推送页的两个标签；一个转发 data forward，转发记录 Batches，积压 waiting，送达 delivered |
| 数据重放 | Data replay | |
| 接入中心 | Access center | |

## 产品、物模型与固件

| 中文 | English | 说明 |
|---|---|---|
| 节点类型 | Node type | Direct device / Gateway |
| 直连设备（节点类型） | Direct device | |
| 标识（属性 / 服务 / 参数） | Identifier | |
| 数据类型 | Data type | Float / Integer / Boolean / Text / Enum |
| 枚举项 | Enum item | |
| 小数位数 | Decimals | |
| 可写 | Writable | |
| 输入参数 | Input parameters | |
| 厂商签名 | Vendor signature | |
| 固件版本 | Firmware version | 设备列表列与设备详情；固件包列表与上传表单内单称 Version |
| 结果未知 | Result unknown | |

## 身份与权限

| 中文 | English |
|---|---|
| 用户 | User |
| 角色 | Role |
| 平台管理员 | Platform admin |
| 租户管理员 | Tenant admin |
| 租户所有者 | Tenant owner |
| 授权 / 绑定 | Binding |
| 范围 | Scope |
| 邀请 | Invitation |
| 显示名 | Display name |
| 兼容账号 | Legacy account |
| 默认租户 | Default tenant |
| 刷新令牌 | Refresh token |

## 遥测与规则运行时

| 中文 | English |
|---|---|
| 解码器 | Codec |
| 时序库 | Time-series database |
| 指派人 | Assignee |
| 自检计数 | Self-check count |
| 总线布局 | Bus layout |
| 布局切换 | Layout switch |
| 流 | Stream |
| 存档 | Checkpoint |
| 保留窗口 | Retention window |

## 界面通用

| 中文 | English |
|---|---|
| 确定 | OK |
| 取消 | Cancel |
| 保存 | Save |
| 关闭 | Close |
| 重试 | Retry |
| 暂无数据 | No data |
| 语言 | Language |

## 设备列表、导入与连接

| 中文 | English | 说明 |
|---|---|---|
| 接入方式 | Access | 设备列表列与筛选；值 Direct / Via gateway / Gateway |
| 经网关（无权查看） | Via gateway (no access) | |
| 最后上报 | Last report | |
| 批量导入 | Bulk import | 对话框标题 Import devices |
| 连接参数 | Connection parameters | |
| 绑定 / 解绑（子设备） | Bind / Unbind | |


## 设备详情

| 中文 | English | 说明 |
|---|---|---|
| 最新值 | Latest values | 标签页 |
| 凭据 | Credentials | 标签页 |
| 测点 | Property | 与物模型属性同词 |
| 采样时间 | Sampled at | |
| 指令记录 | Command history | |
| 回执（指令 / 设备） | Reply / Device reply | |
| 重新下发 | Resend | 影子 |
| 待同步 / 已同步 | Pending sync / Synced | 影子 |
| 在线轮换 | Rotate online | 按钮 |
| 组织归属 | Organization assignment | |
| 聚合粒度 | Granularity | 历史导出 |

## 资产、组织与仪表盘

| 中文 | English | 说明 |
|---|---|---|
| 组织（页面） | Organization | 页头；菜单与面包屑为 Projects & Sites |
| 全租户 | Entire tenant | 组织范围选项 |
| 数值列 | Value columns | 资产工作台设备表 |
| 整理（仪表盘） | Tidy up | 编辑器按钮 |
| 大屏 | Screen | 仪表盘大屏模式 |
| 看板 | Dashboard | 与仪表盘同词 |
| 组件类型 | Value / Gauge / Line / Bar chart / Device status / Device table / Alarm list / Text | 数值 / 仪表 / 折线 / 柱状图 / 设备状态 / 设备表 / 告警列表 / 文本 |
| 紧急 / 重要 / 次要 | Critical / Major / Minor | 告警级别 |
| 阈值 | Threshold | |
| 量程 | Range | 仪表组件 |
| 属性列 | Properties | 设备表组件 |

## 告警与规则

| 中文 | English | 说明 |
|---|---|---|
| 告警中心 / 规则管理 | Alarm Center / Alarm Rules | 页面标题与菜单 |
| 确认（告警） | Acknowledge | 状态「已确认」Acknowledged，未确认 Not acknowledged |
| 待确认 | Unacknowledged | 告警状态 |
| 指派 / 取消指派 | Assign / Unassign | |
| 手工关闭 | Closed manually | |
| 重新打开 | Reopen | |
| 阈值持续 / 离线超时 / 按日累计 | Threshold duration / Offline timeout / Daily total | 规则类型 |
| 恢复持续 | Recovery duration | 规则参数 |
| 通知记录 | Notifications | |
| 合并通知 | Digest notification | |

## 批量任务、报表与导出

| 中文 | English | 说明 |
|---|---|---|
| 灰度首批 | First batch (canary) | 状态原因中简称 canary |
| 失败率阈值 | Failure threshold | |
| 执行速率 | Execution rate | |
| 单台有效期 | Per-device validity | |
| 明细原因 | Item reason | 原因码不变，界面渲染时翻译 |
| 负责人（报表） | Owner | |
| 收件人 | Recipients | |
| 周期（报表） | Period | |
| 运行记录 | Run history | |
| 立即运行 | Run now | |
| 日报 / 周报 / 月报 | Daily / Weekly / Monthly | |
| 待发送 | Pending delivery | 运行状态 |
| 导出上限 | Export limit | |

## 平台、用户与接入

| 中文 | English | 说明 |
|---|---|---|
| 扩容（流） | Scale out | |
| 积压 | Lag | |
| 限流 | Rate limit | 单位 req/s |
| 吊销 | Revoke | 状态 Revoked |
| 兼容角色 | Legacy role | |
| 接入说明 | Integration guide | |
| 累计死信 | Total dead letters | |
