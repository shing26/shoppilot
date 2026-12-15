const $ = (id) => document.getElementById(id)

const DOMAIN_LABELS = { ECOMMERCE: '电商', HOTEL: '酒店' }
const STATUS_LABELS = { DRAFT: '草稿', ACTIVE: '已启用', DISABLED: '已停用' }
const STATUS_BADGES = { DRAFT: 'badge-draft', ACTIVE: 'badge-active', DISABLED: 'badge-disabled' }

// 平台令牌只保存在这个模块闭包里，不挂全局、不落盘。
let platformToken = null
let sessionEpoch = 0

let tenants = []
let tenantsLoaded = false
let tenantsLoading = false
let auditRows = []
let auditLoaded = false
let auditLoading = false
let activeTab = 'tenants'
let inviteCode = null
let pendingDisable = null
let lastAuditQuery = null

function el(tag, className, text) {
  const node = document.createElement(tag)
  if (className) node.className = className
  if (text !== undefined && text !== null) node.textContent = String(text)
  return node
}

function textOrDash(value) {
  if (value === null || value === undefined) return '—'
  const text = String(value)
  return text.trim() === '' ? '—' : text
}

function formatTime(value) {
  if (value === null || value === undefined || value === '') return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  return date.toLocaleString('zh-CN', { hour12: false })
}

function timeCell(value) {
  const cell = el('td', 'mono', formatTime(value))
  if (value) cell.title = String(value)
  return cell
}

function setLoginMessage(text, kind) {
  const msg = $('login-msg')
  msg.className = kind ? ('msg ' + kind) : 'msg'
  msg.textContent = text || ''
}

function describeError(result, prefix) {
  if (result.status === 0) return result.message || '无法连接网关，请稍后重试'
  if (result.status >= 500) {
    return '平台服务不可达：' + (result.message || ('HTTP ' + result.status))
  }
  return prefix + '：' + (result.message || ('HTTP ' + result.status))
}

function domainLabel(domain) {
  return DOMAIN_LABELS[domain] || textOrDash(domain)
}

function statusLabel(status) {
  return STATUS_LABELS[status] || textOrDash(status)
}

function tenantBadge(status) {
  const badge = el('span', 'badge ' + (STATUS_BADGES[status] || ''), statusLabel(status))
  badge.dataset.status = status || ''
  return badge
}

async function platformApi(path, options) {
  const opts = options || {}
  const headers = {}
  if (opts.body !== undefined && opts.body !== null) headers['Content-Type'] = 'application/json'
  if (platformToken) headers['Authorization'] = 'Bearer ' + platformToken
  let response
  try {
    response = await fetch(path, {
      method: opts.method || 'GET',
      headers,
      body: opts.body !== undefined && opts.body !== null ? opts.body : undefined
    })
  } catch (networkError) {
    return { ok: false, status: 0, message: '无法连接网关，请稍后重试', body: null, text: '' }
  }
  let text = ''
  try {
    text = await response.text()
  } catch (readError) {
    text = ''
  }
  let body = null
  if (text) {
    try {
      body = JSON.parse(text)
    } catch (parseError) {
      body = null
    }
  }
  const message = body && typeof body.message === 'string' ? body.message : ''
  if (response.status === 401) {
    handleUnauthorized()
    return { ok: false, status: 401, message, handled: true, body, text }
  }
  return { ok: response.ok, status: response.status, message, body, text }
}

function clearInvite() {
  inviteCode = null
  $('invite-username').textContent = ''
  $('invite-code').textContent = ''
  $('invite-expires').textContent = ''
  $('invite-expires').removeAttribute('title')
  $('invite-msg').className = 'msg'
  $('invite-msg').textContent = ''
  $('invite-copy').disabled = false
  $('invite-panel').hidden = true
}

function showInvite(activation) {
  const code = activation && activation.code ? String(activation.code) : ''
  inviteCode = code || null
  $('invite-username').textContent = activation && activation.username ? String(activation.username) : '—'
  $('invite-code').textContent = code || '—'
  const expires = activation && activation.expiresAt ? String(activation.expiresAt) : ''
  $('invite-expires').textContent = formatTime(expires)
  if (expires) $('invite-expires').title = expires
  $('invite-msg').className = 'msg'
  $('invite-msg').textContent = ''
  $('invite-copy').disabled = !code
  $('invite-panel').hidden = false
}

