# ShopPilot Runbook

> 当前状态看 [`STATUS.md`](STATUS.md)；架构与缺口看 [`ARCHITECTURE.md`](ARCHITECTURE.md)。

## 1. 前置

- Docker（Compose v2）
- Python 3.11+（脚本与 demo）
- Ollama + `bge-m3`（约 1.2GB；容器档 demo/perf 只要求 embedding）
- 可选：JDK 21 + Maven wrapper（本机 JVM 开发路径）
- 可选：Node 22+（前端构建/浏览器门禁）

## 2. 起栈

```bash
python scripts/demo.py --up        # 生成 .env、起 full 档、等就绪、跑三场景
docker compose --profile full ps   # 看服务
curl http://127.0.0.1:8082/actuator/health
```

停：

```bash
python scripts/demo.py --down
# 或
docker compose --profile full down
```

Windows 本机 JVM：

```powershell
pwsh -NoProfile -File scripts/up.ps1
pwsh -NoProfile -File scripts/stop.ps1
```

容器内 Maven 默认走 `docker/maven-settings.xml`（Aliyun public）；内网要求 Nexus 时改该文件的 `<url>` 即可。若镜像站也不通，先在本机构建 jar，再走预构建运行时镜像：

```bash
mvnw -B -ntp -DskipTests package
python scripts/demo.py --prebuilt
```

## 3. 重置

- 演示数据：`docker compose --profile full down -v` 会删卷，下次 seed 重新来（**会丢工单/账号**）。
- 只清缓存：`POST /api/v1/support/ops/cache/flush`，带 `X-Ops-Token` 与任意已登录买家 JWT。
- 推进知识库纪元：`POST /api/v1/support/ops/epoch/bump`，之后必须重跑 ingest。
- 发布知识修订：工作台「发布」或 `POST /api/v1/support/ops/knowledge/revisions/{id}/publish`；网关持 `shoppilot:kb:publish:lock` 在同一请求内通过共享 `KnowledgeSnapshotIngest` 重建新纪元完整快照（文件语料 + 全部 PUBLISHED 修订），双写 Qdrant + ES 并推进纪元，**不需要重跑 ingest**。失败会落 `FAILED` 并显示「失败，可重试」，原 id `POST .../retry`。
- 每次发布都重建 target 纪元的完整快照，旧语料继续可检索；发布与全量 ingest 共用 `KnowledgeSnapshotIngest`，同步重建时延进入发布请求（历史全量 ingest ~32s，锁 lease 180s）。残余风险见 `docs/EVIDENCE.md`。
- ingest：full 档的一次性服务；本机路径 `pwsh -File scripts/ingest.ps1`。

## 4. 常见失败

| 现象 | 先查 |
|---|---|
| `docker compose` 报 required variable | 没有 `.env` 或占位符未替换：`python scripts/bootstrap_env.py --force` |
| Docker Hub 401 / `failed to authorize` / 拉 `eclipse-temurin` 超时 | 基础镜像走镜像站，不改 Dockerfile：在 `.env` 设 `SHOPPILOT_MAVEN_IMAGE=docker.1ms.run/library/maven:3.9-eclipse-temurin-21`、`SHOPPILOT_JRE_IMAGE=docker.1ms.run/library/eclipse-temurin:21-jre`；或先 `docker pull` 再 `docker tag` 成默认名 |
| 容器 build 时 Maven Central 握手失败 / 卡在 `dependency:go-offline` | Dockerfile 已把 central 指到 `docker/maven-settings.xml`（Aliyun）；换内网改 `<url>`；仍不通就 `mvnw -DskipTests package` + `python scripts/demo.py --prebuilt` |
| 端口被占（8082/8091/8092/16379/16333/19200） | 停旧栈；Windows 上还有 wslrelay 占标准端口，本项目用偏移端口 |
| 起不来且日志说非回环 + 默认凭证 | 占位符或仓库默认值仍在：`python scripts/bootstrap_env.py --force`，或绑定 127.0.0.1 |
| 容器名冲突（第二份克隆） | `COMPOSE_PROJECT_NAME` 换一个；容器名是全局唯一的 |
| 容器里 ingest 报 `request timed out` / `cudaMalloc failed` | Ollama 要能被容器访问：`OLLAMA_HOST=0.0.0.0:11434`；GPU 显存不足时用 `CUDA_VISIBLE_DEVICES=-1 OLLAMA_NUM_GPU=0`；CPU 慢时容器档设 `SHOPPILOT_EMBEDDING_TIMEOUT=30s` |
| 容器档 T001 的 90001 是 `NOT_FOUND` | 持久档默认不播演示段：容器 biz-mock 需 `SHOPPILOT_BIZMOCK_DEMO_SEED=true`（compose full 已默认给 true） |
| `mvnw package` 失败、jar 变成瘦包 | 服务还在跑，fat jar 被锁：先 `scripts/stop.ps1` / `demo.py --down` 再构建 |
| readiness 503 | ApplicationRunner 未跑完（seed/ingest/预热）；看 `docker compose logs gateway` |
| 问答恒“未在本店找到”/检索空 | 知识库未入库或纪元不一致：看 `/actuator/health/deps`，重跑 ingest |
| Ollama 相关 500/超时 | `ollama list` 是否有 `bge-m3`；`SHOPPILOT_LLM_MODE=local` 时才需要生成模型 |
| 调试台读数为 `-` | 未填 ops token；页面右上角输入 `SHOPPILOT_OPS_TOKEN` |
| 退款审核 403 | 必须用 `AGENT/ADMIN` 账号（`/auth/login`），ops token 不能审资金 |
| 并发退款只成功一笔 | 这是预期：DB 唯一索引 + 网关订单锁；另一路 `STATE_NOT_ALLOWED` |

