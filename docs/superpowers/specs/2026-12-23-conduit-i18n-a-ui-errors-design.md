# 国际化 A：界面与报错

- 日期：2026-12-23
- 状态：已实施（2026-12-23），全量回归通过（既有偶发用例单独重跑通过）、演示验收接口项与界面项通过，见 [测试报告](../../test-reports/2026-12-23-i18n-a.md)；实施计划 [`docs/superpowers/plans/2026-12-23-conduit-i18n-a-ui-errors.md`](../plans/2026-12-23-conduit-i18n-a-ui-errors.md)（含实施裁定）
- 前置：V0.7-A 开放 API 与接入中心（main `64817f9`）。
- 决定：所有者 2026-12-23「国际化作为 V0.7-A 之后紧接着的独立子项目」；同日确认按两期推进（A 界面与报错先做，B 邮件 / CSV / 报表 / 接入说明英文版后做）、只做中文与英文、语言选择存到账号。本文其余取舍为我的裁定（标「裁定」），汇总在第 11 节。

## 1. 目的

平台界面与报错全部写死中文：前端约 209 个含中文的非测试文件、2,450 行中文，后端约 400 处抛异常、只有部分带错误码，开放 API 的外部系统拿到的是中文报错。本期让界面可在中文 / 英文间切换，并建立全系统错误码目录：每个错误都带稳定错误码，后端按请求语言返回对应文字。

完成标准：切到英文后所有页面（含平台管理、登录、对话框、提示、校验、空状态、图表）无中文残留（用户录入的数据除外）；任何接口错误都带 `code`，`detail` 随请求语言为中文或英文；中文界面与现在逐字一致。

## 2. 范围

### 2.1 做

1. 前端接入 `vue-i18n`（精确版本 `11.5.3`，Composition API 模式 `legacy: false`），语言 `zh-CN`（缺省）与 `en`；全部界面文字抽成词条（菜单、路由标题与面包屑、浏览器标题、页面、表格列、按钮、对话框、确认框、`ElMessage` 提示、表单校验、空状态、枚举 / 状态标签、图表标题与图例、相对时间、接入中心的快速开始与标签名）。
2. Element Plus 组件语言（`el-config-provider` 的 `locale`：`zh-cn` / `en`）与 ECharts 随语言切换；日期、数字格式化不再写死 `'zh-CN'`，改用当前语言。
3. 语言切换：顶栏「外观设置」旁的语言菜单（中文 / English）、登录页右上角切换；登录后选择保存到账号（`app_user.locale`），未登录与保存前存本机偏好 `conduit.ui`。登录后以账号保存的语言为准（为空时沿用本机选择）。
4. 每个请求带 `Accept-Language`（当前界面语言）。
5. 后端错误码目录：所有 `ApiException` 都带稳定错误码与参数；`detail` 由 `MessageSource` 按请求语言（`Accept-Language`，支持 `zh-CN`、`en`，缺省 `zh-CN`）从目录生成。没有业务专用码的通用错误用状态默认码（`BAD_REQUEST`、`UNAUTHENTICATED`、`FORBIDDEN`、`NOT_FOUND`、`CONFLICT`、`TOO_MANY_REQUESTS`、`SERVICE_UNAVAILABLE`、`INTERNAL_ERROR`）。同时覆盖：Bean Validation 与请求体解析错误（`INVALID_REQUEST`，带字段 `path`）、Spring Security 的 401 / 403、权限网关、API 密钥过滤器、批量导入行错误与 `ItemErrorsException` 的逐条原因、数据库约束冲突兜底。
6. 前端错误展示统一：有 `code` 的响应直接显示后端 `detail`（已按语言生成、目录中的文字可信）；没有响应（网络断开）、无响应体的 5xx、动态导入失败等由前端词条兜底。各模块现有的「按码映射中文」函数（如 `apiKeyErrorMessage`）改为：码的文字以后端目录为准，模块只保留后端 `detail` 不含的上下文额外文字（如字段名前缀），并全部走词条（终审裁定的统一规则：显示后端 `detail`；`alarmErrorMessage` 不再按码另给文字；`apiKeyErrorMessage` 的字段名前缀只在 `detail` 未含该字段名时加）。懒加载页面失败由 `router.onError` 提示词条 `errors.chunkLoad`。
7. `GET /api/v1/auth/me` 返回 `locale`；`PUT /api/v1/me` 接受 `locale`（`zh-CN` / `en` / `null`，只在请求体带该字段时修改，同 `displayName` 规则；其他值 400 `INVALID_REQUEST`）。Flyway V32 只加 `app_user.locale varchar(8)`（可空，check 取值）。
8. 守护测试：前端扫描 `src` 下非测试的 `.vue` / `.ts`，去掉注释后不得出现中文（白名单：词条文件 `src/locales/zh-CN.ts`、接入中心导入的 Markdown；迁移期间另有一个逐批收紧的待迁移文件清单，最后一批完成时清空）；词条键在两种语言中完全一致、无空值。后端扫描 `src/main/java`：`ApiException` 的构造与工厂调用都必须带错误码（源码级检查测试）；`messages_zh_CN.properties` 与 `messages_en.properties` 键集合一致、每个用到的码都有文字。

