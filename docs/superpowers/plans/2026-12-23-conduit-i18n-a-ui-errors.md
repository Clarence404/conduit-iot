# 国际化 A（界面与报错）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 界面可在中文 / 英文间切换（选择存到账号），并建立全系统错误码目录：每个接口错误都带稳定 `code`，`detail` 由后端按 `Accept-Language` 从目录生成；中文界面与中文报错与现在逐字一致。

**Architecture:** 后端 `ApiException` 只携带码、目录键与原始参数，`ErrorMessages` 经 `MessageSource`（`i18n/messages_zh_CN.properties` / `messages_en.properties`）按 `ConduitLocaleResolver` 解析出的语言生成 `detail`，MVC 层由 `GlobalExceptionHandler`、过滤器层由 `ProblemWriter` 共用；行错误 / 逐项错误用 `LocalizedMessage` 在序列化时本地化。前端 `vue-i18n` 词条 `src/locales/zh-CN.ts`（类型基准）与 `en.ts`，`setLocale` 统一切换 vue-i18n、`<html lang>`、Element Plus、ECharts、本机偏好与 axios `Accept-Language`；有码的错误直接显示后端 `detail`。两端各有守护测试阻止新增写死中文，迁移期间用逐批收紧的待迁移清单。

**Tech Stack:** Java 21、Spring Boot 3.5、Spring `MessageSource` / `LocaleResolver`、Hibernate Validator、Flyway、Testcontainers；Vue 3 + TypeScript + Element Plus 2.11.1 + ECharts 6.1.0、`vue-i18n` 11.5.3、Vitest。

**Spec:** `docs/superpowers/specs/2026-12-23-conduit-i18n-a-ui-errors-design.md`（权威，含第 4、2.2、10、11 节的「构建检查补充」裁定；本计划与它冲突时以 spec 为准，计划内的补充裁定见文末「spec 缺口与实施裁定」）。

## Global Constraints

- 语言只有 `zh-CN`（缺省）与 `en`。后端只看 `Accept-Language`：主语言为 `en` 的（`en`、`en-US`、`en-GB;q=0.8` 为首选时）→ `en`，其他一切（缺失、`zh-TW`、`fr`、乱写）→ `zh-CN`；不读账号保存值。
- 错误码一律保留原名；没有码的抛出点按语义新建 `<资源>_<原因>`（如 `SITE_NOT_FOUND`），通用「资源不存在」用 `NOT_FOUND`。状态默认码八个：`BAD_REQUEST`、`UNAUTHENTICATED`、`FORBIDDEN`、`NOT_FOUND`、`CONFLICT`、`TOO_MANY_REQUESTS`、`SERVICE_UNAVAILABLE`、`INTERNAL_ERROR`；`code` 永远写入 problem。
- 目录键：`error.<CODE>`（单句）或 `error.<CODE>.<变体>`（同码多句，变体小驼峰英文，如 `error.INVALID_REQUEST.bodyEmpty`）；行 / 逐项说明 `message.<区域>.<变体>`；Bean Validation `validation.<名称>`。参数 `{0}`、`{1}`。
- 参数只放原始值（数字、Key、编码、用户录入的名称、标识符）；需翻译的片段写进句子或拆变体；不引入可再翻译的参数对象。数字参数按 `String.valueOf` 输出（不加千分位），集合参数中文以「、」、英文以「, 」连接。
- 中文目录文字与迁移前 `detail` **逐字相同**（含动态部分）；英文为对应翻译，用词以 `docs/reference/i18n-glossary.md` 为准，不含中文。
- 两个目录文件 UTF-8、键集合一致、无空值、同键占位符集合一致；`MessageSource` 始终按 MessageFormat 处理，文本中的单引号一律写成 `''`。
- 缺键：`detail` 为码本身并记 WARN（每码每小时一次），不抛异常。异常 `getMessage()` 为「码 键 参数」，不含本地化文字。
- `vue-i18n` 精确版本 `11.5.3`，`legacy: false`；Element Plus locale `zh-cn` / `en` 经 `el-config-provider`；日期 / 数字 / 相对时间用 `Intl` + 当前语言，不再写死 `'zh-CN'`。
- 偏好存 `localStorage` 的 `conduit.ui`（新增字段 `locale`）；登录后以账号 `locale` 为准（为空沿用本机）；切换立即生效不刷新；已登录时同时 `PUT /api/v1/me {locale}`，失败提示且保持已切换的界面语言。
- 英文界面下接入中心两份说明与接口文档标签顶部提示 `This guide is currently available in Chinese only.`（中文界面不显示）。
- 不做（国际化 B）：已存库的服务端中文（告警时间线备注、报表摘要、批量后缀）、OpenAPI 文档、邮件、CSV / 报表表头与摘要、接入说明英文版；用户录入与演示数据、日志、注释、不返回调用方的异常信息保持中文。
- Flyway V32 只加 `app_user.locale varchar(8)` + check `('zh-CN','en')`，无演示数据。
- 中文注释（类 Javadoc / TS 文件头 / Vue `<script setup>` 顶部、重点方法）；SLF4J 参数化。
- 提交信息 Conventional Commits、中文，**不加任何 AI 署名行**；不提交 IP、本机路径、口令、token。
- 命令：
  - IT（测试机）：`bash <sdd-workspace>/ci129.sh -pl conduit-server -am verify -Dit.test=<类,类> -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false`，下文简写「IT：`<类,类>`」。
  - 单测（本机）：`mvn -B -o -pl conduit-server -am test -Dtest=<类,类> -Dsurefire.failIfNoSpecifiedTests=false`，简写「单测：`<类,类>`」。
  - 前端：`cd conduit-ui && npx vitest run <文件…>`、`npm run build`。

## Review Focus

1. 新码泄露存在性：enforce 下「范围外」与「不存在」原本同为 404 同一句中文，迁移时若分别建码（如一处 `DEVICE_NOT_FOUND`、一处 `NOT_FOUND`）外部就能探测资源是否存在——Task 4 `outOfScopeAndMissingIdentical`、Task 5 / 7 同名测试（code 与 detail 都相同）。
2. 原本无码的异常获得新码后改变批量任务结果：`BatchJobRound.payloadReason` / `rejectedByCall` 与 `BatchJobService` 的 `INVALID_PAYLOAD` 换码按「有无 code」分支，新码会让明细原因与接口错误码变样——Task 6 `payloadReasonUnchangedForNewlyCodedErrors`。
3. 模块级常量冻结语言：`const LABELS = { ENABLED: t(...) }` 在导入时求值，切到英文后仍是中文——Task 9 `labelsFollowLocaleAfterImport`，Task 10～17 守护测试之外由各自的英文渲染用例覆盖。
4. 编程式 `ElMessageBox.confirm` 不在 `el-config-provider` 之内，英文界面下按钮仍为「确定 / 取消」——Task 10 `confirmActionButtonsInEnglish`（25 处调用统一改用 `confirmAction`，守护测试禁止直接 `ElMessageBox.confirm`）。
5. MessageFormat 吞单引号与数字千分位：英文 `can't`、中文「上限 10000」经格式化变成 `cant` / `10,000`——Task 1 `apostrophesEscaped` 与 `numbersNotGrouped`，Task 8 `exportTooLargeNumbersVerbatim`。

---

### Task 1: 后端错误目录核心（ApiException、MessageSource、语言解析、统一异常处理）

**Files:**
- Modify: `conduit-server/src/main/java/dev/conduit/server/web/ApiException.java`、`web/GlobalExceptionHandler.java`
- Create: `web/ErrorMessages.java`、`web/ConduitLocaleResolver.java`、`config/I18nConfig.java`、`conduit-server/src/main/resources/i18n/messages_zh_CN.properties`、`i18n/messages_en.properties`
- Modify（机械改名）：`src/main/java` 与 `src/test/java` 下全部 `new ApiException(` / `ApiException.badRequest|unauthorized|notFound|conflict|unavailable(` 调用 → `legacy…`；`authorization/AuthorizationService.forbidden()` 同
- Modify: `product/ProductDtos.java`（`nodeType` 的 `@Pattern` message 改为 `{validation.product.nodeType}`）
- Test: `web/GlobalExceptionHandlerTest.java`（MockMvc 独立装配测试控制器）、`web/ConduitLocaleResolverTest.java`、`web/MessageCatalogTest.java`、`web/ApiExceptionUsageTest.java`

