/** 与服务端 REST 接口对应的数据类型（响应视图与请求体），字段含义以服务端 DTO 为准。 */

export interface PageView<T> {
  items: T[]
  total: number
  page: number
  size: number
}

/** 角色：平台管理员（不属于任何租户）、租户管理员、只读用户 */
export type Role = 'PLATFORM_ADMIN' | 'TENANT_ADMIN' | 'TENANT_VIEWER'

/** 租户内用户可以使用的角色 */
export type TenantRole = 'TENANT_ADMIN' | 'TENANT_VIEWER'

/** 用户与租户的状态：ACTIVE 启用；DISABLED 对用户是禁用、对租户是停用 */
export type AccountStatus = 'ACTIVE' | 'DISABLED'

/**
 * 当前用户（登录、刷新、进入/退出租户、修改密码的响应，以及 GET /auth/me）。
 * role 为有效角色（平台管理员代入租户时为 TENANT_ADMIN）；tenantCode/tenantName 对未代入的平台管理员为 null；
 * impersonatedBy 为代入的平台管理员用户名，未代入为 null。
 */
export interface UserView {
  username: string
  displayName: string | null
  role: Role
  tenantCode: string | null
  tenantName: string | null
  mustChangePassword: boolean
  impersonatedBy: string | null
  permissions?: string[] | null
  tenantPermissions?: string[] | null
  authorizationEnforced?: boolean
  /** 告警邮件收件地址；未填为 null（旧服务端不返回时为 undefined） */
  email?: string | null
  /** 是否接收告警邮件（缺省按开启） */
  alarmEmailEnabled?: boolean
  /** 账号保存的界面语言；未设置为 null（旧服务端不返回时为 undefined）。登录、刷新后非空即应用到界面 */
  locale?: 'zh-CN' | 'en' | null
}

export interface TokenResponse {
  accessToken: string
  expiresIn: number
  user: UserView
}

/** 产品；deviceCount 为设备数，onlineCount 为在线设备数（服务端 Redis 不可用时为 null，显示「—」） */
/** 产品节点类型（V0.4-D）：DIRECT 直连设备（缺省）、GATEWAY 网关；产品下已有设备后不能修改 */
export type NodeType = 'DIRECT' | 'GATEWAY'

/** 接入协议（V1.1-D）：MODBUS、OPCUA 由现场采集程序读取，其余由设备自己连平台 */
export type AccessProtocol = 'MQTT' | 'HTTP' | 'COAP' | 'LWM2M' | 'MODBUS' | 'OPCUA'

export interface ProductView {
  productKey: string
  name: string
  description: string | null
  codec: string
  nodeType: NodeType
  /** 产品上选的接入协议；网关固定为 MQTT */
  protocol: AccessProtocol
  /** 用 HTTP 上报的设备多久没有上报算离线（分钟，V1.1-A） */
  httpOfflineMinutes: number
  propertyCount: number
  deviceCount: number
  onlineCount: number | null
  createdAt: string
}

export interface SaveProductRequest {
  name: string
  description: string | null
  /** 新建时缺省为 standard-json；修改时不传则保持不变 */
  codec?: string
  /** 节点类型；新建缺省 DIRECT，修改时不传则保持不变，已有设备的产品改变返回 409 NODE_TYPE_LOCKED */
  nodeType?: NodeType
  /** 接入协议；新建缺省 MQTT，修改时不传则保持不变，还有采集点表时不能改（409） */
  protocol?: AccessProtocol
  /** 用 HTTP 上报的设备多久没有上报算离线（分钟，1～1440）；新建缺省 10，修改时不传则保持不变 */
  httpOfflineMinutes?: number
}

export interface CodecView {
  name: string
  displayName: string
}

export type DataType = 'DOUBLE' | 'INT' | 'BOOL' | 'TEXT' | 'ENUM'

export interface EnumItem {
  value: number
  label: string
}

export interface PropertyRequest {
  identifier: string
  name: string
  dataType: DataType
  unit: string | null
  minValue: number | null
  maxValue: number | null
  decimals: number | null
  enumItems: EnumItem[] | null
  description: string | null
  /** 是否可写（设备影子可设置期望值）；省略时新增为 false、修改与导入合并保持原值 */
  writable?: boolean
  /** 计算字段的公式；null 或省略为设备上报（修改与导入合并时省略保持原值） */
  expression?: string | null
}

/** 计算字段试算请求：用这台设备最近一次上报的值算一遍 */
export interface FormulaPreviewRequest {
  expression: string
  decimals: number | null
  deviceKey: string
}

