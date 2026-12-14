# B15-SP 平台入驻演示证据

- HEAD: 1a13c180293d82c4233cfaab8348d22ea4cd5558
- Tenant: T083883
- Duration: 38.79 s
- PASS/FAIL/SKIP: 42/0/0

| Step | Status | At(s) | Detail |
| --- | --- | --- | --- |
| bootstrap | PASS | 0.48 | HTTP 201（409=已初始化，一次性语义） |
| platform-login | PASS | 0.57 | HTTP 200；scope=PLATFORM 且无 tid/cid；令牌只留内存 |
| identity-boundary-anon-401 | PASS | 0.58 | HTTP 401 |
| identity-boundary-ops-token | PASS | 0.59 | HTTP 401 |
| identity-boundary-platform-to-ops-401 | PASS | 0.6 | HTTP 401 |
| tenant-create | PASS | 0.74 | HTTP 201；status=DRAFT；邀请码只留内存 |
| duplicate-tenant-409 | PASS | 0.75 | HTTP 409 |
| catalog-excludes-draft | PASS | 0.77 | HTTP 200；DRAFT 不在目录 |
| weak-password-400 | PASS | 0.78 | HTTP 400；弱口令被拒 |
| first-admin-activate | PASS | 0.87 | HTTP 200；首管理员已设密 |
| tenant-admin-login | PASS | 0.95 | HTTP 200 |
| identity-boundary-tenant-admin-401 | PASS | 0.96 | HTTP 401 |
| admin-me-capabilities | PASS | 0.97 | role=ADMIN；capabilities 含 STAFF/TENANTS |
| tenant-enable | PASS | 0.99 | HTTP 200 |
| catalog-visible-within-5s | PASS | 1 | HTTP 200；耗时 1 s |
| store-profile-db-name | PASS | 1.04 | HTTP 200；name 来自 DB |
| staff-create | PASS | 1.11 | HTTP 201；邀请码只留内存；expiresAt=2026-12-21T08:58:49.576534100Z |
| staff-activate | PASS | 1.18 | HTTP 200 |
| staff-login | PASS | 1.26 | HTTP 200 |
| staff-me-no-staff | PASS | 1.28 | role=AGENT；capabilities 不含 STAFF |
| staff-list-403 | PASS | 1.28 | HTTP 403 |
| platform-audit-ledger | PASS | 1.32 | 具名 actor + authenticated=true；detail 无码/口令/令牌 |
| tenant-audit-ledger | PASS | 1.38 | 内部 token + 租户上下文；具名 + authenticated=true；detail 无敏感值 |
| buyer-register | PASS | 1.46 | HTTP 200；买家令牌只留内存 |
| tenant-disable | PASS | 1.49 | HTTP 200 |
| disabled-catalog-excludes | PASS | 7.51 | HTTP 200；DISABLED 不在目录 |
| disabled-profile-404 | PASS | 7.53 | HTTP 404 |
| disabled-chat-429 | PASS | 7.53 | HTTP 429（tenant.not_active；非目录 503） |
| tenant-re-enable | PASS | 7.56 | HTTP 200；恢复 ACTIVE |
| bizmock-unreachable-write-502 | PASS | 7.64 | HTTP 502（seam）；无新增租户 |
| bizmock-unreachable-zero-side-effects | PASS | 7.65 | 平台列表无误建租户 |
| bizmock-recovery-next-write | PASS | 7.74 | HTTP 201；恢复后下一次成功 |
| bizmock-down-catalog-502 | PASS | 16.43 | HTTP 502 |
| bizmock-down-profile-502 | PASS | 16.44 | HTTP 502 |
| bizmock-down-chat-503 | PASS | 16.46 | HTTP 503；含 tenant.catalog.unavailable；无 X-Fallback-Ticket/Retry-After |
| bizmock-down-chat-stream-503 | PASS | 16.47 | HTTP 503；SSE 空体；无 NPE/无 500 |
| bizmock-down-webhook-503 | PASS | 16.48 | HTTP 503；响应体含 tenant.catalog.unavailable |
| bizmock-down-email-503 | PASS | 16.5 | HTTP 503；响应体含 tenant.catalog.unavailable |
| bizmock-down-widget-503 | PASS | 16.5 | HTTP 503；响应体含 tenant.catalog.unavailable（visitor=demo-visitor-T083883） |
| bizmock-down-widget-empty | PASS | 16.51 | HTTP 200；status=EMPTY；零会话/零消息 |
| bizmock-restart | PASS | 38.26 | HTTP 200；演示进程已恢复 |
| bizmock-recovery-chat-after-restart | PASS | 38.72 | HTTP 200；answer 非空（45 字符）；无 tenant.catalog.unavailable/降级工单 |

## 演示边界（§9.5）
- 单实例 + 本机栈；多实例只声明 ≤TTL。
- 平台令牌无 refresh（15 分钟过期重登）；真实邮件/短信投递、平台账号自助注册/审计大屏、多店铺、SP-CH、租户删除不在本轮。
- 唯一租户号，不手工 SQL 清理；失败路径无法执行时显式 skip，不写成 pass。
- 浏览器首页/员工页人工观察不在脚本内；替代验证：JS 单测 + 静态入口断言 + 目录/资料 HTTP 读数。
- biz-mock 真实停服导致平台进程缓存尚未过期时的 5s 窗口由 JVM 测试覆盖；脚本停服后等待 >5s 取稳态读数。
- 真实停服重启后 H2 内存库被清空（演示租户随之消失），「恢复后下一次聊天成功」以 T001 新买家注册后实测。

说明：令牌/口令/邀请码/internal token 明文不写入任何证据文件；audit detail 只记录动作与键名。