**Interfaces:**
- Produces:
  - `ApiException`：私有构造；`static ApiException of(HttpStatus status, String code)`；`static ApiException of(HttpStatus status, String code, String variant, Object... args)`（`variant` 为 null 时键为 `error.<CODE>`）；便捷方法 `badRequest`、`notFound`、`conflict`、`forbidden`、`unauthorized`、`unavailable`，各有 `(String code)` 与 `(String code, String variant, Object... args)` 两个重载；`static ApiException recode(ApiException source, HttpStatus status, String code)`（沿用 source 的键与参数、换状态与码）；访问器 `status()`、`code()`（非空）、`messageKey()`、`args()`（`Object[]` 拷贝）、`legacyDetail()`（新 API 为 null）；`with(key, value)` 不变。迁移期：`@Deprecated static legacy(HttpStatus, String detail)`、`legacy(HttpStatus, String detail, String code)`、`legacyBadRequest|legacyUnauthorized|legacyNotFound|legacyConflict|legacyUnavailable(String detail)`。
  - `ErrorMessages`（`@Component`，`MessageSource` + `Clock`）：`String resolve(String code, String key, Object[] args, Locale locale)`（缺键返回 code、WARN 每码每小时一次；参数先经 `normalizeArgs`）；`static Object[] normalizeArgs(Object[] args, Locale locale)`（`Number` → `String.valueOf`，`Collection` → 中文「、」/英文「, 」连接，其余原样）；`ProblemDetail problem(ApiException e, Locale locale)`（legacy 时 detail 原样）；`ProblemDetail problem(HttpStatus status, String code, String variant, Object[] args, Locale locale)`；`static String defaultCode(HttpStatusCode status)`（八个默认码 + 405 `METHOD_NOT_ALLOWED`、406 `NOT_ACCEPTABLE`、413 `PAYLOAD_TOO_LARGE`、415 `UNSUPPORTED_MEDIA_TYPE`，其余 `HTTP_<状态码>`，后者键为 `error.HTTP_ERROR`「请求失败（{0}）」）。
  - `ConduitLocaleResolver implements LocaleResolver`：`static final Locale ZH_CN = Locale.SIMPLIFIED_CHINESE`、`static final Locale EN = Locale.ENGLISH`；`resolveLocale` 按 `request.getLocales()` 的首个条目判断（Global Constraints）；`setLocale` 抛 `UnsupportedOperationException`。注册为名为 `localeResolver` 的 Bean。
  - `I18nConfig`：`ResourceBundleMessageSource messageSource()`（basename `i18n/messages`、UTF-8、`fallbackToSystemLocale=false`、`alwaysUseMessageFormat=true`、无缺省 locale）；`LocalValidatorFactoryBean defaultValidator(MessageSource)`（`setValidationMessageSource`）。
- 目录首批内容（中英文均在本任务写入）：八个默认码 + 四个附加状态码 + `error.HTTP_ERROR`；`error.CONFLICT.integrity`「操作与现有数据冲突」/ "The operation conflicts with existing data"、`error.CONFLICT.duplicate`「资源已存在」/ "Resource already exists"；`error.FILE_TOO_LARGE.multipart`「上传文件过大：固件包不能超过 64 MiB，CSV 不能超过 1 MiB」/ "Upload too large: firmware packages are limited to 64 MiB and CSV files to 1 MiB"；`error.INVALID_REQUEST.field`「{0}：{1}」/ "{0}: {1}"、`.bodyUnreadable`「请求体格式不正确」/ "Malformed request body"、`.fieldType`「{0} 的类型不正确」/ "{0} has an invalid type"、`.paramMissing`「缺少参数 {0}」/ "Missing parameter {0}"、`.paramType`「参数 {0} 的值不合法」/ "Invalid value for parameter {0}"；`validation.product.nodeType`「nodeType 只能是 DIRECT 或 GATEWAY」/ "nodeType must be DIRECT or GATEWAY"。默认码英文：BAD_REQUEST "Invalid request"、UNAUTHENTICATED "Not authenticated or session expired"、FORBIDDEN "Permission denied"、NOT_FOUND "Resource not found"、CONFLICT "The operation conflicts with existing data"、TOO_MANY_REQUESTS "Too many requests"、SERVICE_UNAVAILABLE "Service temporarily unavailable, please retry later"、INTERNAL_ERROR "Internal server error"；中文 UNAUTHENTICATED「未认证或登录已过期」、FORBIDDEN「无权限」、NOT_FOUND「资源不存在」、CONFLICT「操作与现有数据冲突」沿用现有文字，其余「请求不合法」「请求过于频繁」「服务暂不可用，请稍后重试」「服务器内部错误」。

- [ ] **Step 1: 写失败测试**
  - `ConduitLocaleResolverTest`：无头 / `zh-CN` / `zh-TW` / `fr` / `xx-!!` → `ZH_CN`；`en`、`en-US`、`en-GB,zh;q=0.5` → `EN`；`zh-CN,en;q=0.9` → `ZH_CN`。
  - `GlobalExceptionHandlerTest`（测试控制器分别抛出各类异常）：`apiExceptionZhAndEn`（`ApiException.conflict("DEMO_CODE")`；测试装配的 `ErrorMessages` 用「正式目录 + `StaticMessageSource` 测试键」，测试键不进正式目录，中英文 detail 各自正确、`code = DEMO_CODE`）；`variantAndArgs`（变体与两参数）；`missingKeyFallsBackToCode`（未登记的码 → `detail == code`、只记一条 WARN：同码连抛两次日志仅一行）；`legacyDetailVerbatim`（legacy 中文 detail 在 `Accept-Language: en` 下仍原样、无码时 `code = CONFLICT`）；`propertiesKept`（`with("version", 3)` 仍写入）；`integrityAndDuplicate`（`DataIntegrityViolationException` → 409 `CONFLICT`「操作与现有数据冲突」、`DuplicateKeyException` → 409 `CONFLICT`「资源已存在」，英文同上）；`multipartTooLarge`（400 `FILE_TOO_LARGE`）；`beanValidation`（`@NotBlank username` 为空 → 400 `INVALID_REQUEST`、`path = "username"`，zh detail 以 `username：` 开头且含「不能为空」，en 以 `username: ` 开头且含 "must not be blank"）；`customValidationMessageLocalized`（`nodeType = "X"` → en "nodeType: nodeType must be DIRECT or GATEWAY"）；`unreadableBody`（非 JSON → `INVALID_REQUEST`「请求体格式不正确」；字段类型不符 → `path` 为字段名、变体 `fieldType`）；`missingAndMistypedParam`（`paramMissing` / `paramType`，`path` 为参数名）；`springDefaultsGetCodes`（405 → `METHOD_NOT_ALLOWED`、未映射路径 → 404 `NOT_FOUND`，detail 本地化）；`unexpectedException`（`IllegalStateException` → 500 `INTERNAL_ERROR`，不暴露异常文本）；`securityExceptionsRethrown`（处理器内抛 `AccessDeniedException` 不被兜底为 500）。
  - `MessageCatalogTest`：`sameKeys`、`noBlankValues`、`englishHasNoCjk`、`placeholdersMatch`（同键 `{n}` 集合相同）、`apostrophesEscaped`（原文每个 `'` 都成对出现，且 `new MessageFormat(v).format(样例参数)` 不丢字符：结果去掉参数后等于原文把 `''` 换成 `'`）、`numbersNotGrouped`（`ErrorMessages.normalizeArgs(new Object[]{10000}, ZH_CN)` 后格式化得「10000」）、`listsJoinedByLocale`（`List.of("a","b")` → 「a、b」/「a, b」）。
  - `ApiExceptionUsageTest`（逐文件扫描 `src/main/java`）：`noLegacyOutsideAllowlist`（`legacy` 工厂只出现在 `PENDING` 清单内的文件）；`noDirectConstruction`（`new ApiException(` 只在 `ApiException.java`）；`noChineseCodeArgument`（新工厂的码 / 变体字面量不含中文、符合 `^[A-Z][A-Z0-9_]*$` / `^[a-z][A-Za-z0-9]*$`）；`everyLiteralCodeHasText`（形如 `ApiException.xxx(…"CODE"[, "variant"]` 的字面量在 zh 目录中有对应键）；`pendingListHasNoStaleEntries`（清单中的文件仍存在且确实含 legacy 调用——迁移完的文件必须从清单移除）。`PENDING` 为 `Set<String>`（相对 `src/main/java/dev/conduit/server/` 的路径），本任务按机械改名后的实际结果填入。