/** 试算结果；value 为 null 表示这次上报算不出（缺测点、除以 0），ts 为 null 表示设备还没报过这些测点 */
export interface FormulaPreview {
  value: number | null
  ts: number | null
  inputs: { identifier: string; value: number | boolean | null }[]
}

export interface PropertyView extends PropertyRequest {
  writable: boolean
  createdAt: string
  updatedAt: string
}

export interface ThingModelDocument {
  properties: PropertyRequest[]
}

export type ImportMode = 'merge' | 'replace'

/** 服务输入参数（与服务端 ServiceParam 一致）；约束字段含义与属性相同 */
export interface ServiceParam {
  identifier: string
  name: string
  dataType: DataType
  /** 下发时是否必填 */
  required: boolean
  min: number | null
  max: number | null
  /** 小数位数，仅 DOUBLE 使用 */
  decimals: number | null
  /** 枚举项，仅 ENUM 使用 */
  enumItems: EnumItem[] | null
  unit: string | null
}

/** 服务定义的新增、修改请求（与服务端 ServiceRequest 一致）；timeoutSeconds 5～60 */
export interface ServiceRequest {
  identifier: string
  name: string
  description: string | null
  inputParams: ServiceParam[]
  timeoutSeconds: number
}

/** 服务定义 */
export interface ServiceView extends ServiceRequest {
  createdAt: string
  updatedAt: string
}

/** 指令状态（spec 5.3） */
export type CommandStatus = 'PENDING' | 'SENT' | 'SUCCEEDED' | 'FAILED' | 'TIMED_OUT' | 'NOT_SENT'

/** 指令记录（与服务端 CommandView 一致）；时间为 ISO 字符串 */
export interface CommandView {
  id: string
  service: string
  /** 服务当前的显示名称；服务定义已删除时为 null */
  serviceName: string | null
  params: Record<string, unknown>
  status: CommandStatus
  /** NOT_SENT / TIMED_OUT 的原因 */
  failureReason: string | null
  createdByName: string | null
  /** 是否由代入租户的平台管理员发起 */
  impersonated: boolean
  createdAt: string
  sentAt: string | null
  finishedAt: string | null
  expiresAt: string | null
  /** 设备回执码；0 成功，-1 设备判定已过期未执行，未回执为 null */
  replyCode: number | null
  replyMessage: string | null
  replyData: unknown
  /** 回执在超时或判定未发送之后才到 */
  lateReply: boolean
}

/** 设备状态；RETIRED 为已退役（V0.4-B，不可逆，只能查看与删除） */
export type DeviceStatus = 'ENABLED' | 'DISABLED' | 'RETIRED'

export interface DeviceView {
  permissions?: string[] | null
  deviceKey: string
  name: string
  productKey: string
  status: DeviceStatus
  online: boolean
  lastReportAt: number | null
  createdAt: string
  /** 当前密钥生效时刻（创建、导入、重置、轮换完成时写；V0.4-B） */
  secretUpdatedAt?: string | null
  /** 进行中的在线轮换（PENDING / ACKED），没有为 null（V0.4-B） */
  activeRotation?: ActiveRotationView | null
  /** 设备最近上报的固件版本，未上报为 null（V0.4-C） */
  firmwareVersion?: string | null
  /** 固件版本最近一次变化的时刻（同版本的重复上报不更新；V0.4-C） */
  firmwareChangedAt?: string | null
  /** 进行中的固件升级（NOTIFIED / IN_PROGRESS），没有为 null（V0.4-C） */
  activeUpgrade?: ActiveUpgradeView | null
  /** 所属网关的 deviceKey，直连设备为 null（V0.4-D） */
  gatewayKey?: string | null
  /** 所属网关的名称，同 gatewayKey */
  gatewayName?: string | null
  /** 在线来源：direct（设备自己连 MQTT）或 gateway:{网关 deviceKey}（经网关）；离线或没有记录为 null（V0.4-D） */
  onlineVia?: string | null
  /** 最近一次实际用的接入协议，离线后保留，从没连过为 null（V1.1-D） */
  protocol?: AccessProtocol | null
  /** 产品上选的接入协议（V1.1-D） */
  productProtocol?: AccessProtocol
  /** 是否绑定了网关，不按授权范围过滤：为 true 而 gatewayKey 为空表示网关不在调用者范围内（V0.4-D） */
  hasGateway?: boolean
  /** 所属站点编码与名称（V0.6-A，列表按页批量取回：站点、资产各一次批量查询） */
  siteCode?: string | null
  siteName?: string | null
  /** 所属资产编码与名称，不挂资产为 null（V0.6-A） */
  assetCode?: string | null
  assetName?: string | null
}

