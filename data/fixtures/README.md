# 离线演示 fixture

`briefing-latest.json` 是演示模式（`briefing.offline=true`）下 Java 后端首次启动时导入的简报数据，内容与 `contract/fixtures/briefing-latest.ready.json` 保持一致。

- `contract/fixtures/`：契约测试与前端 mock 的共享样例，不在运行时读取。
- `data/fixtures/`：离线演示数据，由 Java 后端在本地数据库为空时导入。

修改演示内容时请同步检查契约校验，避免演示数据与 `contract/schemas/v1.schema.json` 不一致。