- [ ] **Step 2: 运行确认失败**：单测 `GlobalExceptionHandlerTest,ConduitLocaleResolverTest,MessageCatalogTest,ApiExceptionUsageTest`，期望编译失败。
- [ ] **Step 3: 实现**
  - 机械改名先行（只改名、不改文字），编译通过后再改 `ApiException` 构造为私有。
  - `GlobalExceptionHandler`：`handleApi(ApiException, Locale)`（Locale 参数由 Spring 注入）、`ItemErrorsException` 与 `ImportInvalidException` 暂保持现状（Task 2 改）；覆盖 `handleExceptionInternal`：body 为 `ProblemDetail` 且无 `code` 时补 `defaultCode` 并以目录文字替换 detail；覆盖 `handleMethodArgumentNotValid`、`handleHandlerMethodValidationException`、`handleHttpMessageNotReadable`（沿 `MismatchedInputException.getPath()` 取字段路径，用 `.` 连接）、`handleMissingServletRequestParameter`、`handleTypeMismatch`；`@ExceptionHandler(Exception.class)` 兜底 500（记 ERROR，`AuthenticationException` / `AccessDeniedException` / 响应已提交时原样重抛）。`handleLayoutConflict` 保持调用 `RulesRuntimeService.conflict`（Task 7 迁移）。
  - `ErrorMessages` 的 WARN 节流用 `ConcurrentHashMap<String, Long>` + 注入的 `Clock`。
- [ ] **Step 4: 运行通过**：上述单测；IT：`ProductApiIT,ThingModelApiIT,MeApiIT,DashboardApiIT,PermissionMatrixIT`（中文 `detail` 断言不变）。
- [ ] **Step 5: 提交** `feat(i18n): 后端错误码目录、按 Accept-Language 生成 detail 与统一异常处理`

### Task 2: 过滤器层 ProblemWriter 与可本地化的行 / 逐项说明

**Files:**
- Create: `web/ProblemWriter.java`、`web/LocalizedMessage.java`、`web/LocalizedMessageModule.java`
- Modify: `auth/SecurityConfig.java`（删除静态 `writeProblem`，入口点 / 拒绝处理改用 `ProblemWriter`）、`auth/PasswordChangeGateFilter.java`、`authorization/PermissionGateFilter.java`（第 86 行附近直接写 problem 处）、`apikey/ApiKeyAuthFilter.java`（构造器追加 `ProblemWriter`，五处写出改为码）、`web/ItemErrorsException.java`、`device/imports/DeviceImportDtos.java`（`RowError.message` 改为 `LocalizedMessage`）、`device/imports/ImportInvalidException.java`、`web/GlobalExceptionHandler.java`、目录两文件
- Test: `web/ProblemWriterTest.java`、`web/LocalizedMessageModuleTest.java`、扩展 `auth/AuthIT.java`、`apikey/ApiKeyAuthIT.java`

**Interfaces:**
- Consumes: Task 1 `ErrorMessages`、`ConduitLocaleResolver`、`ApiException`。
- Produces:
  - `ProblemWriter`（`@Component`，`ObjectMapper` + `ErrorMessages` + `LocaleResolver`）：`void write(HttpServletRequest req, HttpServletResponse res, HttpStatus status, String code)`；`void write(HttpServletRequest req, HttpServletResponse res, HttpStatus status, String code, String variant, Object... args)`；`void write(HttpServletRequest req, HttpServletResponse res, ApiException e)`；`application/problem+json; charset=UTF-8`。
  - `record LocalizedMessage(String key, List<Object> args)`：`static LocalizedMessage of(String key, Object... args)`；JSON 中序列化为按 `LocaleContextHolder.getLocale()` 解析后的字符串。
  - `LocalizedMessageModule extends SimpleModule`（`@Component`，Spring Boot 自动注册进 `ObjectMapper`），内含用 `ErrorMessages` 解析的序列化器（缺键输出键名）。
  - `ItemErrorsException(String code, String variant, Object[] args, List<ItemError> errors)`；`record ItemError(String identifier, LocalizedMessage message)`。
  - `RowError(int row, String column, LocalizedMessage message)`；`ImportInvalidException` 的 detail 改为 `error.IMPORT_INVALID`（文字取现有 detail）。
  - 本任务新增目录键：过滤器现有文字（`PASSWORD_CHANGE_REQUIRED`「请先修改密码」/ "Please change your password first"；`API_KEY_INVALID`「API 密钥无效、已吊销或已过期」/ "API key is invalid, revoked or expired"；`API_KEY_PATH_NOT_ALLOWED`、`API_KEY_READ_ONLY`、`RATE_LIMITED`「请求过于频繁」/ "Too many requests"，以及 `ApiKeyAuthFilter` 503 一处，文字逐字取自现有代码）。
- [ ] **Step 1: 写失败测试**
  - `ProblemWriterTest`：`writesLocalizedProblem`（`Accept-Language: en` → 英文 detail、`code`、状态与内容类型）；`writesApiException`。
  - `LocalizedMessageModuleTest`：`LocaleContextHolder` 设 `EN` / `ZH_CN` 时同一 `RowError` 序列化出不同 `message`，字段形状仍为 `{row, column, message}`；`ItemError` 为 `{identifier, message}`。
  - `AuthIT`：`unauthenticatedEnglish`（无令牌 `GET /api/v1/devices` + `Accept-Language: en` → 401 `UNAUTHENTICATED` "Not authenticated or session expired"；无头仍为「未认证或登录已过期」）；`forbiddenEnglish`（只读用户写请求 → 403 `FORBIDDEN` "Permission denied"）；`passwordChangeEnglish`。
  - `ApiKeyAuthIT`：`invalidKeyEnglish`（401 `API_KEY_INVALID` 英文）。
- [ ] **Step 2: 运行确认失败**：单测 `ProblemWriterTest,LocalizedMessageModuleTest`；IT：`AuthIT,ApiKeyAuthIT`。
- [ ] **Step 3: 实现**：`ApiKeyAuthFilter` 在 `SecurityConfig` 中 `new` 时传入 `ProblemWriter`（经 `securityFilterChain` 方法参数注入）；现有构造 `ItemError` / `RowError` 的调用点在本任务只机械改成 `LocalizedMessage.of("message.legacy", 原中文)` 并登记 `message.legacy={0}`——**不得**保留到 Task 4 / 5 之后（Task 8 删除该键，`MessageCatalogTest` 届时断言不存在）。
- [ ] **Step 4: 运行通过**；回归 IT：`PermissionMatrixIT,SessionIT,AuthorizationReadOnlyIT,DeviceImportApiIT,ThingModelApiIT,ApiRateLimitIT`。
- [ ] **Step 5: 提交** `feat(i18n): 过滤器层按语言输出 problem，行错误与逐项错误可本地化`

### Task 3: 迁移身份与租户相关抛出点，账号语言 V32

**Files:**
- Create: `conduit-server/src/main/resources/db/migration/V32__user_locale.sql`
- Modify（迁移）：`auth/**`、`user/**`、`tenant/**`、`platform/**`、`apikey/**`、`authorization/**`、`metrics/**`、`mqttauth/**`、`bootstrap/**` 中全部 legacy 调用；`auth/AuthDtos.java`（`UserView` 加 `String locale`；`UpdateMeRequest` 加 `locale` 与 `localePresent()`）、`auth/MeService.java`、`auth/AuthController.java`（`/auth/me`、登录 / 刷新响应带 `locale`）、`user/AppUser.java`（`locale`）、目录两文件、`ApiExceptionUsageTest.PENDING`（移除这些包）
- Test: 扩展 `auth/MeApiIT.java`、`apikey/MyApiKeyApiIT.java`、`auth/AccountPoliciesTest.java`

**Interfaces:**
- Consumes: Task 1 工厂与目录约定。
- Produces: `UserView.locale`（`"zh-CN"` / `"en"` / null）；`PUT /api/v1/me` 的 `locale`（只在出现时修改，显式 null 清除，其他值 400 `INVALID_REQUEST`、`path = "locale"`，变体 `locale`「语言只能是 zh-CN 或 en」/ "locale must be zh-CN or en"）；`AuthorizationService.forbidden()` 返回 `ApiException.forbidden("FORBIDDEN")`。
- [ ] **Step 1: 写失败测试**
  - `MeApiIT`：`localeRoundTrip`（`PUT /me {"locale":"en"}` → 200、`GET /auth/me` 的 `locale = "en"`；只改 `displayName` 时 `locale` 不变；`{"locale":null}` 清除；`"fr"` → 400 `INVALID_REQUEST`、`path = locale`）；`loginReturnsLocale`（登录响应 `user.locale` 与库中一致）；`dbCheckRejectsOther`（直接 SQL 写 `'fr'` 被 check 拒绝）。
  - `MyApiKeyApiIT`：`nameExistsEnglish`（同名 → 409 `API_KEY_NAME_EXISTS`，zh「已有同名的密钥」，en "A key with the same name already exists"）。
  - `AccountPoliciesTest`：用户名 / 密码 / 邮箱 / 显示名称不合规时码与变体正确（断言 `code()` 与 `messageKey()`，不断言中文）。