### 2.2 不做（国际化 B）

已写入数据库的服务端中文（告警时间线备注如「重复开启已忽略」「手工关闭」「仍未达标（当日值 …）」、报表运行摘要、批量任务名称后缀「（批量 #id）」等，要改为存码与参数才能按语言显示，牵涉表结构与已有数据）；OpenAPI 文档的标签、操作说明与 schema 描述（接口文档页在英文界面下同样提示仅有中文）；邮件（告警、指派、邀请、报表）、CSV 导出与报表的表头和摘要、接入中心两份说明的英文版（英文界面下在说明顶部提示「This guide is currently available in Chinese only.」）、按语言的时间 / 数字格式之外的区域化（时区仍按现有规则）。用户录入的数据与演示数据名称不翻译。日志、注释、代码内的异常信息（不返回给调用方的）保持中文。

## 3. 方案

| 方案 | 取舍 |
|---|---|
| **A. 后端按码生成本地化 detail，前端直接显示（采用）** | 错误文字只有一份（后端目录），开放 API 的外部系统也得到英文；前端去掉大部分按码映射 |
| B. 后端保持中文 detail，前端按码翻译 | 外部系统仍只有中文；前后端两份文字必然漂移 |
| C. 前后端各自独立 | 最差，不考虑 |

界面词条：前端 `src/locales/zh-CN.ts`、`en.ts`（TypeScript 对象，按模块分组，键为点分路径），`zh-CN.ts` 为类型基准，`en.ts` 必须满足同一类型（编译期发现缺键）。后端目录：`messages_zh_CN.properties`、`messages_en.properties`（UTF-8），键 `error.<CODE>`，参数用 `{0}`、`{1}`。

## 4. 后端错误码细节

- 码与文字键分开（构建检查补充，裁定）：同一个码常对应多条不同提示（如 `INVALID_REQUEST` 有 25 处、`invalid(path, detail)` 类辅助方法约 126 处调用），码名又必须保持不变。因此 `ApiException` 带三样东西：返回给客户端的 `code`、目录键 `messageKey`（缺省为 `error.<CODE>`，同码多句时为 `error.<CODE>.<变体>`，变体用小驼峰英文，如 `error.INVALID_REQUEST.bodyEmpty`）与参数 `args`。新工厂 `ApiException.of(HttpStatus, String code)`、`ApiException.of(HttpStatus, String code, String variant, Object... args)` 及按状态的便捷方法（`badRequest`、`notFound`、`conflict`、`forbidden`、`unauthorized`、`unavailable` 的「码 + 变体 + 参数」重载）。迁移期间旧的「中文 detail」构造与工厂改名为 `legacy…` 并标 `@Deprecated`，全部抛出点迁完后删除（避免三字符串重载歧义）。`with(key, value)` 附加属性不变。异常的 `getMessage()` 为码、键与参数（供日志），不含本地化文字。转交其他异常的文字（如 `BatchJobService` 用 `e.getMessage()` 换码重抛）改为转交原异常的键与参数。
- 参数只放原始值（构建检查补充，裁定）：数字、Key、编码、用户录入的名称、标识符原样传入；需要翻译的句子片段（中文字段名、单位、枚举中文名、「、」连接的中文列表）一律写进目录句子本身——按字段 / 枚举拆成不同变体，或列表改为传标识符并以 `, ` 连接。不引入可再翻译的参数对象。
- 现有错误码一律保留原名（客户端与测试依赖）；没有码的抛出点按语义新建码（`<资源>_<原因>`，如 `SITE_NOT_FOUND`），通用的「资源不存在」用 `NOT_FOUND`。
- `GlobalExceptionHandler` 解析：`messageSource.getMessage("error." + code, args, locale)`；目录缺键时 `detail` 为码本身并记 WARN（每码每小时一次），不抛异常。`code` 永远写入 problem。MVC 层与过滤器层的错误响应内容类型一律 `application/problem+json;charset=UTF-8`（显式设置，不随 `Accept` 协商；终审修复）。
- 中文目录文字与现有 `detail` 逐字相同（含动态部分），保证中文界面与现有测试不变；英文为对应翻译。
- 过滤器层（Spring Security 入口点与拒绝处理、`PermissionGateFilter`、`PasswordChangeGateFilter`、`ApiKeyAuthFilter`、`ImpersonationLogFilter` 若有输出）同样按请求语言取目录文字（经共用的 `ProblemWriter`，取代 `SecurityConfig.writeProblem`）。
- 语言解析：`AcceptHeaderLocaleResolver`，支持 `zh-CN`、`en`，其他与缺省为 `zh-CN`；不读账号保存的语言（界面已按账号语言发送 `Accept-Language`；后台任务不涉及本期）。
- Bean Validation：注解上的中文 message 改为键（`{validation.xxx}`），`ValidationMessages` 走同一 `MessageSource`；内建约束（`@NotBlank`、`@Min` / `@Max`、`@Size`、`@Pattern` 等）同样写目录键，不用 Hibernate 自带消息包（它按 JVM 缺省语言回落，英文请求会拿到中文；终审修复）；请求体缺字段 / 类型不符 / JSON 无法解析统一 `INVALID_REQUEST`（带 `path`，现有严格读取器的 `UNKNOWN_FIELD` 不变）。
- 批量导入行错误、`ItemErrorsException`、批量操作结果中的 `reason` 码保持码不变；其中返回给界面的说明文字（如导入行的 `message`）按请求语言生成。

