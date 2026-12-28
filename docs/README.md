# 文档目录

## 先看哪些

| 文档 | 内容 |
|---|---|
| [`../README.md`](../README.md) | 项目介绍、架构、部署形态、本地开发 |
| [`../CLAUDE.md`](../CLAUDE.md) | 整体设计、编码约定与决定记录（最全的现状描述） |
| [`roadmap-saas.md`](roadmap-saas.md) | 版本路线与后续方向 |
| [`backlog.md`](backlog.md) | 待办与遗留的小事项 |

## 接入说明（`guides/`，给设备厂商、第三方系统和运维脚本）

| 文档 | 内容 | 中文 | English |
|---|---|---|---|
| 设备接入 | 鉴权、上报、可靠上报、指令、影子、凭据轮换、OTA、网关与子设备 | [`zh/device-integration.md`](guides/zh/device-integration.md) | [`en/device-integration.md`](guides/en/device-integration.md) |
| 开放 API | API 密钥、开放接口、访问级别、限流、调用记录、错误码、数据推送、配置迁移 | [`zh/open-api.md`](guides/zh/open-api.md) | [`en/open-api.md`](guides/en/open-api.md) |
| 平台接口 | 平台管理员用脚本调平台接口：平台密钥（`cdp_…`）的范围、有效期、限流、错误码与更换吊销 | [`zh/platform-api.md`](guides/zh/platform-api.md) | 暂无 |

改设备接入与开放 API 时注意：

- 界面「接入中心」按界面语言原样展示这两份，读者是外部人员：不写仓库路径、类名、部署变量、内部组件名与 spec / 测试报告链接，地址用 `<平台地址>`。
- 中英文结构须一致，前端测试会比对，改一份同步改另一份。
- 两份互链用 `xxx.md#锚点`；其余仓库内链接在界面中显示为纯文本。

## 子目录

| 目录 | 放什么 | 命名 |
|---|---|---|
| [`guides/`](guides/) | 对外的接入说明，中文 `zh/`、英文 `en/`，清单见上 | 两种语言文件名相同 |
| [`reference/`](reference/) | 给开发和运维看的长期说明，随实现更新，清单见下 | `<主题>.md` |
| [`superpowers/`](superpowers/) | 每次升级的设计（`specs/`）与实施计划（`plans/`） | 见 [索引](superpowers/README.md) |
| [`test-reports/`](test-reports/) | 每次实际执行的测试、压测、演练与排查报告 | 见 [索引](test-reports/README.md)，`YYYY-MM-DD-<主题>.md` |
| [`handoffs/`](handoffs/) | 没做完、要交给下一位的工作 | 见 [约定与清单](handoffs/README.md) |
| [`images/`](images/) | 架构图，一律支持亮暗主题的 SVG，同一架构只维护一个源文件 | `<主题>.svg` |
| [`script/`](script/) | 压测、持久性验证等测试工具（演示数据脚本在 [`deploy/demo/`](../deploy/demo/)） | 见 [说明](script/README.md) |
| [`examples/`](examples/) | 示例数据：演示物模型，模拟器打包时引用 | — |

`reference/` 里有：

| 文档 | 内容 |
|---|---|
| [`authorization.md`](reference/authorization.md) | 权限怎么算：角色、项目 / 站点范围、三种授权模式 |
| [`identity-governance.md`](reference/identity-governance.md) | 登录会话与邮件邀请 |
| [`telemetry-value-semantics.md`](reference/telemetry-value-semantics.md) | 没上报（null）和上报了 0 的区别，全系统统一 |
| [`i18n-glossary.md`](reference/i18n-glossary.md) | 界面英文术语表 |

## 新文档放哪里

- 新功能或改造：先在 `superpowers/specs/` 写设计，再在 `superpowers/plans/` 写计划，并更新 `superpowers/README.md` 的索引。
- 跑过的测试：写 `test-reports/` 并在它的索引加一行，没执行的不写成通过。
- 对外的接入说明：放 `guides/`，补进已有的那份；开发和运维要长期查的说明：放 `reference/`，能补进已有的就不新建。
- 演示数据脚本：放 `deploy/demo/`。
- 部署相关：写在 `deploy/` 对应部署包的 README，升级与回退写在包内的 `UPGRADING.md`，不放这里。
- 未完成、要交给下一位的工作：写 `handoffs/`。