- [ ] **Step 2: 运行确认失败**：单测 `AccountPoliciesTest`；IT：`MeApiIT,MyApiKeyApiIT`。
- [ ] **Step 3: 迁移**：每个 legacy 调用改为 `of / 便捷方法(码, 变体, 原始参数)`，中文文字逐字移入 zh 目录、写英文；字符串拼接的动态部分变成 `{n}` 参数；已有码不改名；`with(...)` 保持。V32：`alter table app_user add column locale varchar(8)` + `constraint ck_app_user_locale check (locale in ('zh-CN','en'))`。`MeService` 用 `.set(request.localePresent(), AppUser::getLocale, …)`。
- [ ] **Step 4: 运行通过**：单测 `AccountPoliciesTest,ApiExceptionUsageTest,MessageCatalogTest`；IT：`AuthIT,InvitationIT,MeApiIT,PermissionMatrixIT,SessionIT,AuthorizationIT,AuthorizationReadOnlyIT,UserApiIT,PlatformTenantApiIT,ImpersonationIT,CrossTenantApiIT,MqttAuthIT,AdminBootstrapIT,MyApiKeyApiIT,TenantApiKeyApiIT,ApiKeyAuthIT,ApiCallsApiIT`。
- [ ] **Step 5: 提交** `feat(i18n): 身份、租户与 API 密钥错误码化，账号保存界面语言`

### Task 4: 迁移设备、导入、网关与凭据

**Files:**
- Modify（迁移）：`device/**`（含 `DeviceFilter`、`DeviceSort`、`DeviceKeyPolicy`、`DeviceStats`、`DeviceAssignmentService`、`imports/DeviceCsvParser`、`imports/DeviceImportService`、`imports/DeviceImportController`、`gateway/GatewayBindingService`）、`credential/**`；导入行错误全部改为 `message.import.<变体>`；目录两文件；`PENDING` 移除这些包
- Test: 扩展 `device/DeviceApiIT.java`、`device/DeviceScopeFilterEnforceIT.java`、`device/imports/DeviceImportApiIT.java`

- [ ] **Step 1: 写失败测试**
  - `DeviceApiIT`：`deviceNotFoundEnglish`（`GET /api/v1/devices/no-such-key` → 404 `DEVICE_NOT_FOUND`，zh「设备不存在」，en "Device not found"）。
  - `DeviceScopeFilterEnforceIT`：`outOfScopeAndMissingIdentical`（Review Focus 1：范围外设备与不存在设备的 `GET` / `PUT` 响应 `code`、`detail` 两两相同，中英文各一次）。
  - `DeviceImportApiIT`：`rowErrorsLocalized`（预览含空名称行 → 该行 `message` zh「名称不能为空」、en "Name is required"；`column` 仍为 `name`）；`importInvalidEnglish`（提交 → 400 `IMPORT_INVALID`，`errors[].message` 为英文）。
- [ ] **Step 2: 运行确认失败**：IT：`DeviceApiIT,DeviceScopeFilterEnforceIT,DeviceImportApiIT`。
- [ ] **Step 3: 迁移**（规则同 Task 3）。范围外与不存在共用同一工厂调用（抽成本类私有方法）。CSV 解析的 `INVALID_CSV` 行号作参数。
- [ ] **Step 4: 运行通过**：单测 `ApiExceptionUsageTest,MessageCatalogTest`；IT：`DeviceApiIT,DeviceAssignmentBatchEnforceIT,DeviceAssignmentBatchIT,DeviceFilterIT,DeviceRetireIT,DeviceScopeFilterEnforceIT,DeviceScopeFilterIT,DeviceStatsApiIT,GatewayBindingApiEnforceIT,GatewayBindingApiIT,DeviceImportApiIT,DeviceImportEnforceIT,DeviceImportGatewayIT,CredentialRotationApiIT,CredentialRotationEnforceIT,ActiveRotationsIT`。
- [ ] **Step 5: 提交** `feat(i18n): 设备、导入、网关与凭据错误码化`

### Task 5: 迁移产品、物模型、组织、仪表盘、遥测与总览

**Files:**
- Modify（迁移）：`product/**`、`thingmodel/**`（`PropertyRules.check` / `ServiceRules` 返回 `List<LocalizedMessage>`，`ThingModelImport` 的 `ItemError` 用 `message.thingModel.<变体>`，`ThingModelService` 抛 `ItemErrorsException("THING_MODEL_IMPORT_INVALID", null, {错误数})`）、`organization/**`、`dashboard/**`（含 `LayoutValidator` 的 `invalid(path, reason)` 按原因拆变体）、`telemetry/**`、`overview/**`；目录两文件；`PENDING` 移除
- Test: 扩展 `thingmodel/ThingModelApiIT.java`、`product/ProductApiIT.java`、`organization/OrganizationTreeEnforceIT.java`、`dashboard/DashboardApiIT.java`

- [ ] **Step 1: 写失败测试**
  - `ThingModelApiIT`：`importItemErrorsEnglish`（导入含重复标识 → 400 `THING_MODEL_IMPORT_INVALID`，`errors[].message` zh「标识重复」、en "Duplicate identifier"；detail 中文与现有逐字相同）。
  - `ProductApiIT`：`nodeTypeLockedEnglish`（409 `NODE_TYPE_LOCKED`，en "The product already has devices; its node type cannot be changed"）。
  - `OrganizationTreeEnforceIT`：`outOfScopeAndMissingIdentical`（站点详情，同 Task 4）。
  - `DashboardApiIT`：`layoutErrorEnglish`（重叠布局 → 400 `LAYOUT_OVERLAP`，en 文案非空且不含中文，`path` 属性不变）。
- [ ] **Step 2: 运行确认失败**：IT：上述四类。
- [ ] **Step 3: 迁移**（规则同 Task 3）。`HistoryRequest` 等参数校验的字段名进句子（按字段拆变体）。
- [ ] **Step 4: 运行通过**：单测 `ApiExceptionUsageTest,MessageCatalogTest` 与 `thingmodel`、`dashboard` 包现有单测；IT：`ProductApiIT,ThingModelApiIT,ServiceDefinitionApiIT,OrganizationApiIT,OrganizationTreeIT,OrganizationTreeEnforceIT,OrganizationTreeLimitIT,DashboardApiIT,DashboardApiEnforceIT,DashboardApiReadOnlyIT,HistoryApiIT,TelemetryApiIT,LatestBatchIT,LatestBatchEnforceIT,OverviewApiIT,CodecApiIT`。
- [ ] **Step 5: 提交** `feat(i18n): 产品、物模型、组织、仪表盘与遥测错误码化`

### Task 6: 迁移指令、影子、批量任务与 OTA

**Files:**
- Modify（迁移）：`command/**`、`shadow/**`、`batch/**`、`ota/**`；`BatchJobService` 第 359 行附近的换码重抛改用 `ApiException.recode`；`BatchJobRound.payloadReason` / `rejectedByCall` 与 `BatchJobService` 换码只认冻结的码集合 `BatchJobRound.LEGACY_REASON_CODES`（= 基线 `dfdb580` 中这些调用路径上已有的码，实施时逐个从基线代码核对后写成常量并注释来源）；目录两文件；`PENDING` 移除
- Test: 扩展 `command/CommandApiIT.java`、`batch/BatchJobRoundTest.java`（无则新建单测）、`batch/BatchJobApiIT.java`、`ota/OtaPackageApiIT.java`

- [ ] **Step 1: 写失败测试**
  - `CommandApiIT`：`offlineEnglish`（409 `DEVICE_OFFLINE`，zh「设备不在线，不能下发指令」，en "The device is offline; commands cannot be sent"）；`tooManyPendingArgs`（`TOO_MANY_PENDING` zh「该设备未结束的指令已达 5 条，请等待完成后再下发」，en "This device already has 5 unfinished commands; wait for them to finish before sending more"）。
  - `BatchJobRoundTest`：`payloadReasonUnchangedForNewlyCodedErrors`（Review Focus 2：对一个基线无码、本次新建码的载荷错误，`payloadReason` 仍为 `INVALID_VALUE` / `INVALID_PARAMS`；基线已有的码仍原样）。
  - `BatchJobApiIT`：`invalidPayloadCodeKept`（基线返回 `INVALID_PAYLOAD` 的创建请求仍为 `INVALID_PAYLOAD`，中文 detail 不变，en detail 为对应英文）。
  - `OtaPackageApiIT`：`packageInUseEnglish`（409 `PACKAGE_IN_USE` 英文）。
