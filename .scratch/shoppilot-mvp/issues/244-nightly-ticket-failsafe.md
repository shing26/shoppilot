# 票 244：nightly ticket failsafe 类发现与 Testcontainers API 修复

Round: 64（工装修复，不占第三波）
ADR: 0083（真实依赖集成层）、0091（内部试用就绪）
Status: done（2026-11-30；nightly `46311123015` success；8 条 IT 实跑 0 skip；合并 `76f0d5a`；main `ci-subset` `46312236030` / `nightly` `46312301752` 均 success）
Claimed by: Codex　Blocked by: 无
契约：无（测试工装修复；按 AGENTS.md「测试微调」免冻结契约与独立 Verifier；不改业务代码/判据）

## 现象

- `nightly` 自 2026-11-24 起连续失败；代表 run `46203350213`（HEAD `420288d`）。
- `shoppilot-ticket` 的 failsafe 报
  `TestEngine with ID 'junit-jupiter' failed to discover tests`，`Tests run: 0`。
- dumpstream 根因：`ClassNotFoundException: com.shoppilot.ticket.domain.Ticket`，
  解析 `PostgresTicketFlowIT` 时触发。

## 根因（两层）

1. `spring-boot:repackage` 在 `package` 阶段把主 artifact 换成 fat jar；failsafe 在
   `integration-test` 阶段把它放进 fork classpath
   （`target/shoppilot-ticket-1.1.0-SNAPSHOT.jar`）。fat jar 的本模块类在
   `BOOT-INF/classes/` 下，classpath 根上找不到 `Ticket`，JUnit 反射
   `PostgresTicketFlowIT` 签名时失败。surefire 在 `package` 前运行，看到的是
   `target/classes`，所以默认 `verify` 一直绿。
2. 修掉类发现后，8 条 IT 仍全部 skip：GitHub runner 的 Docker 要求最低 API 1.40，
   Spring Boot 3.3.5 管理的 Testcontainers 1.19.8 发 1.32，Testcontainers 判定
   Docker 不可用。

## 修法

- `shoppilot-ticket/pom.xml` 的 `integration` profile 给 failsafe 增加
  `additionalClasspathElements`，显式补 `${project.build.outputDirectory}`；
  不改 `spring-boot:repackage`、不改 artifact 名。
- 根 `pom.xml` 在 Spring Boot BOM 之前显式导入
  `org.testcontainers:testcontainers-bom:1.21.4`；1.21.4 先试 API 1.44、旧引擎
  回退 1.32。解析结果：Testcontainers 1.21.4 / docker-java 3.4.2。
- `PostgresTicketFlowIT` 改为每次仓储调用用 `TransactionTemplate` 包一个短事务：
  PG 大对象列必须在事务里读；`claim` 的 `@Modifying(flushAutomatically = true)`
  也需要事务。仍保持“每次调用各自 session”，不在同一 session 换租户。

## Verify

- 本机（Windows，Docker 29.5.3；仅本机用
  `TESTCONTAINERS_RYUK_DISABLED=true` 绕过 Docker Hub 500）：
  `.\mvnw.cmd -B -ntp -pl shoppilot-ticket -am verify -Pintegration -Dsurefire.skip=true`
  → BUILD SUCCESS，**8 tests / 0 failures / 0 errors / 0 skipped**。
- 修复前同一命令的 failsafe classpath 是 fat jar，`Ticket` ClassNotFound；
  修复后 failsafe 发现 3 个 IT 类。
- GitHub nightly（权威，分支 `codex/nightly-ticket-failsafe`，HEAD `0d7a3b3`）：
  run `46311123015` success；`PostgresSchemaIT` 3/3、`PostgresTicketFlowIT` 2/2、
  `RedisStreamsIT` 3/3；汇总 **8/0/0/0**。
- 合并后在 `main` 复跑：`ci-subset` run `46312236030` success（907/149）；
  nightly run `46312301752` success，`PostgresTicketFlowIT` 2/2、汇总 **8/0/0/0**。
- 全仓默认档：BOM 只改 test scope；改动前
  `.\mvnw.cmd -B -ntp verify` 已 BUILD SUCCESS（907/149）；nightly 的 `verify`
  阶段在 clean runner 上再次全量通过。

## 边界

- 本机 Docker 29 + Ryuk 镜像拉取受 Docker Hub 500 影响，本地用
  `TESTCONTAINERS_RYUK_DISABLED=true` 跑；GitHub runner 未禁用 Ryuk，容器清理正常。
- 不改集成用例的断言、镜像、超时；不改生产代码。
- 本票不关闭第三波；242–243 未开票。