/* ---------- OTA 固件升级（V0.4-C，与服务端 OtaDtos 一致） ---------- */

/** 固件包视图（不含文件内容）；sha256 为小写十六进制 */
export interface FirmwarePackageView {
  id: number
  version: string
  fileName: string
  /** 字节数 */
  size: number
  sha256: string
  sign: string | null
  signAlg: string | null
  description: string | null
  createdByName: string | null
  createdAt: string
}

/** 选中即上传的暂存结果：文件已在服务端，尚未保存为固件包 */
export interface FirmwareStagingView {
  /** 暂存 id，保存时作为 stagingId 提交 */
  id: number
  fileName: string
  /** 字节数 */
  size: number
  /** 服务端计算的 SHA-256（小写十六进制） */
  sha256: string
}

/** 保存固件包的表单字段（空串视为未填） */
export interface FirmwareUploadFields {
  version: string
  sha256: string
  sign: string
  signAlg: string
  description: string
}

/** 升级状态：已通知 / 升级中 / 成功 / 失败 / 结果未知 / 已取消 */
export type UpgradeState = 'NOTIFIED' | 'IN_PROGRESS' | 'SUCCEEDED' | 'FAILED' | 'TIMED_OUT' | 'CANCELLED'
/** 设备上报的升级步骤 */
export type UpgradeStep = 'DOWNLOADING' | 'VERIFYING' | 'INSTALLING' | 'FAILED'

/** 设备视图里「进行中的升级」摘要 */
export interface ActiveUpgradeView {
  id: string
  targetVersion: string
  state: 'NOTIFIED' | 'IN_PROGRESS'
  step: UpgradeStep | null
  percent: number | null
  expiresAt: string
}

/** 一次升级的记录；不含令牌。reason：SUPERSEDED / RETIRED / DISABLED / DISPATCH_FAILED / NO_ACK / NO_RESULT，人工取消为 null */
export interface UpgradeView {
  id: string
  fromVersion: string | null
  targetVersion: string
  /** 包删除后为 null */
  packageId: number | null
  state: UpgradeState
  step: UpgradeStep | null
  percent: number | null
  reason: string | null
  /** 设备报失败时的 code / message */
  deviceCode: number | null
  deviceMessage: string | null
  /** 结果未知之后被设备上报的目标版本改写为成功 */
  lateResult: boolean
  /** 发起人快照；批量为「用户名（批量 #id）」 */
  createdByName: string | null
  batchJobId: number | null
  createdAt: string
  progressAt: string | null
  finishedAt: string | null
  expiresAt: string | null
}

/** 发起单台升级的请求体；timeoutMinutes 5～1440，缺省 60 */
export interface IssueUpgradeRequest {
  packageId: number
  timeoutMinutes: number
}

/* ---------- 设备开通与凭据（V0.4-B，与服务端 DeviceImportDtos / CredentialDtos 一致） ---------- */

/** 在线轮换状态：等待确认 / 已保存待重连 / 已完成 / 设备拒绝 / 已过期 / 已取消 / 已被取代 */
export type RotationState = 'PENDING' | 'ACKED' | 'COMPLETED' | 'REJECTED' | 'EXPIRED' | 'CANCELLED' | 'SUPERSEDED'

/** 设备视图里「进行中的轮换」摘要 */
export interface ActiveRotationView {
  id: string
  state: 'PENDING' | 'ACKED'
  expiresAt: string
}

/** 一次轮换的记录；不含任何密钥材料。reason：DISPATCH_FAILED / RESET / RETIRED / DISABLED / NO_ACK / NO_RECONNECT */
export interface RotationView {
  id: string
  state: RotationState
  reason: string | null
  /** 设备确认里的 code，未确认为 null */
  deviceCode: number | null
  deviceMessage: string | null
  /** 发起人快照；批量为「用户名（批量 #id）」 */
  createdByName: string | null
  batchJobId: number | null
  createdAt: string
  ackedAt: string | null
  completedAt: string | null
  expiresAt: string | null
}

/** 导入的行错误：row 为文件行号（表头为第 1 行），column 为列名 */
export interface ImportRowError {
  row: number
  column: string
  message: string
}