function setInviteMessage(text, kind) {
  const msg = $('invite-msg')
  msg.className = kind ? ('msg ' + kind) : 'msg'
  msg.textContent = text || ''
}

async function copyInviteCode() {
  if (!inviteCode) return
  try {
    if (!navigator.clipboard || !navigator.clipboard.writeText) throw new Error('clipboard unavailable')
    await navigator.clipboard.writeText(inviteCode)
    setInviteMessage('已复制到剪贴板。', 'ok')
  } catch (copyError) {
    setInviteMessage('复制失败，请手动选择邀请码文本。', 'err')
  }
}

function clearTenantsError() {
  $('tenants-error-text').textContent = ''
  $('tenants-error').hidden = true
}

function showTenantsError(text) {
  $('tenants-error-text').textContent = text
  $('tenants-error').hidden = false
  $('tenants-empty').hidden = true
  $('tenants-status').textContent = ''
  $('tenants-status').className = 'msg'
}

function clearAuditError() {
  $('audit-error-text').textContent = ''
  $('audit-error').hidden = true
}

function showAuditError(text) {
  $('audit-error-text').textContent = text
  $('audit-error').hidden = false
  $('audit-empty').hidden = true
  $('audit-status').textContent = ''
  $('audit-status').className = 'msg'
}

function setAuditBusy(busy) {
  $('audit-submit').disabled = busy
  $('audit-reset').disabled = busy
  $('audit-retry').disabled = busy
}

function resetConsoleData() {
  sessionEpoch += 1
  tenants = []
  tenantsLoaded = false
  tenantsLoading = false
  auditRows = []
  auditLoaded = false
  auditLoading = false
  activeTab = 'tenants'
  pendingDisable = null
  lastAuditQuery = null
  clearInvite()
  closeConfirmDialog()
  clearTenantsError()
  clearAuditError()
  $('tenants-body').replaceChildren()
  $('audit-body').replaceChildren()
  $('tenants-empty').hidden = true
  $('audit-empty').hidden = true
  $('tenants-status').className = 'msg'
  $('tenants-status').textContent = ''
  $('audit-status').className = 'msg'
  $('audit-status').textContent = ''
  $('create-tenant-msg').className = 'msg'
  $('create-tenant-msg').textContent = ''
  $('create-tenant-form').reset()
  $('audit-filter').reset()
  $('audit-heading').textContent = '平台审计账本 · 最近 50 条'
  setAuditBusy(false)
  $('create-tenant-submit').disabled = false
  $('tab-tenants').setAttribute('aria-selected', 'true')
  $('tab-audit').setAttribute('aria-selected', 'false')
  $('tenants-panel').hidden = false
  $('audit-panel').hidden = true
}

function leaveConsole() {
  platformToken = null
  resetConsoleData()
  $('operator-name').textContent = ''
  $('login-password').value = ''
  $('login-username').value = ''
  $('console-view').hidden = true
  $('login-view').hidden = false
}

function handleUnauthorized() {
  leaveConsole()
  setLoginMessage('平台会话已失效，请重新登录', 'err')
}

function logout() {
  leaveConsole()
  setLoginMessage('', '')
  $('login-username').focus()
}

function tenantActionCell(tenant) {
  const cell = el('td')
  if (tenant.status === 'DRAFT' || tenant.status === 'DISABLED') {
    const button = el('button', 'row-action', '启用')
    button.type = 'button'
    button.dataset.action = 'enable'
    button.dataset.tenantId = tenant.tenantId || ''
    button.addEventListener('click', () => changeStatus(tenant.tenantId, 'ACTIVE', button))
    cell.appendChild(button)
  } else if (tenant.status === 'ACTIVE') {
    const button = el('button', 'row-action ghost', '停用')
    button.type = 'button'
    button.dataset.action = 'disable'
    button.dataset.tenantId = tenant.tenantId || ''
    button.addEventListener('click', () => openDisableDialog(tenant))
    cell.appendChild(button)
  } else {
    cell.textContent = '—'
  }
  return cell
}