## 5. 事故取证顺序

1. `docker compose --profile full ps`：谁在跑、谁 unhealthy。
2. 网关/业务/工单日志：`docker compose logs --since 10m gateway biz-mock ticket`。
3. `/actuator/health`（能不能放流量）与 `/actuator/health/deps`（这一轮齐不齐）分开看。
4. Redis 事件断流：`redis-cli MONITOR` 看客户端真实命令；不要只信健康检查。
5. 需要回滚：先 `down`，再 `git checkout <last-green>` 重建；数据库迁移回滚见 V9 的 `U9` 文件头。

## 6. 安全姿势

- `.env` 由 `bootstrap_env.py` 生成；`replace-with-*` 会被启动守卫拒绝。
- mock 身份签发只在回环注册，且请求期再验 remoteAddr/Host；容器档不注册。
- `/ops/**` 默认拒绝：需 `X-Ops-Token` 或 `AGENT/ADMIN`；`/ops/tickets/mine` 是买家白名单。
- 容器档一键体验买家/坐席：`SHOPPILOT_IDENTITY_DEMO_LOGIN_ENABLED=true`；只在网关端口绑 `127.0.0.1` 的演示栈使用，生产保持 false。
- 网关与中间件端口只发布到宿主回环；不要改成 0.0.0.0 对外。
- 资金动作（退款放行/驳回）只接受已验签坐席账号。

## 7. 平台入驻入口（B15-SP / 票 248 / ADR 0093）

平台运营者与店铺/租户分域：平台是运营方，**不是租户**，平台账号不是第四个 `UserRole`。
平台页、平台令牌与租户令牌分轨，调错路径即 401。

**入口**

| 入口 | 用途 |
| --- | --- |
| `/platform/`（及 `/platform`） | 平台页静态入口，匿名可加载；页内是**平台账号登录表单**（operator 用户名 + 口令），不是 ops token 输入框。令牌只放内存 |
| `POST /auth/platform-bootstrap` | **一次性**建首个具名平台账号：仅在 `platform_operators` 表为空时可用，带 `X-Ops-Token` 头，口令由调用方提供；表非空后恒 409。ops token **不得**用于任何平台业务写 |
| `POST /auth/platform/login` | 平台账号用户名 + 口令换平台令牌（`scope=PLATFORM`、无 `tid`/`cid`） |
| `/api/v1/support/platform/**` | 平台业务端点（列店/建店/启停/重发邀请码/审计），只认平台令牌；租户 JWT 与 ops token 调这里即 401/403 |

**环境变量**（从 shell 或 `.env` 读取；**不要把真实口令/令牌写进仓库或文档**）

- `SHOPPILOT_OPS_TOKEN`：仅用于一次性 bootstrap 的 `X-Ops-Token`。
- `SHOPPILOT_PLATFORM_USER`：首个平台 operator 的用户名。
- `SHOPPILOT_PLATFORM_PASSWORD`：该 operator 的登录口令（调用方提供，BCrypt 入库，仓库无默认口令）。
- `SHOPPILOT_DEMO_NEW_PASSWORD`：演示用首管理员/坐席通过一次性邀请码设置的新口令。

**平台令牌生命周期**：15 分钟 access，过期重新登录，**没有 refresh**；网关每请求经
`PlatformOperatorClient` 校验 operator `status=ACTIVE` 且令牌 `pv` 等于服务端 `password_version`，
状态/版本短 TTL 缓存 ≤5 秒——所以**停用或改密后旧令牌最多 5 秒仍可用**，这不是瞬时吊销。

**目录可见性与 fail-closed**：建店默认 `DRAFT`，置 `ACTIVE` 后首页/公共目录同实例立刻可见、跨实例
≤5 秒。biz-mock 不可达时：平台写/公共目录/店铺资料均 502，新买家会话 503 `tenant.catalog.unavailable`，
限流走默认 QPS 回退（降载例外，不是「该店 ACTIVE」的授权证据）。这是 ADR 0093 / owner D2 已接受的取舍，
不要改回静态 fail-open。

**验证脚本**（栈已起时）：

```powershell
pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1
```

脚本从上述环境变量取值，缺变量 exit 2 并点名；证据落 `eval/results/platform-onboarding-<stamp>/`。
PowerShell 语法检查用 `pwsh -NoProfile -File scripts/check-ps-syntax.ps1`（本机 PATH 无 pwsh 时用仓库内便携 7）。