/** 导入预览的一行解析结果；deviceKey 为 null 表示由平台生成 */
export interface ImportPreviewRow {
  row: number
  name: string
  siteCode: string | null
  assetCode: string | null
  deviceKey: string | null
  /** 导入即绑定的网关 Key，没有填写为 null（V0.4-D） */
  gatewayKey?: string | null
}

/** 导入预览（dryRun）结果 */
export interface ImportPreview {
  total: number
  valid: number
  errors: ImportRowError[]
  /** 前 20 行解析结果 */
  preview: ImportPreviewRow[]
}

/** 导入创建的一台设备；deviceSecret 为明文密钥，只在提交响应中出现这一次 */
export interface CreatedDevice {
  deviceKey: string
  name: string
  siteCode: string | null
  assetCode: string | null
  deviceSecret: string
}

/** 导入提交结果（201） */
export interface ImportResult {
  created: number
  devices: CreatedDevice[]
}

export interface DeviceCreated {
  device: DeviceView
  deviceSecret: string
}

export interface SecretView {
  deviceKey: string
  deviceSecret: string
}

export interface PointView {
  identifier: string
  /** 物模型中的显示名称；未定义时为 null */
  name: string | null
  value: number | string | boolean
  ts: number
  unit: string | null
  decimals: number | null
  /** 枚举值对应的名称；非枚举或未定义时为 null */
  enumLabel: string | null
}

export interface LatestView {
  deviceKey: string
  values: PointView[]
}

/** 历史曲线模式：RAW 原始点；AGG 每桶平均/最小/最大；LAST 每桶最后一个值 */
export type HistoryMode = 'RAW' | 'AGG' | 'LAST'

/** 一个点：RAW/LAST 为 [ts, value]，AGG 为 [ts, avg, min, max]；ts 为毫秒（聚合时为桶起点） */
export type HistoryPoint = (number | boolean | null)[]

/** 一个测点的历史曲线；name/unit/decimals/enumItems 在物模型未定义时为 null */
export interface SeriesView {
  identifier: string
  name: string | null
  /** 物模型类型；无物模型时按列类型；列也不存在时为 null */
  dataType: DataType | null
  unit: string | null
  decimals: number | null
  enumItems: EnumItem[] | null
  mode: HistoryMode
  points: HistoryPoint[]
}

/** 历史查询结果；所有曲线同一模式，series 顺序与请求一致 */
export interface HistoryView {
  deviceKey: string
  from: number
  to: number
  /** 聚合桶宽（毫秒），原始模式为 null */
  bucketMs: number | null
  series: SeriesView[]
}

/** 死信统计：条数与按原因（服务端 DeadReason 名称）分组的条数 */
export interface DeadSummary {
  total: number
  byReason: Record<string, number>
}

/** 最近上报的设备；lastReportAt 为毫秒 */
export interface RecentDevice {
  deviceKey: string
  name: string
  productKey: string | null
  productName: string | null
  lastReportAt: number
}

/** 单个产品的设备统计；onlineCount 在服务端 Redis 不可用时为 null */
export interface ProductStat {
  productKey: string
  name: string
  deviceCount: number
  onlineCount: number | null
}

/** 首页总览（按当前租户）；onlineCount、deadLastHour 在服务端 Redis 不可用时为 null，recentDevices 此时为空 */
export interface OverviewView {
  productCount: number
  propertyCount: number
  deviceCount: number
  enabledCount: number
  disabledCount: number
  onlineCount: number | null
  deadLastHour: DeadSummary | null
  recentDevices: RecentDevice[]
  products: ProductStat[]
}

/** 平台概况里「设备最多的租户」的一项；onlineCount 在服务端 Redis 不可用时为 null */
export interface TenantStat {
  code: string
  name: string
  deviceCount: number
  onlineCount: number | null
}

/** 平台概况（GET /platform/overview）；userCount 为租户用户数（不含平台管理员），topTenants 最多 5 个 */
export interface PlatformOverview {
  tenantCount: number
  activeTenantCount: number
  disabledTenantCount: number
  userCount: number
  productCount: number
  deviceCount: number
  onlineCount: number | null
  topTenants: TenantStat[]
  throughput: ThroughputView
}

/**
 * 入库吞吐：全部存活 server 实例合计（Redis 不可用时退回单个实例的口径）。
 * ingestTps / peakTps 在采样不足（全部实例都刚启动、不到两个采样周期）时为 null，
 * 表示「还不知道」，与真实的 0（确实没有流量）是两回事，界面上必须区分显示。
 */