- [ ] **Step 2: 运行确认失败**：单测 `BatchJobRoundTest`；IT：`CommandApiIT,BatchJobApiIT,OtaPackageApiIT`。
- [ ] **Step 3: 迁移**（规则同 Task 3）。`BatchRunIdentity` 等把 `e.getMessage()` 写进 deny 原因 / 日志的地方保持（内容变为码与键，只进日志）。
- [ ] **Step 4: 运行通过**：单测 `BatchJobRoundTest,ApiExceptionUsageTest,MessageCatalogTest`；IT：`CommandApiIT,CommandApiEnforceIT,CommandLifecycleIT,ShadowApiIT,ShadowApiEnforceIT,BatchJobApiIT,BatchJobApiEnforceIT,BatchJobExecutionIT,BatchJobExecutionEnforceIT,BatchJobExecutionReadOnlyIT,BatchTargetResolverIT,OtaPackageApiIT,OtaPackageEnforceIT,OtaStagedUploadIT,OtaUpgradeApiIT,OtaUpgradeEnforceIT,OtaDownloadIT`。
- [ ] **Step 5: 提交** `feat(i18n): 指令、影子、批量任务与 OTA 错误码化`

### Task 7: 迁移告警与规则运行时

**Files:**
- Modify（迁移）：`alarm/**`（含 `RuleParams`、`AlarmRuleService.invalidRequest/tooMany` 按原因拆变体）、`rules/**`（`RulesRuntimeService.conflict`：`INVALID_STREAM_COUNT` 与「布局切换被拒绝：{0}」两句）；目录两文件；`PENDING` 移除
- Test: 扩展 `alarm/AlarmApiIT.java`、`alarm/AlarmApiEnforceIT.java`、`alarm/AlarmRuleApiIT.java`

- [ ] **Step 1: 写失败测试**
  - `AlarmApiIT`：`alarmNotFoundEnglish`（404 `ALARM_NOT_FOUND`，zh「告警不存在」，en "Alarm not found"）；`tooManyIdsEnglish`（`TOO_MANY_IDS`）。
  - `AlarmApiEnforceIT`：`outOfScopeAndMissingIdentical`（告警详情）。
  - `AlarmRuleApiIT`：`versionConflictEnglish`（409 `RULE_VERSION_CONFLICT`，en "The rule was modified by someone else; refresh and try again"）；`invalidParamsEnglish`（`INVALID_RULE_PARAMS` 英文、无中文）。
- [ ] **Step 2: 运行确认失败**：IT：`AlarmApiIT,AlarmApiEnforceIT,AlarmRuleApiIT`。
- [ ] **Step 3: 迁移**（规则同 Task 3）。
- [ ] **Step 4: 运行通过**：单测 `ApiExceptionUsageTest,MessageCatalogTest` 与 `alarm` 包现有单测；IT：`AlarmApiIT,AlarmApiEnforceIT,AlarmAssignIT,AlarmAssignEnforceIT,AlarmRuleApiIT,AlarmRuleApiEnforceIT,AlarmWorkflowIT,AlarmWorkflowEnforceIT,AlarmScopeFilterIT,RulesRuntimeApiIT`。
- [ ] **Step 5: 提交** `feat(i18n): 告警与规则运行时错误码化`

### Task 8: 迁移报表、导出、重放与剩余文件，删除 legacy

**Files:**
- Modify（迁移）：`report/**`、`export/**`、`replay/**` 与 `PENDING` 中剩余的全部文件；`web/ApiException.java`（删除全部 `legacy…` 与 `legacyDetail`）、`web/ErrorMessages.java`（删 legacy 分支）、`ApiExceptionUsageTest`（`PENDING` 清空并新增 `pendingIsEmpty`）、目录两文件（删 `message.legacy`）、`MessageCatalogTest`（`noLegacyKey`）
- Test: 扩展 `export/DeviceExportLimitIT.java`、`export/HistoryExportIT.java`、`report/ReportScheduleApiIT.java`

- [ ] **Step 1: 写失败测试**
  - `DeviceExportLimitIT`：`exportTooLargeNumbersVerbatim`（Review Focus 5：zh detail 与基线逐字相同，形如「导出行数 60000 超过上限 50000，请缩小筛选范围」，不出现 `60,000`；en "Export of 60000 rows exceeds the limit of 50000; narrow the filters"；`total`、`limit` 属性不变）。
  - `HistoryExportIT`：`invalidTimezoneEnglish`（400 `INVALID_TIMEZONE`，en "Invalid time zone: Mars/X"）。
  - `ReportScheduleApiIT`：`nameExistsEnglish`（409 `REPORT_NAME_EXISTS`，en "A report with this name already exists"）。
  - `ApiExceptionUsageTest.pendingIsEmpty`、`MessageCatalogTest.noLegacyKey`。
- [ ] **Step 2: 运行确认失败**：单测 `ApiExceptionUsageTest,MessageCatalogTest`；IT：上述三类。
- [ ] **Step 3: 迁移并删除 legacy**（规则同 Task 3）；`ReportFailures` 的 `last_error` 继续只记异常类型与去地址说明（`getMessage()` 现为码与键，不含地址）。
- [ ] **Step 4: 运行通过**：`mvn -B -o -pl conduit-server -am test`（全部单测）；IT：`DeviceExportIT,DeviceExportEnforceIT,DeviceExportLimitIT,AlarmExportIT,HistoryExportIT,ExportReadOnlyIT,ReportScheduleApiIT,ReportScheduleEnforceIT,ReportScheduleReadOnlyIT,ReportDownloadIT,ReplayApiIT`。
- [ ] **Step 5: 提交** `feat(i18n): 报表、导出与重放错误码化，移除旧的文字型异常`

### Task 9: 前端 i18n 基础设施

**Files:**
- Modify: `conduit-ui/package.json`（`"vue-i18n": "11.5.3"`，`npm install` 更新锁文件）、`vite.config.ts`（`test.setupFiles: ['src/test/setup.ts']`）、`src/main.ts`（去掉 `app.use(ElementPlus, { locale: zhCn })` 的 locale、`app.use(i18n)`）、`src/App.vue`（`el-config-provider :locale`）、`src/stores/ui.ts`（`UiPrefs.locale: AppLocale`，缺省 `'zh-CN'`，非法值取缺省）、`src/api/http.ts` / `client.ts`（暴露设置默认头）、`src/api/errors.ts`（兜底文案走词条）、`src/utils/echarts.ts`（`chartLocale()`）、`HistoryPanel.vue` / `Sparkline.vue` / `dashboard/WidgetChart.vue`（`echarts.init(el, theme, { locale: chartLocale() })`，语言变化时与主题变化一样重建）
- Create: `src/i18n/index.ts`、`src/i18n/languages.ts`、`src/locales/zh-CN.ts`、`src/locales/en.ts`、`src/test/setup.ts`、`src/i18n/index.spec.ts`、`src/i18n/locales.spec.ts`、`src/i18n/noHardcodedChinese.spec.ts`、`docs/reference/i18n-glossary.md`

**Interfaces:**
- Produces:
  - `type AppLocale = 'zh-CN' | 'en'`；`i18n`（`createI18n({ legacy: false, locale: 'zh-CN', fallbackLocale: 'zh-CN', messages })`）；`t`（= `i18n.global.t`，供非组件模块在**调用时**取文字）；`currentLocale(): AppLocale`；`useLocaleRef(): Ref<AppLocale>`；`setLocale(locale: AppLocale, opts?: { persist?: boolean }): void`（设置 vue-i18n、`document.documentElement.lang`、`elementLocale` ref、`http.defaults.headers.common['Accept-Language']`、默认写偏好）；`elementLocale: ComputedRef<Language>`；`intlLocale(): string`（`'zh-CN'` / `'en'`）；`initLocale(): void`（启动时按 `conduit.ui` 调 `setLocale`，不写回）。
  - `languages.ts`：`LANGUAGE_OPTIONS = [{ value: 'zh-CN', label: '中文' }, { value: 'en', label: 'English' }]`（自称，不翻译；守护测试永久豁免本文件）。
  - `locales/zh-CN.ts`：`const zhCN = {...}; export type MessageSchema = typeof zhCN; export default zhCN`；`en.ts`：`const en: MessageSchema = {...}`。本任务建立分组 `common`、`errors`（`requestFailed: '请求失败（{status}）'`、`network: '无法连接服务器'`、`unknown: '未知错误'`、`chunkLoad`）、`language`（`menu`、`saveFailed`、`chineseOnlyNotice`：en 为 `This guide is currently available in Chinese only.`，zh 为「本说明暂只有中文版」以保持键一致、不允许空值；界面只在 en 时显示）。
  - `src/test/setup.ts`：`config.global.plugins.push(i18n)`，`beforeEach(() => setLocale('zh-CN', { persist: false }))`。