function buildTenantRow(tenant) {
  const row = el('tr')
  row.dataset.tenantId = tenant.tenantId || ''
  row.dataset.status = tenant.status || ''
  row.appendChild(el('td', 'mono', textOrDash(tenant.tenantId)))
  row.appendChild(el('td', '', textOrDash(tenant.name)))
  row.appendChild(el('td', '', domainLabel(tenant.domain)))
  const statusCell = el('td')
  statusCell.appendChild(tenantBadge(tenant.status))
  row.appendChild(statusCell)
  row.appendChild(el('td', '', tenant.rateLimitQps === null || tenant.rateLimitQps === undefined
    ? '—' : String(tenant.rateLimitQps)))
  row.appendChild(timeCell(tenant.updatedAt))
  row.appendChild(tenantActionCell(tenant))
  return row
}

function renderTenants() {
  const body = $('tenants-body')
  body.replaceChildren()
  if (!tenants.length) {
    $('tenants-empty').hidden = false
    return
  }
  $('tenants-empty').hidden = true
  for (const tenant of tenants) body.appendChild(buildTenantRow(tenant))
}

function upsertTenant(updated) {
  if (!updated || !updated.tenantId) return
  const index = tenants.findIndex((tenant) => tenant.tenantId === updated.tenantId)
  if (index >= 0) {
    tenants[index] = updated
  } else {
    tenants.push(updated)
    tenants.sort((a, b) => String(a.tenantId).localeCompare(String(b.tenantId)))
  }
}

async function loadTenants(options) {
  const opts = options || {}
  if (tenantsLoading) return
  tenantsLoading = true
  const epoch = sessionEpoch
  const retry = $('tenants-retry')
  retry.disabled = true
  if (!opts.quiet) {
    $('tenants-status').className = 'msg'
    $('tenants-status').textContent = '加载中…'
  }
  try {
    const result = await platformApi('/api/v1/support/platform/tenants')
    if (epoch !== sessionEpoch || result.status === 401) return
    if (!result.ok) {
      showTenantsError(describeError(result, '加载租户失败'))
      return
    }
    clearTenantsError()
    tenants = Array.isArray(result.body) ? result.body : []
    tenantsLoaded = true
    renderTenants()
    $('tenants-status').className = 'msg'
    $('tenants-status').textContent = tenants.length ? ('共 ' + tenants.length + ' 个租户') : ''
  } finally {
    tenantsLoading = false
    retry.disabled = false
  }
}

async function changeStatus(tenantId, status, triggerButton) {
  if (!tenantId) return
  if (triggerButton) triggerButton.disabled = true
  const epoch = sessionEpoch
  try {
    const result = await platformApi(
      '/api/v1/support/platform/tenants/' + encodeURIComponent(tenantId) + '/status',
      { method: 'POST', body: JSON.stringify({ status }) }
    )
    if (epoch !== sessionEpoch || result.status === 401) return
    if (!result.ok) {
      showTenantsError(describeError(result, '状态变更失败'))
      return
    }
    if (result.body && result.body.tenantId) {
      upsertTenant(result.body)
      renderTenants()
    }
    clearTenantsError()
    await loadTenants({ quiet: true })
  } finally {
    if (triggerButton && triggerButton.isConnected) triggerButton.disabled = false
  }
}

function openDisableDialog(tenant) {
  pendingDisable = { tenantId: tenant.tenantId, name: tenant.name || tenant.tenantId }
  $('confirm-text').textContent = '停用租户「' + pendingDisable.name + '」（' + pendingDisable.tenantId
    + '）？停用后首页/买家端不再可见。'
  $('confirm-ok').disabled = false
  $('confirm-dialog').hidden = false
  $('confirm-cancel').focus()
}

function closeConfirmDialog() {
  $('confirm-dialog').hidden = true
  $('confirm-ok').disabled = false
  $('confirm-cancel').disabled = false
  pendingDisable = null
}

async function confirmDisable() {
  if (!pendingDisable) return
  const target = pendingDisable
  $('confirm-ok').disabled = true
  $('confirm-cancel').disabled = true
  await changeStatus(target.tenantId, 'DISABLED', $('confirm-ok'))
  closeConfirmDialog()
}

