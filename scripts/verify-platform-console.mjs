// B17-SP 平台控制台活体冒烟（契约 §6.7 / AC14）：SP-5 审计查询 + SP-6 租户生命周期 UI。
//
// 用法（PowerShell）：
//   $env:NODE_PATH="<repo>\.tools\node_modules"
//   $env:SHOPPILOT_PLATFORM_BASE="http://127.0.0.1:8082"
//   $env:SHOPPILOT_PLATFORM_USER="<平台账号>"
//   $env:SHOPPILOT_PLATFORM_PASSWORD="<平台口令>"
//   node scripts/verify-platform-console.mjs
//
// 前置：网关 8082 + biz-mock 8091 已起，平台账号已存在（bootstrap 不是本脚本职责）。
// 脚本不驱动模型、不依赖 Ollama，也不打印/落盘任何令牌、口令或邀请码。
// 退出码：0 全过；1 至少一条断言失败；2 缺少 env / Playwright / 浏览器。
import { createRequire } from 'node:module'
import { requireEnv } from './lib-dotenv.mjs'

const BASE = (process.env.SHOPPILOT_PLATFORM_BASE || 'http://127.0.0.1:8082').replace(/\/$/, '')
const USER = requireEnv('SHOPPILOT_PLATFORM_USER',
  '缺少 SHOPPILOT_PLATFORM_USER：请在环境变量或 .env 里提供平台账号后再跑。')
const PASSWORD = requireEnv('SHOPPILOT_PLATFORM_PASSWORD',
  '缺少 SHOPPILOT_PLATFORM_PASSWORD：请在环境变量或 .env 里提供平台口令后再跑。')

let chromium
try {
  ({ chromium } = createRequire(import.meta.url)('playwright'))
} catch (error) {
  console.error('缺少 Playwright：请设置 NODE_PATH 指向 <repo>\\.tools\\node_modules 后再跑。')
  process.exit(2)
}

let browser
try {
  browser = await chromium.launch()
} catch (error) {
  console.error('无法启动 Playwright Chromium：请检查 .tools 下的浏览器安装。')
  process.exit(2)
}

const results = []
const check = (name, ok, detail = '') => {
  results.push({ name, ok, detail })
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`)
}

const TENANTS_RE = /\/api\/v1\/support\/platform\/tenants(\?.*)?$/
const TENANT_STATUS_RE = /\/api\/v1\/support\/platform\/tenants\/[^/]+\/status$/
const AUDIT_RE = /\/api\/v1\/support\/platform\/audit(\?.*)?$/

let page
const pageErrors = []
const statusRequests = []
const auditRequests = []

async function storageSnapshot(target) {
  return target.evaluate(() => ({
    localKeys: Object.keys(localStorage),
    sessionKeys: Object.keys(sessionStorage),
    cookie: document.cookie,
    serialized: JSON.stringify({ ...localStorage, ...sessionStorage }) + '|' + document.cookie + '|' + location.href,
  }))
}

async function loginFromForm(target, { expectConsole = true } = {}) {
  await target.fill('#login-username', USER)
  await target.fill('#login-password', PASSWORD)
  const [response] = await Promise.all([
    target.waitForResponse((res) => res.url().endsWith('/auth/platform/login')
      && res.request().method() === 'POST'),
    target.click('#login-submit'),
  ])
  let body = {}
  try { body = await response.json() } catch { body = {} }
  if (expectConsole) {
    await target.waitForSelector('#console-view:not([hidden])', { timeout: 15000 })
  }
  return { status: response.status(), token: body.token || '', username: body.username || '' }
}

function rowFor(tenantId) {
  return page.locator(`#tenants-body tr[data-tenant-id="${tenantId}"]`)
}

async function waitTenantStatus(tenantId, status) {
  await page.waitForFunction(
    ([id, want]) => document.querySelector(`#tenants-body tr[data-tenant-id="${id}"]`)?.dataset.status === want,
    [tenantId, status],
    { timeout: 15000 },
  )
}

async function openDisableDialogFor(tenantId) {
  await rowFor(tenantId).getByRole('button', { name: '停用' }).click()
  await page.waitForSelector('#confirm-dialog:not([hidden])', { timeout: 5000 })
}