- [ ] **Step 1: 写失败测试**
  - `index.spec.ts`：`setLocaleSideEffects`（切到 `en`：`i18n.global.locale.value === 'en'`、`<html lang="en">`、`elementLocale.value.name === 'en'`、axios 默认头 `Accept-Language: en`、`localStorage['conduit.ui']` 中 `locale: 'en'`；`persist: false` 不写偏好）；`initFromPrefs`（偏好为 `en` 时启动即英文、非法值回落 `zh-CN`）；`labelsFollowLocaleAfterImport`（Review Focus 3：一个工具函数在导入后经 `t` 取标签，切换语言后返回英文）。
  - `locales.spec.ts`：`sameKeyPaths`（两份词条递归键路径集合相同）、`noEmptyValues`、`englishHasNoCjk`、`placeholdersMatch`（同键 `{name}` 集合相同）。
  - `noHardcodedChinese.spec.ts`：扫描 `src` 下 `.vue` / `.ts`，排除 `*.spec.ts`、`*TestData.ts`、`src/test/**`、`src/locales/zh-CN.ts`、`src/i18n/languages.ts`；去注释（`.ts` 与 `<script>` 块用 `typescript` 的 `createScanner` 跳过注释 token；模板去 `<!-- -->`；`<style>` 去 `/* */`）后不得含 `[\u4e00-\u9fff]`；另断言非清单文件不直接调用 `ElMessageBox.confirm`（Task 10 起生效，本任务清单含全部现有调用文件）。`PENDING`：本任务按实际扫描结果填入的待迁移文件集合；`pendingHasNoStaleEntries`（清单内文件必须仍含中文）。
  - `errors.spec.ts`（扩展）：无响应 → `t('errors.network')`，在 `en` 下为 "Unable to reach the server"；有 `code` 时返回 `detail` 原文。
- [ ] **Step 2: 运行确认失败**：`npx vitest run src/i18n src/api/errors.spec.ts`。
- [ ] **Step 3: 实现**：`setup.ts` 让全部现有组件测试在 `zh-CN` 下运行、断言不变；`docs/reference/i18n-glossary.md` 写核心术语表（中文 → English，至少：产品 Product、物模型 Thing model、设备 Device、网关 Gateway、子设备 Sub-device、影子 Device shadow、期望值 Desired value、指令 Command、租户 Tenant、项目 Project、站点 Site、资产 Asset、告警 Alarm、规则 Rule、批量任务 Batch job、固件 Firmware、OTA 升级 OTA upgrade、轮换密钥 Rotate secret、退役 Retire、仪表盘 Dashboard、报表 Report、API 密钥 API key、死信 Dead letter、代入租户 Enter tenant、规则运行时 Rules runtime、数据重放 Data replay、接入中心 Access center），后续任务追加本模块术语。
- [ ] **Step 4: 运行通过**：`npx vitest run`（全部）、`npm run build`。
- [ ] **Step 5: 提交** `feat(ui): 接入 vue-i18n，语言切换基础设施与中文守护测试`

### Task 10: 外壳、语言菜单、登录、个人设置与通用组件

**Files:**
- Modify: `router/meta.ts`（`title` / 面包屑 `label` 改为词条键 `route.<名称>` / `breadcrumb.<名称>`）、`router/index.ts`（浏览器标题按键翻译、语言变化时刷新）、`composables/useBreadcrumb.ts`、`layouts/AppLayout.vue`（顶栏「外观设置」旁地球图标语言菜单）、`layouts/menu.ts`（分组与菜单项改为键）、`views/LoginView.vue`（右上角语言切换）、`components/PersonalSettingsDialog.vue`（语言选择，立即生效）、`stores/auth.ts`（登录 / 刷新 / `me` 后 `user.locale` 非空则 `setLocale`）、`api/types.ts`（`UserView.locale`、`UpdateMeRequest.locale?`）、`api/me.ts`、`App.vue`、`main.ts`、`components/`下通用组件（`PageHeader`、`FilterBar`、`OnlineDot`、`RelativeTime`、`MetricCard`、`Sparkline`、`ConduitLogo`、`ImpersonationBar`、`ForcePasswordDialog`、`AppearancePanel`）、`views/HomeView.vue`、`HomeEntry.vue`、`NotFoundView.vue`、`utils/format.ts`、`utils/relativeTime.ts`、`utils/pagination.ts`、`utils/overview.ts`、`utils/redirect.ts`、`composables/*`（`useTable`、`usePolling`、`useTheme`、`useMediaQuery`）、词条两文件、`noHardcodedChinese.spec.ts` 的 `PENDING`
- Create: `src/composables/useLanguageSwitch.ts`、`src/utils/confirm.ts`、`src/components/LanguageMenu.vue`
- Test: `components/LanguageMenu.spec.ts`、`utils/confirm.spec.ts`、扩展 `layouts/AppLayout.spec.ts`、`views/LoginView.spec.ts`、`views/HomeView.spec.ts`、`router/index.spec.ts`、`components/RelativeTime.spec.ts`、`stores/auth.spec.ts`

**Interfaces:**
- Consumes: Task 9 `setLocale`、`t`、`LANGUAGE_OPTIONS`；Task 3 `UserView.locale`、`PUT /me locale`。
- Produces:
  - `useLanguageSwitch(): { locale: Ref<AppLocale>; switchTo(locale: AppLocale): Promise<void> }`（立即 `setLocale`；已登录则 `meApi.update({ locale })`，失败 `ElMessage.error(t('language.saveFailed'))` 且不回滚）。
  - `LanguageMenu.vue`（props 无；地球图标下拉，选项来自 `LANGUAGE_OPTIONS`，当前项打勾）。
  - `confirmAction(message: string, title: string, options?: ElMessageBoxOptions): Promise<void>`（补齐 `confirmButtonText: t('common.confirm')`、`cancelButtonText: t('common.cancel')`）；此后所有确认框改用它。
- [ ] **Step 1: 写失败测试**
  - `LanguageMenu.spec.ts`：`switchesAndSaves`（已登录点 English → 界面英文、`PUT /api/v1/me` 体为 `{"locale":"en"}`）；`saveFailureKeepsLocale`（PUT 500 → 显示 "Failed to save language preference" 且仍为英文）；`anonymousNoSave`（未登录不发请求）。
  - `stores/auth.spec.ts`：`accountLocaleWins`（本机 `zh-CN`、登录响应 `locale: 'en'` → 英文）；`nullAccountLocaleKeepsLocal`。
  - `AppLayout.spec.ts`：`englishMenuAndBreadcrumb`（`setLocale('en')` 后菜单含 "Products"、"Devices"，面包屑 "Overview / Home"）。
  - `LoginView.spec.ts`：`englishLogin`（标题 "Sign in"，有语言菜单）。`HomeView.spec.ts`：`englishTitle`（"Home"）。
  - `router/index.spec.ts`：`documentTitleFollowsLocale`（`/products` 在英文下标题 "Products · Conduit"，切回中文为「产品 · Conduit」）。
  - `RelativeTime.spec.ts`：`englishRelative`（60 秒前 → "1 minute ago"）。
  - `confirm.spec.ts`：`confirmActionButtonsInEnglish`（Review Focus 4：英文下按钮为 "Confirm" / "Cancel"）。
- [ ] **Step 2: 运行确认失败**：`npx vitest run` 上述文件。
- [ ] **Step 3: 实现**：本任务涉及的文件从 `PENDING` 移除；日期 / 数字格式化统一用 `intlLocale()`；`ElMessageBox.confirm` 守护规则对移出清单的文件生效。
- [ ] **Step 4: 运行通过**：`npx vitest run`（全部）、`npm run build`。
- [ ] **Step 5: 提交** `feat(ui): 语言菜单、账号语言、路由标题与通用组件国际化`

