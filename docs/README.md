# 文档目录

## 先看哪些

| 文档 | 内容 |
|---|---|
| [`../README.md`](../README.md) | 项目介绍、架构、部署形态、本地开发 |
| [`../CLAUDE.md`](../CLAUDE.md) | 整体设计、编码约定与决定记录（最全的现状描述） |
| [`roadmap-saas.md`](roadmap-saas.md) | 版本路线与后续方向 |
| [`backlog.md`](backlog.md) | 待办与遗留的小事项 |

## 专题说明（长期有效，随实现更新）

| 文档 | 内容 |
|---|---|
| [`device-integration.md`](device-integration.md) | 设备接入指南：鉴权、上报、可靠上报、指令、影子、凭据轮换、OTA、网关与子设备。**同时在界面「接入中心 → 设备接入」原样展示，面向外部读者措辞**：不写仓库路径、类名、部署变量、内部组件名与 spec / 测试报告链接，地址用 `<平台地址>`；与 `open-api.md` 互链用 `xxx.md#锚点`，其余仓库内链接在界面中显示为纯文本 |
| [`authorization.md`](authorization.md) | 项目 / 站点授权模型（V0.3-B2） |
| [`platform-api.md`](platform-api.md) | 平台接口与平台密钥（`cdp_…`）：平台管理员用脚本调平台接口的范围、有效期、限流、错误码与更换吊销 |
| [`open-api.md`](open-api.md) | 开放 API 接入说明：API 密钥、开放接口、访问级别、限流、调用记录、OpenAPI 文档、错误码（V0.7-A）。同时在界面「接入中心 → 系统接入」展示，措辞规则同上 |
| [`en/`](en/) | 设备接入、开放 API 两份说明的英文版，接入中心英文界面显示；与中文版结构须一致，前端测试比对，改一份同步改另一份 |
| [`identity-governance.md`](identity-governance.md) | 会话、邀请与身份治理（V0.3-B3） |
| [`telemetry-value-semantics.md`](telemetry-value-semantics.md) | 遥测缺测与零值的全局语义 |
| [`i18n-glossary.md`](i18n-glossary.md) | 界面英文术语表：前端词条与后端错误目录的英文用词（国际化 A） |
| [`durability-validation.md`](durability-validation.md) | 基础服务部署与持久性验证 |

## 子目录

| 目录 | 放什么 | 命名 |
|---|---|---|
| [`superpowers/`](superpowers/) | 每次升级的设计（`specs/`）与实施计划（`plans/`），带索引 | 见 [`superpowers/README.md`](superpowers/README.md) |
| [`test-reports/`](test-reports/) | 每次实际执行的测试、压测与验收报告 | `YYYY-MM-DD-<主题>.md` |
| [`handoffs/`](handoffs/) | 跨智能体或跨任务未完成工作的交接（执行状态） | 见 [`handoffs/README.md`](handoffs/README.md) |
| [`images/`](images/) | 架构图，一律支持亮暗主题的 SVG，同一架构只维护一个源文件 | `<主题>.svg` |
| [`script/`](script/) | 压测、持久性验证、演示数据等可执行工具及其原始结果 | 见 [`script/README.md`](script/README.md) |
| [`examples/`](examples/) | 示例数据（模拟器打包引用的演示物模型） | — |

## 新文档放哪里

- 新功能或改造：先在 `superpowers/specs/` 写设计，再在 `superpowers/plans/` 写计划，并更新 `superpowers/README.md` 的索引。
- 跑过的测试：写 `test-reports/`，没执行的不写成通过。
- 长期有效的使用说明（接入、授权、语义）：写成本目录下的专题文档，或补进已有专题。
- 部署相关：写在 `deploy/` 对应部署包的 README，不放这里。
- 未完成、要交给下一位的工作：写 `handoffs/`。