## 5. 前端细节

- `src/i18n/index.ts`：创建 i18n 实例、`setLocale(locale)`（切换 vue-i18n、`<html lang>`、Element Plus locale、ECharts、本机偏好、axios 默认 `Accept-Language`）。
- 词条组织：`common`（按钮、状态、空状态、确认）、`menu`、`route`（标题与面包屑）、`errors`（前端兜底）、各业务模块（`device`、`product`、`alarm` …）。插值用 `{name}`，复数用 vue-i18n 语法。
- 路由 `ROUTE_META` 的 `title` / 面包屑 `label` 改为词条键，渲染时翻译；浏览器标题「<页面> · Conduit」。
- 枚举标签（设备状态、告警级别 / 状态、任务状态、报表状态、指令状态等）集中在词条中，按枚举值取。
- 日期时间：现有 `RelativeTime` 与格式化函数改用 `Intl` + 当前语言；数字分隔符同理。
- 语言菜单：顶栏图标按钮（地球图标），下拉「中文」「English」；登录页同样；个人设置中显示当前语言（可改）。切换立即生效、不刷新页面；已登录时同时 `PUT /me` 保存，失败提示且保持已切换的界面语言。
- 测试：`vitest` 全局 setup 固定 `zh-CN`，现有断言不变；新增英文渲染用例（每个主要页面至少一个断言英文标题），守护测试见 2.1 第 8 条。

## 6. 数据库与接口

- Flyway V32：`alter table app_user add column locale varchar(8)` + `check (locale in ('zh-CN','en'))`；无演示数据（演示用户保持为空，跟随界面）。
- `AuthDtos` / `MeController`：`/auth/me` 视图加 `locale`；`PUT /me` 读 `locale`（只在出现时修改，显式 null 清除）。

## 7. 兼容性

- 错误响应：`code` 由「部分有」变为「全部有」；中文 `detail` 文字不变。外部集成按 `code` 判断的不受影响。
- 新增 `Accept-Language` 行为：不带该头的调用方（含现有脚本）得到中文，与现在一致。
- 部署：只改 server 与 web，一起升级；Flyway V32 只加列。回滚到 V32 之前：列留在库中不再使用。

## 8. 演示

- 不需要新的演示数据。演示：登录页切到 English → 登录 → 全部菜单与页面为英文；故意触发错误（如创建重名产品）看到英文提示；切回中文后与现在完全一致；`curl -H "Accept-Language: en"` 调开放接口得到英文 `detail`。自测写入 `docs/test-reports/2026-12-23-i18n-a.md`。

## 9. 测试

- 后端：`GlobalExceptionHandler` 中英文与缺键；过滤器层中英文；`ApiException` 源码检查；两个目录键一致；V32 与 `/me` locale；现有 IT 中文断言不变（全量回归）。
- 前端：守护测试；键一致；`setLocale` 全部副作用；语言菜单与保存失败；英文渲染用例；全量 `vitest` 与构建。

## 10. 已知限制

- 邮件、CSV、报表、接入说明仍为中文（国际化 B）。
- 后端只按 `Accept-Language` 选语言，不读账号保存值（后台任务在 B 期按收件人语言处理）。
- 告警时间线备注、报表摘要、批量后缀等已存库的服务端中文，以及接口文档页（OpenAPI）在英文界面下仍为中文（B 期）。
- 英文文案由我翻译，术语表随词条一起提交（`docs/reference/i18n-glossary.md`），后续可由所有者审校。
- Spring MVC 之外抛出的错误（过滤器里意外抛出的异常经 Servlet 容器转 `/error`）尚不带 `code`，记入 `docs/backlog.md`。

## 11. 裁定汇总

1. 后端为错误文字唯一来源，前端直接显示有码响应的 `detail`（方案 A）。
1a. 码与文字键分开（`error.<CODE>[.<变体>]`），码名不变（构建检查）。
1b. 参数只放原始值，需翻译的片段写进句子 / 拆变体（构建检查）。
1c. 已存库的服务端中文与 OpenAPI 文档英文化归 B 期（构建检查）。
2. `ApiException` 不再接受文字，只接受码与参数；中文目录与现有文字逐字相同。
3. 通用状态默认码八个（2.1 第 5 条）。
4. 语言解析只看 `Accept-Language`，缺省 `zh-CN`。
5. 前端词条为 TS 对象，`zh-CN` 为类型基准；守护测试阻止新增写死中文。
6. 语言菜单在顶栏与登录页；切换不刷新页面；保存失败不回滚界面语言。
7. 接入中心说明英文版、邮件、CSV、报表放到国际化 B；英文界面下说明顶部提示仅有中文版。
8. 英文翻译由我完成并附术语表。
