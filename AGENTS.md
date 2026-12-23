# QAPI3 Guidelines

- **架构红线**：Spring Boot 3.5 WebFlux + Spring Data R2DBC（`io.asyncer:r2dbc-mysql`，`org.qo` 包名，JDK 21+，`LGPL-3.0-only`）。**严禁引入阻塞式 JDBC `DataSource` 处理请求**。
- **令牌与隔离边界**：
  - 用户令牌（`Authorization: Bearer`）与 `nodes.json` 节点令牌（`Nodes.kt` 常量时间比对 `MessageDigest.isEqual`）严格分离。
  - 游戏免密 `auth:game:v1:`（`GC-` / `GP-`）与网页 CAS `ST-` 票据严格隔离。
  - TA（Thulium）准入由 `TaAccessGuard`、`TaRestrictionWebFilter` 与 `TaAccountService` 控制：TA 账号/节点禁止访问受限路径（返回 `403 ta_restricted`），且 Thulium 不允许附属账户登录。
- **槽位与跨域**：状态槽位 `1` 为生存、`4` 为创造、`5` 为 Thulium；新增前端 Origin 须评估 `qapi.cors.allowed-origins` 与 `qapi.llm.web-allowed-origin-patterns`。
- **文档与安全**：修改端点/请求参数/权限时同步核对并更新 `docs/API.md`；严禁提交 `nodes.json`、`data/sql/info.json`、`sudocode.token`、`http-client.private.env.json` 与 `*.log`。
- **验证**：`./gradlew test`、`./gradlew build`。
