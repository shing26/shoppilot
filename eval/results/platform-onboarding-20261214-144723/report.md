# B15-SP 平台入驻演示证据

- HEAD: ca0e8fc9ddf62e131754d7ca0816933011b024e5
- Tenant: T065521
- Duration: 38.01 s
- PASS/FAIL/SKIP: 35/0/0

| Step | Status | At(s) | Detail |
| --- | --- | --- | --- |
| bootstrap | PASS | 0.48 | HTTP 201（409=已初始化，一次性语义） |
| platform-login | PASS | 0.68 | HTTP 200；scope=PLATFORM 且无 tid/cid；令牌只留内存 |
| identity-boundary-anon-401 | PASS | 0.7 | HTTP 401 |
| identity-boundary-ops-token | PASS | 0.71 | HTTP 401 |
| identity-boundary-platform-to-ops-401 | PASS | 0.74 | HTTP 401 |
| tenant-create | PASS | 0.94 | HTTP 201；status=DRAFT；邀请码只留内存 |
| duplicate-tenant-409 | PASS | 0.96 | HTTP 409 |
| catalog-excludes-draft | PASS | 0.98 | HTTP 200；DRAFT 不在目录 |
| weak-password-400 | PASS | 1 | HTTP 400；弱口令被拒 |
| first-admin-activate | PASS | 1.09 | HTTP 200；首管理员已设密 |
| tenant-admin-login | PASS | 1.2 | HTTP 200 |
| identity-boundary-tenant-admin-401 | PASS | 1.21 | HTTP 401 |
| admin-me-capabilities | PASS | 1.23 | role=ADMIN；capabilities 含 STAFF/TENANTS |
| tenant-enable | PASS | 1.25 | HTTP 200 |
| catalog-visible-within-5s | PASS | 1.26 | HTTP 200；耗时 1.26 s |
| store-profile-db-name | PASS | 1.28 | HTTP 200；name 来自 DB |
| staff-create | PASS | 1.36 | HTTP 201；邀请码只留内存；expiresAt=2026-12-21T06:47:24.711376700Z |
| staff-activate | PASS | 1.45 | HTTP 200 |
| staff-login | PASS | 1.53 | HTTP 200 |
| staff-me-no-staff | PASS | 1.54 | role=AGENT；capabilities 不含 STAFF |
| staff-list-403 | PASS | 1.55 | HTTP 403 |
| platform-audit-ledger | PASS | 1.63 | 具名 actor + authenticated=true；detail 无码/口令/令牌 |
| tenant-audit-ledger | PASS | 1.71 | 内部 token + 租户上下文；具名 + authenticated=true；detail 无敏感值 |
| tenant-disable | PASS | 1.73 | HTTP 200 |
| disabled-catalog-excludes | PASS | 7.75 | HTTP 200；DISABLED 不在目录 |
| disabled-profile-404 | PASS | 7.77 | HTTP 404 |
| tenant-re-enable | PASS | 7.8 | HTTP 200；恢复 ACTIVE |
| buyer-register | PASS | 7.89 | HTTP 200；买家令牌只留内存 |
| bizmock-unreachable-write-502 | PASS | 7.96 | HTTP 502（seam）；无新增租户 |
| bizmock-unreachable-zero-side-effects | PASS | 7.98 | 平台列表无误建租户 |
| bizmock-recovery-next-write | PASS | 8.05 | HTTP 201；恢复后下一次成功 |
| bizmock-down-catalog-502 | PASS | 16.45 | HTTP 502 |
| bizmock-down-profile-502 | PASS | 16.46 | HTTP 502 |
| bizmock-down-chat-503 | PASS | 16.49 | HTTP 503；响应体含 tenant.catalog.unavailable |
| bizmock-restart | PASS | 37.95 | HTTP 200；演示进程已恢复 |

## 演示边界（§9.5）
- 单实例 + 本机栈；多实例只声明 ≤TTL。
- 平台令牌无 refresh（15 分钟过期重登）；真实邮件/短信投递、平台账号自助注册/审计大屏、多店铺、SP-CH、租户删除不在本轮。
- 唯一租户号，不手工 SQL 清理；失败路径无法执行时显式 skip，不写成 pass。
- 浏览器首页/员工页人工观察不在脚本内；替代验证：JS 单测 + 静态入口断言 + 目录/资料 HTTP 读数。
- biz-mock 真实停服导致平台进程缓存尚未过期时的 5s 窗口由 JVM 测试覆盖；脚本停服后等待 >5s 取稳态读数。

说明：令牌/口令/邀请码/internal token 明文不写入任何证据文件；audit detail 只记录动作与键名。
