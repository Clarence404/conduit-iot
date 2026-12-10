# 演示数据初始化脚本

关系型演示数据大部分随 Flyway 迁移进入每个环境（V4、V7、V12、V14、V15、V17、V19）；这里放的是**不适合写进迁移**的部分（可登录账号、会话、邀请等），经正式 API 创建。脚本只用 Python 标准库，重复执行不覆盖已有配置、口令或密钥，只作用于演示租户。

| 文件 | 内容 | 用法与说明 |
|---|---|---|
| `authorization-demo.py` | 项目 / 站点授权演示（A 可写 / B 只读 / C 不可见的账号与绑定） | 见 [`docs/authorization.md`](../../docs/authorization.md) |
| `identity-demo.py` | 身份治理演示：待处理邀请与两条可查看会话 | 见 [`docs/identity-governance.md`](../../docs/identity-governance.md) |
| `import-demo.csv` | 设备批量导入示例（西北新能源，10 行，第 8 行故意出错） | 见 [`docs/device-integration.md`](../../docs/device-integration.md) 第 2 节 |

口令一律从环境变量读取，不写进脚本或命令历史。动态数据（在线状态、曲线、指令回执等）由模拟器产生。