### Task 11: 产品、物模型与固件

**Files:**
- Modify: `views/ProductsView.vue`、`views/ProductDetailView.vue`、`components/PropertyDialog.vue`、`ServiceDialog.vue`、`ServiceListPanel.vue`、`ConstraintFields.vue`、`ThingModelImportDialog.vue`、`FirmwarePackagesPanel.vue`、`FirmwareUploadDialog.vue`、`utils/thingModel.ts`、`utils/productTabs.ts`、`utils/ota.ts`、`api/products.ts`、`api/thingModel.ts`、`api/ota.ts`、`api/codecs.ts`、`api/services.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/ProductsView.spec.ts`、`views/ProductDetailView.spec.ts`、`components/FirmwareUploadDialog.spec.ts`

- [ ] **Step 1: 写失败测试**：`ProductsView` 英文页头 "Products"、表头含 "Node type"；`ProductDetailView` 英文标签页 "Thing model" / "Firmware"；`FirmwareUploadDialog` 英文下前端校验提示无中文（断言错误文字匹配 `/^[\x00-\x7F]+$/`）。
- [ ] **Step 2: 运行确认失败**：`npx vitest run` 上述文件。
- [ ] **Step 3: 实现**：数据类型、节点类型等枚举标签集中为 `product.enums.*`；按码映射中文的函数只保留需要上下文的额外文字（走词条），码本身的文字用后端 `detail`。
- [ ] **Step 4: 运行通过**：`npx vitest run`、`npm run build`。
- [ ] **Step 5: 提交** `feat(ui): 产品、物模型与固件页面国际化`

### Task 12: 设备列表、导入与连接

**Files:**
- Modify: `views/DevicesView.vue`、`components/DeviceImportDialog.vue`、`ConnectionDialog.vue`、`SecretDialog.vue`、`RetireDeviceDialog.vue`、`device/BindSubDevicesDialog.vue`、`device/SubDevicesPanel.vue`、`utils/deviceFilters.ts`、`utils/connection.ts`、`utils/gateway.ts`、`utils/keysCsv.ts`（文件名与表头属国际化 B、保持中文，挪到新文件 `utils/keysCsvHeaders.ts`，见裁定 7）、`utils/deviceTabs.ts`、`api/devices.ts`、`api/deviceImports.ts`、`api/deviceStats.ts`、`api/gateway.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/DevicesView.spec.ts`、`components/DeviceImportDialog.spec.ts`、`components/ConnectionDialog.spec.ts`

- [ ] **Step 1: 写失败测试**：`DevicesView` 英文页头 "Devices"、状态筛选含 "Retired"、接入方式 "Via gateway"；`DeviceImportDialog` 英文下行错误列显示后端返回的英文 `message` 原文；`ConnectionDialog` 英文标题。
- [ ] **Step 2～5**：同 Task 11 节奏；提交 `feat(ui): 设备列表、导入与连接国际化`。

### Task 13: 设备详情各标签

**Files:**
- Modify: `views/DeviceDetailView.vue`、`components/DeviceInfoCard.vue`、`LatestValuesPanel.vue`、`HistoryPanel.vue`、`CommandPanel.vue`、`ParamField.vue`、`ShadowPanel.vue`、`CredentialPanel.vue`、`DeviceFirmwarePanel.vue`、`device/HistoryExportDialog.vue`、`utils/commandStatus.ts`、`credential.ts`、`deviceProperties.ts`、`historyChart.ts`、`historyProperties.ts`、`historyRange.ts`、`metricCards.ts`、`pointValue.ts`、`sparkline.ts`、`api/commands.ts`、`shadow.ts`、`credentials.ts`、`history.ts`、`telemetry.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/DeviceDetailView.spec.ts`、`components/CommandPanel.spec.ts`、`components/ShadowPanel.spec.ts`、`components/HistoryPanel.spec.ts`

- [ ] **Step 1: 写失败测试**：`DeviceDetailView` 英文标签 "History" / "Control" / "Shadow" / "Credentials" / "Firmware"；`CommandPanel` 指令状态 `TIMED_OUT` 英文 "Result unknown"、`NOT_SENT` "Not sent"；`ShadowPanel` 同步状态英文；`HistoryPanel` 失败提示与时间范围英文、`echarts.init` 收到 `{ locale: 'EN' }`。
- [ ] **Step 2～5**：同 Task 11；提交 `feat(ui): 设备详情各标签国际化`。

### Task 14: 资产、组织与仪表盘

**Files:**
- Modify: `views/AssetWorkbenchView.vue`、`views/OrganizationView.vue`、`views/DashboardListView.vue`、`DashboardView.vue`、`DashboardScreenView.vue`、`components/assets/*`、`components/org/OrgTreeSelect.vue`、`components/ProjectMembersDialog.vue`、`components/dashboard/**`（不含 `dashboardTestData.ts`）、`utils/assetColumns.ts`、`dashboardLayout.ts`、`dashboardValue.ts`、`orgScope.ts`、`screenScale.ts`、`composables/useDashboardData.ts`、`api/organization.ts`、`api/dashboards.ts`、`api/overview.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/AssetWorkbenchView.spec.ts`、`OrganizationView.spec.ts`、`DashboardListView.spec.ts`、`DashboardView.spec.ts`、`DashboardScreenView.spec.ts`

- [ ] **Step 1: 写失败测试**：各页英文页头 "Assets" / "Organization" / "Dashboards"；仪表盘 8 种组件类型名英文；大屏时钟按 `en` 格式化（`Intl` 英文月份或 AM/PM 形式，断言不含中文）。
- [ ] **Step 2～5**：同 Task 11；提交 `feat(ui): 资产、组织与仪表盘国际化`。

### Task 15: 告警与规则

**Files:**
- Modify: `views/AlarmListView.vue`、`AlarmDetailView.vue`、`AlarmRuleListView.vue`、`components/alarm/*`、`components/product/ProductRulesPanel.vue`、`components/device/DeviceAlarmsPanel.vue`、`utils/alarm.ts`、`utils/alarmRules.ts`、`composables/useMyAlarmCount.ts`、`api/alarms.ts`、`api/alarmRules.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/AlarmListView.spec.ts`、`AlarmDetailView.spec.ts`、`AlarmRuleListView.spec.ts`

- [ ] **Step 1: 写失败测试**：英文页头 "Alarm Center" / "Alarm Rules"；级别 CRITICAL / MAJOR / MINOR → "Critical" / "Major" / "Minor"；时间线事件种类英文；时间线 `note` 原样显示（服务端已存中文属国际化 B，断言渲染的是接口给的原文）；批量操作结果「成功 N 条，跳过 M 条」英文 "N succeeded, M skipped"。
- [ ] **Step 2～5**：同 Task 11；提交 `feat(ui): 告警与规则国际化`。

### Task 16: 批量任务、报表与导出

**Files:**
- Modify: `views/BatchJobListView.vue`、`BatchJobCreateView.vue`、`BatchJobDetailView.vue`、`components/BatchProgress.vue`、`utils/batchJob.ts`、`composables/useBatchJobActions.ts`、`api/batchJobs.ts`、`views/ReportListView.vue`、`ReportDetailView.vue`、`components/report/ReportScheduleDialog.vue`、`utils/report.ts`（去掉写死的 `'zh-CN'`）、`api/reports.ts`、`api/exports.ts`（去掉写死的 `'zh-CN'`）、`composables/useExport.ts`、`utils/download.ts`、词条、术语表、`PENDING`
- Test: 扩展 `views/BatchJobListView.spec.ts`、`BatchJobDetailView.spec.ts`、`ReportListView.spec.ts`、`ReportDetailView.spec.ts`、`api/exports.spec.ts`

- [ ] **Step 1: 写失败测试**：英文页头 "Batch Jobs" / "Reports"；任务状态与明细原因（`OFFLINE_UNTIL_DEADLINE`、`NO_ACK` 等）英文标签；报表频率文案 "Daily" / "Weekly on Monday"；报表运行状态英文；导出部分列提示英文；批量任务名称中的「（批量 #id）」后缀原样（国际化 B）。
- [ ] **Step 2～5**：同 Task 11；提交 `feat(ui): 批量任务、报表与导出国际化`。

### Task 17: 平台、用户、API 密钥与接入中心（清空待迁移清单）