export interface ThroughputView {
  /** 最近 windowSeconds 秒的平均入库条数/秒；未知为 null */
  ingestTps: number | null
  /** 全集群历史最高速率，存 Redis 保留 24 小时、重启不归零（Redis 不可用时为单个实例）；未知为 null */
  peakTps: number | null
  /** 各存活实例本次启动以来累计写入时序库的属性消息条数之和（实例重启后回落） */
  ingestTotal: number
  /** 各存活实例本次启动以来累计死信条数之和（口径同上） */
  deadTotal: number
  /** 速率的统计窗口长度（秒） */
  windowSeconds: number
}

/** 租户（平台租户列表项与操作结果）；adminCount 含已禁用的租户管理员 */
export interface TenantView {
  code: string
  name: string
  status: AccountStatus
  adminCount: number
  userCount: number
  productCount: number
  deviceCount: number
  onlineCount: number | null
  createdAt: string
}

/** 租户列表查询：分页 + 可选的关键字（名称或编码）与状态 */
export interface TenantQuery {
  keyword?: string
  status?: AccountStatus
  page: number
  size: number
}

/** 新租户的首个管理员（首次登录须修改密码） */
export interface TenantAdminAccount {
  username: string
  displayName: string | null
  password: string
}

/** 新建租户：编码（创建后不可改）、名称与首个管理员 */
export interface CreateTenantRequest {
  code: string
  name: string
  admin: TenantAdminAccount
}

/** 修改租户名称 */
export interface UpdateTenantRequest {
  name: string
}

/** 租户用户（用户管理列表项，以及平台查看某租户的用户） */
export interface TenantUserView {
  username: string
  displayName: string | null
  role: TenantRole
  status: AccountStatus
  mustChangePassword: boolean
  createdAt: string
  /** 告警邮件收件地址；未填为 null */
  email?: string | null
  /** 是否接收告警邮件（本人在个人设置里改） */
  alarmEmailEnabled?: boolean
}

/** 用户列表查询：分页 + 可选的关键字（用户名或显示名称）、角色与状态 */
export interface UserQuery {
  keyword?: string
  role?: TenantRole
  status?: AccountStatus
  page: number
  size: number
}

/** 新建租户用户；password 为初始密码（首次登录须修改） */
export interface CreateUserRequest {
  username: string
  displayName: string | null
  role: TenantRole
  password: string
}

/** 修改租户用户的显示名称与角色 */
export interface UpdateUserRequest {
  displayName: string | null
  role: TenantRole
  /** 告警邮箱：出现才修改，null 清除；不带该字段保持原值 */
  email?: string | null
}

/** 修改自己的显示名称（null 或空白即清除） */
export interface UpdateMeRequest {
  /** 只在出现时修改（null 或空白清除） */
  displayName?: string | null
  /** 只在出现时修改（null 清除） */
  email?: string | null
  /** 告警邮件开关；不带表示不改 */
  alarmEmailEnabled?: boolean
  /** 界面语言：只在出现时修改（null 清除） */
  locale?: 'zh-CN' | 'en' | null
}

/** 修改自己的密码 */
export interface ChangePasswordRequest {
  oldPassword: string
  newPassword: string
}

/** 遥测重放任务状态；NONE 表示从未提交过任务 */
export type ReplayState = 'NONE' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'

/**
 * 遥测重放任务状态。除 state 外的字段在从未提交过任务时不返回，因此都是可选的；
 * finishedAt 与 error 只在任务结束（成功、失败、取消）后才有，运行中不返回。
 * scanned 为读出的条目数，written 为成功写入时序库的条数，skipped 为跳过的条数，rejected 为物模型全部测点被拒的条数。
 */
export interface ReplayStatus {
  state: ReplayState
  from?: number
  to?: number
  startedAt?: number
  finishedAt?: number
  scanned?: number
  written?: number
  skipped?: number
  rejected?: number
  error?: string
}

/** 提交重放：毫秒时间范围，左闭右开，跨度不超过 6 小时 */
export interface ReplayRequest {
  from: number
  to: number
}

/** 总线布局与切换状态（规则运行时）；prev* 与 sealedAt 等只在扩容切换期间有值，时间为毫秒时间戳 */
export interface RuntimeLayout {
  epoch: number
  streams: number
  prevEpoch: number | null
  prevStreams: number | null
  switchedAt: number
  sealedAt: number | null
  prevDeleteAfter: number | null
  lateEpochEntries: number
}