function validateTenantForm() {
  const tenantId = $('tenant-id').value.trim()
  const name = $('tenant-name').value.trim()
  const domain = $('tenant-domain').value
  const qpsText = $('tenant-qps').value.trim()
  const adminUsername = $('tenant-admin-username').value.trim()
  const adminDisplayName = $('tenant-admin-display-name').value.trim()

  if (!/^T[0-9]{3,6}$/.test(tenantId)) {
    return { ok: false, message: '租户号需形如 T + 3~6 位数字。' }
  }
  if (name.length < 1 || name.length > 64) {
    return { ok: false, message: '店名需为 1~64 个字符。' }
  }
  if (domain !== 'ECOMMERCE' && domain !== 'HOTEL') {
    return { ok: false, message: '行业域必须为 ECOMMERCE 或 HOTEL。' }
  }
  if (!/^[0-9]+$/.test(qpsText)) {
    return { ok: false, message: 'QPS 配额必须为 1~10000 的整数。' }
  }
  const qps = Number(qpsText)
  if (!Number.isInteger(qps) || qps < 1 || qps > 10000) {
    return { ok: false, message: 'QPS 配额必须为 1~10000 的整数。' }
  }
  if (adminUsername.length < 1 || adminUsername.length > 64) {
    return { ok: false, message: '首管理员用户名需为 1~64 个字符。' }
  }
  if (adminDisplayName.length > 64) {
    return { ok: false, message: '首管理员展示名不超过 64 个字符。' }
  }
  return {
    ok: true,
    payload: {
      tenantId,
      name,
      domain,
      rateLimitQps: qps,
      adminUsername,
      adminDisplayName: adminDisplayName || null
    }
  }
}

async function handleCreateTenant(event) {
  event.preventDefault()
  const msg = $('create-tenant-msg')
  msg.className = 'msg'
  msg.textContent = ''
  const checked = validateTenantForm()
  if (!checked.ok) {
    msg.className = 'msg err'
    msg.textContent = checked.message
    return
  }
  const submit = $('create-tenant-submit')
  submit.disabled = true
  const epoch = sessionEpoch
  try {
    const result = await platformApi('/api/v1/support/platform/tenants', {
      method: 'POST',
      body: JSON.stringify(checked.payload)
    })
    if (epoch !== sessionEpoch || result.status === 401) return
    if (!result.ok) {
      msg.className = 'msg err'
      msg.textContent = describeError(result, '创建租户失败')
      return
    }
    const body = result.body || {}
    msg.className = 'msg ok'
    msg.textContent = '已创建租户 ' + textOrDash(body.tenantId || checked.payload.tenantId) + '（草稿）。'
    $('create-tenant-form').reset()
    if (body.activation && body.activation.code) {
      showInvite(body.activation)
    }
    if (body.tenantId) {
      upsertTenant({
        tenantId: body.tenantId,
        name: body.name,
        domain: body.domain,
        status: body.status,
        rateLimitQps: body.rateLimitQps,
        updatedAt: body.updatedAt
      })
      renderTenants()
    }
    clearTenantsError()
    await loadTenants({ quiet: true })
  } finally {
    $('create-tenant-submit').disabled = false
  }
}

function buildAuditQuery() {
  const params = new URLSearchParams()
  const action = $('audit-action').value.trim()
  const operator = $('audit-operator').value.trim()
  const objectId = $('audit-object-id').value.trim()
  const limit = $('audit-limit').value || '50'
  if (action) params.set('action', action)
  if (operator) params.set('operator', operator)
  if (objectId) params.set('objectId', objectId)
  params.set('limit', limit)
  return params
}

function buildAuditRow(entry) {
  const row = el('tr')
  row.dataset.eventId = entry.eventId || ''
  row.appendChild(timeCell(entry.occurredAt))
  row.appendChild(el('td', 'mono', textOrDash(entry.action)))
  row.appendChild(el('td', '', textOrDash(entry.objectType)))
  row.appendChild(el('td', 'mono', textOrDash(entry.objectId)))
  row.appendChild(el('td', '', textOrDash(entry.actor)))
  const authCell = el('td')
  const authenticated = entry.actorAuthenticated === true
  authCell.appendChild(el('span', 'badge ' + (authenticated ? 'badge-ok' : 'badge-warn'),
    authenticated ? '已认证' : '未认证'))
  row.appendChild(authCell)
  row.appendChild(el('td', 'detail', textOrDash(entry.detail)))
  return row
}

function renderAudit() {
  const body = $('audit-body')
  body.replaceChildren()
  if (!auditRows.length) {
    $('audit-empty').hidden = false
    return
  }
  $('audit-empty').hidden = true
  for (const entry of auditRows) body.appendChild(buildAuditRow(entry))
}