**Files:**
- Modify: `views/TenantsView.vue`、`PlatformHomeView.vue`、`RulesRuntimeView.vue`、`TelemetryReplayView.vue`、`UsersView.vue`、`AcceptInvitationView.vue`、`ApiKeysView.vue`、`AccessCenterView.vue`、`components/TenantCreateDialog.vue`、`TenantUsersDrawer.vue`、`UserFormDialog.vue`、`ResetPasswordDialog.vue`、`RoleManagementDialog.vue`、`AuthorizationDialog.vue`、`InvitationManagementDialog.vue`、`components/apikey/*`、`components/access/*`（`QuickStart.vue`、标签名；`MarkdownDoc.vue` 与 `ApiDocsPanel.vue` 在 `en` 下顶部显示 `language.chineseOnlyNotice`）、`utils/apiKeyErrors.ts`（缩减为上下文额外文字）、`accountRules.ts`、`permissions.ts`、`docLinks.ts`、`swaggerAuth.ts`、`swaggerLoader.ts`、`api/` 剩余文件、`types/`、`PENDING` 中剩余的全部文件；`noHardcodedChinese.spec.ts` 新增 `pendingIsEmpty`
- Test: 扩展 `views/TenantsView.spec.ts`、`UsersView.spec.ts`、`ApiKeysView.spec.ts`、`AccessCenterView.spec.ts`、`PlatformHomeView.spec.ts`、`RulesRuntimeView.spec.ts`、`TelemetryReplayView.spec.ts`、`utils/apiKeyErrors.spec.ts`

- [ ] **Step 1: 写失败测试**：英文页头 "Tenants" / "Users" / "API Keys" / "Access Center" / "Rules Runtime" / "Data Replay"；`AccessCenterView` 在 `en` 下两份说明标签与接口文档标签顶部都有 "This guide is currently available in Chinese only."，`zh-CN` 下没有；`PlatformHomeView` 吞吐数字按 `en` 分组；`apiKeyErrors` 对有 `code` 的错误返回后端 `detail`；`pendingIsEmpty`。
- [ ] **Step 2～5**：同 Task 11；Step 4 另跑 `npm run build` 并人工 grep 构建产物无报错；提交 `feat(ui): 平台、用户、API 密钥与接入中心国际化`。

### Task 18: 文档、测试报告与全量回归

**Files:**
- Create: `docs/test-reports/2026-12-23-i18n-a.md`
- Modify: `CLAUDE.md`、`README.md`、`docs/roadmap-saas.md`、`docs/backlog.md`、`docs/reference/i18n-glossary.md`、`docs/superpowers/README.md`（索引加本 spec / plan 行与状态）、spec 状态行、`deploy/standalone/UPGRADING.md`、`deploy/split/UPGRADING.md`（V32 只加列，server 与 web 一起升级，回滚列留在库中）、`docs/guides/zh/device-integration.md` 与 `docs/guides/zh/open-api.md`（错误响应一节：所有错误带 `code`、`detail` 随 `Accept-Language`，缺省中文）

- [ ] **Step 1: 仓库文档**（只写已实现行为，键名 / 码 / 路径与代码逐条核对）：
  - `CLAUDE.md`：1.1 模块表 `conduit-server`（`web` 错误目录、`ProblemWriter`）、`conduit-ui`（vue-i18n、语言菜单）；1.2「界面与总览」后新增「国际化（国际化 A）」小节（语言与解析规则、目录键与变体 / 参数约定、默认码、缺键行为、过滤器层、Bean Validation、`LocalizedMessage`、前端词条组织与 `setLocale`、账号语言与 V32、守护测试、英文界面下仍为中文的部分、已知限制）；「会话与令牌」或「角色与账号规则」补 `app_user.locale`；2.2「界面」改为「文案走词条（中英文），新增文字须同时写两份词条」、「日志」不变；第 4 节追加一行 2026-12-23 国际化 A 决定（spec 第 11 节要点）。
  - `docs/roadmap-saas.md`：国际化 A 已实施；国际化 B 计划项按 spec 2.2 逐条列出（已存库服务端中文改存码、OpenAPI 文档英文、邮件、CSV / 报表、接入说明英文版、后台任务按收件人语言）。
  - `docs/backlog.md`：MVC 之外（Servlet 容器 `/error`）的错误仍无 `code`（裁定 4）、日期选择器的 dayjs 区域与月份名（若未随 Element Plus locale 生效）、英文文案待所有者审校。
  - `README.md`：功能列表加「中英文界面」与错误码说明链接。
  - 架构图：`docs/images/architecture.svg` 与 `module-dependencies.svg` 不改（不涉及拓扑、模块与数据流），在交付说明写明原因。
  - 全局约定：按关键字「Conduit」在已发布 artifact 列表中找相关手册类 artifact，有则同步（由协调者执行，子代理在报告中列出待同步项）。
- [ ] **Step 2: 全量回归**：测试机先停 5 个演示应用容器 `conduit-server`、`conduit-transport-1`、`conduit-transport-2`、`conduit-web`、`conduit-simulator` → `bash <sdd-workspace>/ci129.sh -pl conduit-server -am verify`（不含 `-Pe2e`：不涉及接入链路）→ 重启这 5 个容器；本机 `cd conduit-ui && npx vitest run && npm run build`。
- [ ] **Step 3: 测试报告**：按 CLAUDE.md 测试报告规则写（范围与提交、环境、命令、结果与耗时、跳过与阻塞、警告与日志位置，失败与无效尝试如实记录）；「演示验收」一节列 spec 第 8 节现象（登录页切 English、全部菜单与页面英文、重名产品英文报错、切回中文一致、`curl -H "Accept-Language: en"` 得英文 `detail`），未执行的留空不勾。
- [ ] **Step 4: 提交** `docs: 国际化 A 文档、术语表与测试报告`

---

## spec 缺口与实施裁定

1. 语言解析：自写 `ConduitLocaleResolver`（只看首选语言的主语言是否为 `en`），不用 `AcceptHeaderLocaleResolver` 的列表匹配——后者对 `zh-TW`、`en;q=0.1,fr` 等的结果不直观；行为对外等价于 spec「支持 zh-CN、en，其他与缺省为 zh-CN」。
2. 迁移期 legacy 异常：`detail` 原样（任何语言），无码时补状态默认码；因此 Task 1 起「任何错误都带 code」即成立，中文文字逐批进入目录。
3. Spring MVC 自带错误（参数校验、请求体不可读、缺参数、405、未映射路径）原先 `detail` 是英文 "Invalid request content." 等、无码；本期统一为 `INVALID_REQUEST`（带 `path`）或状态默认码，中文界面下这几类提示由英文变为中文——这是 spec「全部有码」的直接结果，不算违反「中文逐字不变」。另加四个状态码（405 / 406 / 413 / 415）与 `HTTP_<状态码>` 兜底，spec 的八个默认码不足以覆盖。
4. MVC 之外（Servlet 容器转 `/error`、过滤器里意外抛出的异常）不在本期统一，记入 backlog；本期覆盖 spec 点名的全部过滤器。`@ExceptionHandler(Exception.class)` 兜底 500 对 Spring Security 异常与已提交响应原样重抛（避免把 403 变 500、避免在流式导出中途追加 JSON）。
5. 行 / 逐项说明（导入 `RowError.message`、物模型 `ItemError.message`）用 `LocalizedMessage` 在 Jackson 序列化时本地化，JSON 形状不变；预览（200）与错误（400）同一机制。键前缀 `message.<区域>.<变体>`，与错误目录同两个文件。
6. 列表参数按语言连接（「、」/「, 」），保证中文逐字不变；数字参数不加千分位（MessageFormat 默认会加）。
7. 浏览器内生成的密钥 CSV（`utils/keysCsv.ts`）的文件名与表头属于 CSV 类输出，归国际化 B：本期移入词条但两种语言都取中文值的专用常量键会破坏「en 无中文」检查，故裁定为——这些字符串放在 `src/utils/keysCsvHeaders.ts`，守护测试永久豁免该文件并在文件头注明「国际化 B 处理」。
8. 新码与批量任务：`BatchJobRound` / `BatchJobService` 中按码分支的逻辑冻结为基线 `dfdb580` 已有的码集合（Task 6），避免新码改变明细原因与 `INVALID_PAYLOAD`。
9. 个人设置中的语言选择与顶栏一样立即生效并单独保存，不随对话框「保存」一起提交。
10. 语言名称「中文」「English」用自称、不翻译（`src/i18n/languages.ts`，守护测试永久豁免）。
11. `*TestData.ts` 与 `src/test/**` 视为测试文件，不受守护测试约束。
12. ECharts 用内置 `ZH` / `EN` 语言（`echarts/core` 已含），语言切换时与主题切换一样重建图表。