/** 一条流的状态；没有持有者时 owner 为 null，还没有存档时积压、窗口、存档时刻与状态大小为 null */
export interface RuntimeStream {
  epoch: number
  index: number
  owner: string | null
  lagMs: number | null
  windowMs: number | null
  lagRatio: number | null
  checkpointAt: number | null
  slots: number
  stateBytes: number | null
}

/** 存活的规则运行时实例 */
export interface RuntimeInstance {
  instanceId: string
  heartbeatAt: number
  heldStreams: number
}

/** 规则运行时状态总览；布局尚未初始化时 layout 为 null */
export interface RulesRuntimeStatus {
  layout: RuntimeLayout | null
  streams: RuntimeStream[]
  instances: RuntimeInstance[]
}

/** 设备自检计数（取自存档，最多落后一个存档间隔） */
export interface DeviceCounter {
  deviceKey: string
  messages: number
  rawProperties: number
  dedupProperties: number
  maxTs: number | null
  connects: number
  disconnects: number
  updatedAt: number
}

export type OrganizationStatus = 'ACTIVE' | 'DISABLED'
export interface CustomerView { permissions?: string[] | null; code: string; name: string; status: OrganizationStatus; createdAt: string }
export interface ProjectView { permissions?: string[] | null; code: string; name: string; customerCode: string | null; status: OrganizationStatus; systemDefault: boolean; createdAt: string }
export interface SiteView { permissions?: string[] | null; code: string; name: string; projectCode: string; timezone: string; status: OrganizationStatus; systemDefault: boolean; createdAt: string }
export interface AssetView { permissions?: string[] | null; code: string; name: string; siteCode: string; parentCode: string | null; type: string | null; status: OrganizationStatus; createdAt: string }
export interface DeviceAssignmentView { deviceKey: string; siteCode: string; assetCode: string | null }

/* ---------- 组织树与范围（V0.6-A spec 3.1、3.5，与服务端 OrganizationTreeDtos 一致） ---------- */

/** 组织树节点类型 */
export type OrgNodeType = 'PROJECT' | 'SITE' | 'ASSET'

/**
 * 组织树节点。占位项目（只因其下站点可见才出现）accessible 为 false，只有编码与名称：
 * status、isDefault 缺省，deviceCount / directDeviceCount 为 null；界面上不可选、只能展开。
 */
export interface OrgTreeNode {
  type: OrgNodeType
  code: string
  name: string
  /** 调用者能否按本节点筛选；只有占位项目为 false */
  accessible: boolean
  /** 资产类型，只有资产才有 */
  assetType?: string | null
  status?: string | null
  /** 是否默认项目 / 默认站点；资产与占位项目为 null */
  isDefault?: boolean | null
  /** 含全部后代的设备数（只算调用者有 device.read 的设备，含停用与退役）；占位项目为 null */
  deviceCount: number | null
  /** 直接挂在本节点的设备数（站点 = 不挂资产的设备，项目恒为 0）；占位项目为 null */
  directDeviceCount: number | null
  children: OrgTreeNode[]
}

/** 整棵组织树；nodeCount 为全部节点数（含占位项目） */
export interface OrgTreeView {
  nodes: OrgTreeNode[]
  nodeCount: number
}

/** 组织对象引用：全租户 {type:'TENANT'}（无 code），其余按编码引用 */
export interface OrgRef {
  type: 'TENANT' | OrgNodeType
  code?: string
}

/** 批量调整归属的请求（spec 3.4）：assetCode 为空 = 挂在站点、不挂资产 */
export interface AssignBatchRequest {
  deviceKeys: string[]
  siteCode: string
  assetCode?: string | null
}

/** 批量调整归属的结果：已在目标位置的计为未变化 */
export interface AssignBatchResult {
  changed: number
  unchanged: number
}

/** 批量调整归属 400 ASSIGNMENT_INVALID 的逐台错误 */
export interface AssignmentError {
  deviceKey: string
  code: 'DEVICE_NOT_FOUND' | 'DEVICE_RETIRED' | string
}

/** 范围设备统计（spec 4.2）；Redis 不可用时 online / offline 为 null（显示「—」） */
export interface DeviceStatsView {
  total: number
  enabled: number
  disabled: number
  retired: number
  online: number | null
  offline: number | null
}

/* ---------- 多设备最新值（V0.6-A spec 4.1，与服务端 LatestBatchDtos 一致） ---------- */

/** 批量最新值请求的一项：一台设备与 1～16 个属性标识 */
export interface LatestBatchItem {
  deviceKey: string
  properties: string[]
}