async function loadAudit(params, options) {
  const opts = options || {}
  if (auditLoading) return
  const query = params ? new URLSearchParams(params.toString())
    : (lastAuditQuery ? new URLSearchParams(lastAuditQuery.toString()) : buildAuditQuery())
  lastAuditQuery = query
  const limit = query.get('limit') || '50'
  auditLoading = true
  const epoch = sessionEpoch
  setAuditBusy(true)
  if (!opts.quiet) {
    $('audit-status').className = 'msg'
    $('audit-status').textContent = '加载中…'
  }
  try {
    const result = await platformApi('/api/v1/support/platform/audit?' + query.toString())
    if (epoch !== sessionEpoch || result.status === 401) return
    if (!result.ok) {
      showAuditError(describeError(result, '查询审计失败'))
      return
    }
    clearAuditError()
    auditRows = Array.isArray(result.body) ? result.body : []
    auditLoaded = true
    $('audit-heading').textContent = '平台审计账本 · 最近 ' + limit + ' 条'
    renderAudit()
    $('audit-status').className = 'msg'
    $('audit-status').textContent = auditRows.length ? ('共 ' + auditRows.length + ' 条') : ''
  } finally {
    auditLoading = false
    setAuditBusy(false)
  }
}

function switchTab(tab) {
  if (tab !== 'tenants') clearInvite()
  activeTab = tab
  const tenantsActive = tab === 'tenants'
  $('tab-tenants').setAttribute('aria-selected', String(tenantsActive))
  $('tab-audit').setAttribute('aria-selected', String(!tenantsActive))
  $('tenants-panel').hidden = !tenantsActive
  $('audit-panel').hidden = tenantsActive
  if (tenantsActive && !tenantsLoaded) loadTenants()
  if (!tenantsActive && !auditLoaded) loadAudit(buildAuditQuery())
}

function enterConsole(username) {
  leaveConsole()
  platformToken = username && username.token ? username.token : null
  $('operator-name').textContent = username && username.username ? username.username : ''
  $('login-password').value = ''
  $('login-msg').className = 'msg'
  $('login-msg').textContent = ''
  $('login-view').hidden = true
  $('console-view').hidden = false
  switchTab('tenants')
}

async function handleLogin(event) {
  event.preventDefault()
  const usernameInput = $('login-username').value.trim()
  const passwordInput = $('login-password').value
  if (!usernameInput || !passwordInput) {
    setLoginMessage('请输入平台账号和口令。', 'err')
    return
  }
  const submit = $('login-submit')
  submit.disabled = true
  setLoginMessage('登录中…', '')
  try {
    const response = await fetch('/auth/platform/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: usernameInput, password: passwordInput })
    })
    let text = ''
    try {
      text = await response.text()
    } catch (readError) {
      text = ''
    }
    let body = {}
    if (text) {
      try {
        body = JSON.parse(text)
      } catch (parseError) {
        body = {}
      }
    }
    if (!response.ok || !body.token) {
      const reason = body && body.message ? body.message : ('HTTP ' + response.status)
      setLoginMessage('登录失败：' + reason, 'err')
      return
    }
    enterConsole({ token: body.token, username: body.username || usernameInput })
  } catch (networkError) {
    setLoginMessage('无法连接网关，请稍后重试。', 'err')
  } finally {
    submit.disabled = false
  }
}

function wireEvents() {
  $('login-form').addEventListener('submit', handleLogin)
  $('logout-button').addEventListener('click', logout)
  $('tab-tenants').addEventListener('click', () => switchTab('tenants'))
  $('tab-audit').addEventListener('click', () => switchTab('audit'))
  $('tenants-retry').addEventListener('click', () => loadTenants())
  $('create-tenant-form').addEventListener('submit', handleCreateTenant)
  $('invite-copy').addEventListener('click', copyInviteCode)
  $('invite-dismiss').addEventListener('click', clearInvite)
  $('audit-filter').addEventListener('submit', (event) => {
    event.preventDefault()
    loadAudit(buildAuditQuery())
  })
  $('audit-reset').addEventListener('click', () => {
    $('audit-filter').reset()
    loadAudit(buildAuditQuery())
  })
  $('audit-retry').addEventListener('click', () => {
    loadAudit(lastAuditQuery || buildAuditQuery())
  })
  $('confirm-cancel').addEventListener('click', closeConfirmDialog)
  $('confirm-ok').addEventListener('click', confirmDisable)
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && !$('confirm-dialog').hidden) closeConfirmDialog()
  })
}

wireEvents()