try {
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } })
  page.on('pageerror', (error) => pageErrors.push(String(error)))
  page.on('request', (request) => {
    if (TENANT_STATUS_RE.test(request.url()) && request.method() === 'POST') statusRequests.push(request.url())
    if (AUDIT_RE.test(request.url()) && request.method() === 'GET') auditRequests.push(request.url())
  })

  // ── 1. AC2：匿名壳、登录、内存令牌、刷新回登录 ────────────────────────
  await page.goto(BASE + '/platform/', { waitUntil: 'load' })
  check('匿名打开 /platform/ 只显示登录卡片',
    await page.locator('#login-view').isVisible() && !(await page.locator('#console-view').isVisible()))

  const login = await loginFromForm(page)
  check('平台账号登录成功进入控制台', login.status === 200 && login.token.length > 0, `HTTP ${login.status}`)
  await page.locator('#tenants-body tr').first().waitFor({ state: 'visible', timeout: 15000 })
  check('登录后租户列表已加载', (await page.locator('#tenants-body tr').count()) > 0)
  const afterLoginStorage = await storageSnapshot(page)
  check('运行期不写 storage / cookie',
    afterLoginStorage.localKeys.length === 0 && afterLoginStorage.sessionKeys.length === 0
      && afterLoginStorage.cookie === '')
  check('页面 URL 不含令牌或查询令牌',
    !page.url().includes('token') && !page.url().includes(login.token.slice(0, 12)))
  const tokenInGlobal = await page.evaluate(() => typeof window.platformToken !== 'undefined')
  check('令牌不挂全局 window.platformToken', !tokenInGlobal)

  // ── 2. AC8：建店 + 一次性邀请码 + 校验/清除 ───────────────────────────
  const tenantId = 'T' + String(Date.now()).slice(-6)
  const tenantName = '控制台冒烟店-' + tenantId
  const adminUsername = 'admin-' + tenantId

  // 前端校验：非法租户号不发请求
  await page.fill('#tenant-id', 'BAD')
  await page.fill('#tenant-name', tenantName)
  await page.fill('#tenant-admin-username', adminUsername)
  await page.click('#create-tenant-submit')
  check('前端校验拦住非法租户号',
    (await page.locator('#create-tenant-msg').innerText()).includes('租户号需形如'))
  check('非法租户号未发出建店请求', (await rowFor(tenantId).count()) === 0)

  await page.fill('#tenant-id', tenantId)
  await page.fill('#tenant-name', tenantName)
  await page.selectOption('#tenant-domain', 'ECOMMERCE')
  await page.fill('#tenant-qps', '120')
  await page.fill('#tenant-admin-username', adminUsername)
  await page.fill('#tenant-admin-display-name', '首管理员')
  const [createResponse] = await Promise.all([
    page.waitForResponse((res) => TENANTS_RE.test(res.url()) && res.request().method() === 'POST'),
    page.click('#create-tenant-submit'),
  ])
  let createBody = {}
  try { createBody = await createResponse.json() } catch { createBody = {} }
  check('建店返回 201 且 status=DRAFT',
    createResponse.status() === 201 && createBody.status === 'DRAFT'
      && createBody.tenantId === tenantId && createBody.name === tenantName,
    `HTTP ${createResponse.status()}`)
  const invite = createBody.activation || {}
  const inviteCode = invite.code || ''
  check('201 响应含首管理员邀请码与过期时间',
    Boolean(invite.code) && invite.username === adminUsername && Boolean(invite.expiresAt))
  await rowFor(tenantId).waitFor({ state: 'visible', timeout: 15000 })
  check('新租户以 DRAFT 出现在列表',
    (await rowFor(tenantId).innerText()).includes('草稿')
      && (await rowFor(tenantId).getAttribute('data-status')) === 'DRAFT')
  await page.waitForSelector('#invite-panel:not([hidden])', { timeout: 5000 })
  check('一次性邀请码面板显示用户名/邀请码/过期时间',
    (await page.locator('#invite-username').innerText()) === adminUsername
      && (await page.locator('#invite-code').innerText()) === inviteCode
      && (await page.locator('#invite-expires').innerText()).length > 0)
  const inviteStorage = await storageSnapshot(page)
  check('邀请码不在 storage / cookie / URL',
    !inviteStorage.serialized.includes(inviteCode) && !page.url().includes(inviteCode))
  await page.click('#invite-dismiss')
  await page.waitForSelector('#invite-panel', { state: 'hidden', timeout: 5000 })
  const codeStillVisible = await page.evaluate((code) => document.body.innerText.includes(code), inviteCode)
  check('点击「我已保存」后 DOM 不再包含邀请码', !codeStillVisible)

  // ── 3. AC9：重复租户号 409 保留表单与列表行数 ────────────────────────
  const rowsBeforeDup = await page.locator('#tenants-body tr').count()
  await page.fill('#tenant-id', tenantId)
  await page.fill('#tenant-name', tenantName + '-重复')
  await page.fill('#tenant-admin-username', adminUsername + '-2')
  const [dupResponse] = await Promise.all([
    page.waitForResponse((res) => TENANTS_RE.test(res.url()) && res.request().method() === 'POST'),
    page.click('#create-tenant-submit'),
  ])
  await page.waitForFunction(() => {
    const text = document.getElementById('create-tenant-msg')?.textContent || ''
    return text.includes('租户号已存在')
  }, null, { timeout: 5000 })
  check('重复租户号命中 409 并显示服务端 message',
    dupResponse.status() === 409
      && (await page.locator('#create-tenant-msg').innerText()).includes('租户号已存在'),
    `HTTP ${dupResponse.status()}`)
  check('409 保留表单输入且列表行数不变',
    (await page.locator('#tenant-id').inputValue()) === tenantId
      && (await page.locator('#tenant-name').inputValue()) === tenantName + '-重复'
      && (await page.locator('#tenants-body tr').count()) === rowsBeforeDup)

  // ── 4. AC7 / AC10：状态动作、二次确认、失败保留、401 回登录 ──────────
  check('DRAFT 行只有「启用」动作',
    (await rowFor(tenantId).locator('button').allInnerTexts()).join('|') === '启用')
  const [enableResponse] = await Promise.all([
    page.waitForResponse((res) => TENANT_STATUS_RE.test(res.url()) && res.request().method() === 'POST'),
    rowFor(tenantId).getByRole('button', { name: '启用' }).click(),
  ])
  await waitTenantStatus(tenantId, 'ACTIVE')
  check('启用后行状态为 ACTIVE 且动作变为「停用」',
    enableResponse.status() === 200
      && (await rowFor(tenantId).innerText()).includes('已启用')
      && (await rowFor(tenantId).locator('button').allInnerTexts()).join('|') === '停用')

  const beforeCancel = statusRequests.length
  await openDisableDialogFor(tenantId)
  check('停用二次确认文案含买家端不可见',
    (await page.locator('#confirm-text').innerText()).includes('停用后首页/买家端不再可见'))
  await page.click('#confirm-cancel')
  await page.waitForSelector('#confirm-dialog', { state: 'hidden', timeout: 5000 })
  await page.waitForTimeout(200)
  check('取消二次确认不发状态请求且状态不变',
    statusRequests.length === beforeCancel
      && (await rowFor(tenantId).getAttribute('data-status')) === 'ACTIVE')

  await openDisableDialogFor(tenantId)
  const [disableResponse] = await Promise.all([
    page.waitForResponse((res) => TENANT_STATUS_RE.test(res.url()) && res.request().method() === 'POST'),
    page.click('#confirm-ok'),
  ])
  await waitTenantStatus(tenantId, 'DISABLED')
  check('确认后租户变为 DISABLED 且动作变为「启用」',
    disableResponse.status() === 200
      && (await rowFor(tenantId).innerText()).includes('已停用')
      && (await rowFor(tenantId).locator('button').allInnerTexts()).join('|') === '启用')

  const [reenableResponse] = await Promise.all([
    page.waitForResponse((res) => TENANT_STATUS_RE.test(res.url()) && res.request().method() === 'POST'),
    rowFor(tenantId).getByRole('button', { name: '启用' }).click(),
  ])
  await waitTenantStatus(tenantId, 'ACTIVE')
  check('DISABLED → ACTIVE 可再次启用', reenableResponse.status() === 200)

  // 状态写失败：502 保留原行与状态，显示错误 + 重试
  await page.route(TENANT_STATUS_RE, (route) => route.fulfill({
    status: 502,
    contentType: 'application/json',
    body: JSON.stringify({ code: 'downstream_unreachable', message: '业务系统不可达' }),
  }))
  await openDisableDialogFor(tenantId)
  await page.click('#confirm-ok')
  await page.waitForSelector('#tenants-error:not([hidden])', { timeout: 5000 })
  check('状态写 502 显示平台服务不可达且保留原状态',
    (await page.locator('#tenants-error-text').innerText()).includes('平台服务不可达')
      && (await rowFor(tenantId).getAttribute('data-status')) === 'ACTIVE'
      && (await rowFor(tenantId).innerText()).includes('已启用'))
  await page.unroute(TENANT_STATUS_RE)
  await page.click('#tenants-retry')
  await page.waitForFunction(() => document.getElementById('tenants-error')?.hidden === true,
    null, { timeout: 15000 })

  // ── 5. AC4 / AC5 / AC6：审计页签、组合过滤、502 保留旧数据 ──────────
  await page.route(AUDIT_RE, (route) => route.fulfill({
    status: 502,
    contentType: 'application/json',
    body: JSON.stringify({ code: 'downstream_unreachable', message: '平台审计不可达' }),
  }))
  await page.click('#tab-audit')
  await page.waitForSelector('#audit-error:not([hidden])', { timeout: 5000 })
  const firstAuditUrl = auditRequests.at(-1) || ''
  check('首次进入审计页签默认请求 limit=50',
    firstAuditUrl.includes('/api/v1/support/platform/audit?limit=50')
      && !firstAuditUrl.includes('action=') && !firstAuditUrl.includes('operator=')
      && !firstAuditUrl.includes('objectId='),
    firstAuditUrl.includes('limit=50') ? 'limit=50' : 'missing limit=50')
  check('首次审计 502 显示错误态 + 重试',
    (await page.locator('#audit-error-text').innerText()).includes('平台服务不可达')
      && await page.locator('#audit-retry').isVisible()
      && !(await page.locator('#audit-empty').isVisible()))

  await page.unroute(AUDIT_RE)
  await page.click('#audit-retry')
  await page.waitForSelector('#audit-body tr', { timeout: 15000 })
  const afterRetry = await page.locator('#audit-body tr').allInnerTexts()
  const loginRow = page.locator('#audit-body tr').filter({ hasText: 'PLATFORM_LOGIN_SUCCEEDED' })
  check('审计默认结果含 PLATFORM_LOGIN_SUCCEEDED 且为当前账号/已认证',
    afterRetry.some((text) => text.includes('PLATFORM_LOGIN_SUCCEEDED'))
      && (await loginRow.count()) > 0
      && (await loginRow.first().innerText()).includes('已认证')
      && (await loginRow.first().innerText()).includes('PLATFORM_LOGIN_SUCCEEDED'))
  check('审计标题声明当前账本与最近条数',
    (await page.locator('#audit-heading').innerText()).includes('最近 50 条')
      && (await page.locator('#audit-panel').innerText()).includes('当前账本'))

  const beforeFilterRequests = auditRequests.length
  await page.fill('#audit-action', 'PLATFORM_TENANT_CREATED')
  await page.fill('#audit-operator', USER)
  await page.fill('#audit-object-id', tenantId)
  await page.selectOption('#audit-limit', '100')
  await page.click('#audit-submit')
  await page.waitForFunction(() => document.getElementById('audit-heading')?.textContent?.includes('最近 100 条'),
    null, { timeout: 15000 })
  const combinedUrl = auditRequests.slice(beforeFilterRequests).at(-1) || ''
  let combinedParams = new URLSearchParams()
  try { combinedParams = new URL(combinedUrl).searchParams } catch { combinedParams = new URLSearchParams() }
  check('组合过滤请求带 action+operator+objectId+limit',
    combinedParams.get('action') === 'PLATFORM_TENANT_CREATED'
      && combinedParams.get('operator') === USER
      && combinedParams.get('objectId') === tenantId
      && combinedParams.get('limit') === '100')
  await page.waitForSelector('#audit-body tr', { timeout: 15000 })
  const filteredRows = await page.locator('#audit-body tr').allInnerTexts()
  check('组合过滤只返回该租户的 PLATFORM_TENANT_CREATED',
    filteredRows.length > 0
      && filteredRows.every((text) => text.includes('PLATFORM_TENANT_CREATED')
        && text.includes(tenantId) && text.includes(USER)))

  const rowsBeforeAuditError = filteredRows.length
  await page.route(AUDIT_RE, (route) => route.fulfill({
    status: 502,
    contentType: 'application/json',
    body: JSON.stringify({ code: 'downstream_unreachable', message: '平台审计不可达' }),
  }))
  await page.click('#audit-submit')
  await page.waitForSelector('#audit-error:not([hidden])', { timeout: 5000 })
  check('审计 502 时保留已有数据并显示错误条',
    (await page.locator('#audit-body tr').count()) === rowsBeforeAuditError
      && (await page.locator('#audit-error-text').innerText()).includes('平台服务不可达'))
  await page.unroute(AUDIT_RE)
  await page.click('#audit-retry')
  await page.waitForFunction(() => document.getElementById('audit-error')?.hidden === true,
    null, { timeout: 15000 })
  check('审计重试后错误条消失且数据仍在',
    (await page.locator('#audit-body tr').count()) === rowsBeforeAuditError)

  // ── 6. AC3：平台 API 401 → 回登录并提示会话失效 ──────────────────────
  await page.click('#tab-tenants')
  await page.route(TENANTS_RE, (route) => route.fulfill({
    status: 401,
    contentType: 'application/json',
    body: JSON.stringify({ code: 'unauthorized', message: 'invalid or expired platform token' }),
  }))
  await page.click('#logout-button')
  await page.waitForSelector('#login-view:not([hidden])', { timeout: 5000 })
  check('退出登录回登录卡片且 storage / cookie 为空',
    !(await page.locator('#console-view').isVisible())
      && (await storageSnapshot(page)).localKeys.length === 0
      && (await storageSnapshot(page)).sessionKeys.length === 0)
  await page.fill('#login-username', USER)
  await page.fill('#login-password', PASSWORD)
  await page.click('#login-submit')
  await page.waitForFunction(() => {
    const text = document.getElementById('login-msg')?.textContent || ''
    return text.includes('平台会话已失效，请重新登录')
  }, null, { timeout: 15000 })
  check('平台 API 401 关闭控制台并显示会话失效',
    await page.locator('#login-view').isVisible()
      && !(await page.locator('#console-view').isVisible())
      && (await page.locator('#login-msg').innerText()).includes('平台会话已失效，请重新登录'))
  await page.unroute(TENANTS_RE)

  // ── 7. AC2：刷新页面回登录（令牌不持久化） ───────────────────────────
  const secondLogin = await loginFromForm(page)
  check('401 后重新登录可恢复控制台令牌',
    secondLogin.status === 200 && secondLogin.token.length > 0, `HTTP ${secondLogin.status}`)
  await page.reload({ waitUntil: 'load' })
  check('刷新页面回登录卡片（令牌只在内存）',
    await page.locator('#login-view').isVisible()
      && !(await page.locator('#console-view').isVisible())
      && (await storageSnapshot(page)).localKeys.length === 0
      && (await storageSnapshot(page)).sessionKeys.length === 0)
  check('浏览器无未捕获异常', pageErrors.length === 0, pageErrors.join(' | ').slice(0, 180))
} catch (error) {
  results.push({ name: '脚本执行完成', ok: false, detail: '' })
  console.error('ABORTED: ' + (error && error.message ? error.message : String(error)))
} finally {
  if (browser) await browser.close()
}

const failed = results.filter((result) => !result.ok)
console.log(`\n平台控制台冒烟：PASS ${results.length - failed.length} / FAIL ${failed.length}`)
process.exit(failed.length === 0 ? 0 : 1)