/**
 * 一个属性的最新值：value / ts 为 null = 未上报（不补 0）。物模型外的属性返回 Redis 原值，
 * name 为标识本身，unit / decimals / type / enumLabel 为 null。
 */
export interface LatestBatchValue {
  identifier: string
  name: string
  value: number | string | boolean | null
  ts: number | null
  unit: string | null
  decimals: number | null
  type: 'DOUBLE' | 'INT' | 'BOOL' | 'TEXT' | 'ENUM' | null
  enumLabel: string | null
}

/** 一台设备的最新值；online 没有在线状态记录为 false */
export interface LatestBatchDevice {
  deviceKey: string
  deviceName: string
  online: boolean
  values: LatestBatchValue[]
}

/** 批量最新值响应：missing 为查不到的设备（不存在、其他租户、无权一律在此，不区分） */
export interface LatestBatchView {
  items: LatestBatchDevice[]
  missing: string[]
}

/* ---------- 设备影子（V0.4-A2，与服务端 ShadowDtos 一致） ---------- */

/** 单个期望属性的同步状态 */
export type ShadowPropertyState = 'NOT_WRITABLE' | 'REJECTED' | 'SYNCED' | 'PENDING'
/** 待同步的原因 */
export type ShadowPendingReason = 'DEVICE_OFFLINE' | 'AWAITING_ACK' | 'VALUE_MISMATCH'
/** 整台设备的影子状态；EMPTY 表示没有需要同步的期望值 */
export type ShadowStatus = 'SYNCED' | 'PENDING' | 'REJECTED' | 'EMPTY'
/** 修改 / 重新下发后的下发结果；GET 时为 null */
export type ShadowDispatch = 'SENT' | 'DEVICE_OFFLINE' | 'RETRY_PENDING' | 'UNCHANGED' | 'SUPERSEDED'

/** 属性的物模型定义（供「设置期望值」选择与生成输入控件） */
export interface ShadowPropertyDef {
  id: string
  name: string
  type: DataType
  unit: string | null
  min: number | null
  max: number | null
  decimals: number | null
  enumItems: EnumItem[]
}

/** 设备最近一次拒绝；property 为导致拒绝的属性标识（可空） */
export interface ShadowRejection {
  version: number
  code: number
  message: string | null
  property: string | null
  at: string
}

/** 一个期望属性行；reported / reportedTs / state / reason 在没有读最新值权限时为 null */
export interface ShadowRow extends Omit<ShadowPropertyDef, 'name' | 'type'> {
  /** 名称与类型：属性已从物模型删除时为 null */
  name: string | null
  type: DataType | null
  writable: boolean
  desired: unknown
  desiredVersion: number
  updatedAt: number
  updatedBy: string | null
  reported: unknown
  reportedTs: number | null
  state: ShadowPropertyState | null
  reason: ShadowPendingReason | null
}

/** 设备影子视图（GET 与修改 / 重新下发的响应） */
export interface ShadowView {
  version: number
  ackedVersion: number
  ackedAt: string | null
  rejection: ShadowRejection | null
  lastSentVersion: number | null
  lastSentAt: string | null
  sendAttempts: number
  online: boolean
  reportedVisible: boolean
  status: ShadowStatus | null
  reason: ShadowPendingReason | null
  properties: ShadowRow[]
  available: ShadowPropertyDef[]
  dispatch: ShadowDispatch | null
}

/** 修改期望值请求：值为 null 表示清除该属性的期望值 */
export interface PatchDesiredRequest {
  desired: Record<string, unknown>
  expectedVersion?: number
}

/* ---------- 批量任务（V0.4-A3，与服务端 BatchJobDtos 一致） ---------- */

/** 批量任务类型：设期望值（A2 影子）/ 调用服务（A1 指令）/ 轮换密钥（V0.4-B 在线轮换）/ 升级固件（V0.4-C OTA） */
export type BatchJobType = 'SET_DESIRED' | 'INVOKE_SERVICE' | 'ROTATE_SECRET' | 'UPGRADE_FIRMWARE'
/** 任务状态；CREATED 只是数据库瞬态，界面不会遇到 */
export type BatchJobState = 'CREATED' | 'RUNNING' | 'PAUSED' | 'COMPLETED' | 'CANCELLED' | 'EXPIRED'
/** 暂停原因：手动 / 灰度首批结束 / 失败率超阈值 / 执行身份已无权限 / 固件包已删除（V0.4-C） */
export type BatchPauseReason = 'MANUAL' | 'CANARY' | 'THRESHOLD' | 'PERMISSION' | 'PACKAGE_DELETED'
/** 设备执行状态 */
export type BatchItemState = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED' | 'UNKNOWN'

/** 圈选范围：项目 / 站点 / 资产至多选一个（用编码），或以来源任务的失败 / 未知设备为目标 */
export interface BatchTargetRequest {
  projectCode?: string | null
  siteCode?: string | null
  assetCode?: string | null
  fromJobId?: number | null
  states?: BatchItemState[] | null
}

/** 圈选预览请求；type 决定圈选用哪个权限点（ROTATE_SECRET 为 device.secret.rotate，其余为 device.command），缺省按 SET_DESIRED */
export interface BatchPreviewRequest {
  productKey: string
  target: BatchTargetRequest
  type?: BatchJobType
}

/** 圈选预览中的一台设备；online 为 null 表示在线状态读取失败 */
export interface BatchDeviceBrief {
  deviceKey: string
  name: string
  online: boolean | null
}

export interface BatchPreviewView {
  count: number
  sample: BatchDeviceBrief[]
}

/**
 * 创建请求；payload：SET_DESIRED 为 {desired:{…}}，INVOKE_SERVICE 为 {service, params}，ROTATE_SECRET 为 {}，
 * UPGRADE_FIRMWARE 为 {packageId, timeoutMinutes}
 */
export interface CreateBatchJobRequest {
  name: string
  type: BatchJobType
  productKey: string
  target: BatchTargetRequest
  payload: Record<string, unknown>
  rate: number
  maxInFlight?: number
  canarySize: number
  failureThreshold: number
  deadlineHours: number
}

/** 各状态台数，之和等于 total */
export interface BatchCounts {
  total: number
  pending: number
  running: number
  succeeded: number
  failed: number
  skipped: number
  unknown: number
}

/** 任务视图；permissions 在细粒度授权下给出调用者对该任务范围的 batch.* 权限，其余模式为 null */
export interface BatchJobView {
  id: number
  name: string
  type: BatchJobType
  productKey: string
  productName: string | null
  /** 圈选快照，仅展示：{type, projectName, siteName, assetName, fromJobId …} */
  target: Record<string, unknown> | null
  payload: {
    desired?: Record<string, unknown>
    service?: string
    params?: Record<string, unknown>
    packageId?: number
    timeoutMinutes?: number
  } | null
  rate: number
  maxInFlight: number
  canarySize: number
  failureThreshold: number
  minSamplesForThreshold: number
  deadline: string
  trackingUntil: string | null
  state: BatchJobState
  pauseReason: BatchPauseReason | null
  counts: BatchCounts
  createdByName: string | null
  impersonated: boolean
  resumedByName: string | null
  resumedAt: string | null
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  /** 灰度暂停时首批中「等上线」且未结束的台数（其余状态为 0）；这些设备在 running 中，不计入 pending */
  waitingOnline: number
  /** 阈值判断样本：与服务端同一口径，只含上次「继续」之后结束的设备 */
  thresholdSample: BatchThresholdSample
  permissions?: string[] | null
  /** UPGRADE_FIRMWARE 的目标固件版本；包已删除或其他类型为 null */
  targetVersion?: string | null
}

/**
 * 阈值判断样本（与服务端 ThresholdSample.of 同一口径）：finished 为上次继续之后新结束的台数（成功 + 失败 + 结果未知总量的增量，
 * 结果未知被事后改写不算新样本）；failed 为失败数的增量，不超过 finished
 */
export interface BatchThresholdSample {
  finished: number
  failed: number
}

/** 设备执行记录；refId 为指令 id（INVOKE_SERVICE）、影子版本（SET_DESIRED）、轮换 id（ROTATE_SECRET）或升级 id（UPGRADE_FIRMWARE） */
export interface BatchItemView {
  seq: number
  deviceKey: string
  deviceName: string | null
  deviceDeleted: boolean
  state: BatchItemState
  reason: string | null
  detail: string | null
  refId: string | null
  attempts: number
  waitingOnline: boolean
  nextAttemptAt: string | null
  startedAt: string | null
  finishedAt: string | null
}

/** 设备的 MQTT 连接参数。host 为 null 表示与网页同一主机；端口为 null 表示部署方没有提供该方式。 */
export interface DeviceConnection {
  host: string | null
  port: number | null
  tlsPort: number | null
  /** CoAP 端口（V1.1-D），地址与网页相同；null 表示部署方没有打开 */
  coapPort: number | null
  coapTlsPort: number | null
}
