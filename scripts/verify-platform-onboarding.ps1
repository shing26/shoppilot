# B15-SP 平台入驻 3 分钟演示（契约 §9）：bootstrap → login → 建店 → 激活 → 建坐席 → 停用/降级/审计。
# 凭证只从环境变量取；不提供默认值；口令/令牌/邀请码/internal token 不落日志、不写证据文件。
# 失败路径优先真实执行；确因共享 infra 不可停时显式 SKIP 并给出替代验证路径，不写成 PASS。
param(
    [string]$BaseUrl = 'http://127.0.0.1:8082',
    [string]$BizMockUrl = 'http://127.0.0.1:8091',
    [string]$EvidenceDir = ''
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$sw = [System.Diagnostics.Stopwatch]::StartNew()
function Elapsed() { return [math]::Round($sw.Elapsed.TotalSeconds, 2) }

# 1. 前置（§9.1）：缺变量明确点名并 exit 2。
$required = @('SHOPPILOT_OPS_TOKEN', 'SHOPPILOT_PLATFORM_USER', 'SHOPPILOT_PLATFORM_PASSWORD', 'SHOPPILOT_DEMO_NEW_PASSWORD')
$missing = @($required | Where-Object { -not (Get-Item "Env:$_" -ErrorAction SilentlyContinue) -or -not (Get-Item "Env:$_").Value })
if ($missing.Count -gt 0) {
    Write-Host "SKIP: 缺少环境变量 $($missing -join ' / ')；未执行演示。" -ForegroundColor Yellow
    exit 2
}
$opsToken         = $env:SHOPPILOT_OPS_TOKEN
$platformUser     = $env:SHOPPILOT_PLATFORM_USER
$platformPassword = $env:SHOPPILOT_PLATFORM_PASSWORD
$newPassword      = $env:SHOPPILOT_DEMO_NEW_PASSWORD
$internalToken    = $env:SHOPPILOT_INTERNAL_TOKEN
if (-not $internalToken) { $internalToken = $env:SHOPPILOT_BIZMOCK_INTERNAL_TOKEN }

# Widget 公开 key（票 184）：与网关同源——环境变量 → 仓库 .env → application.yml 的默认值。
# 默认 key 映射 T001/C001；演示若用 SHOPPILOT_WIDGET_KEY 覆盖，这里必须读到同一个值，否则会 401。
. (Join-Path $PSScriptRoot 'lib-launch.ps1')
$widgetKey = Get-ShoppilotCredential -Root (Split-Path -Parent $PSScriptRoot) -Name 'SHOPPILOT_WIDGET_KEY'
if (-not $widgetKey) { $widgetKey = 'demo-widget-key' }

if (-not $EvidenceDir) { $EvidenceDir = Join-Path $PSScriptRoot "../eval/results/platform-onboarding-$(Get-Date -Format yyyyMMdd-HHmmss)" }
New-Item -ItemType Directory -Force -Path $EvidenceDir | Out-Null
$commands = [System.Collections.Generic.List[string]]::new()
$results = [System.Collections.Generic.List[object]]::new()
$requests = [System.Collections.Generic.List[object]]::new()
$auditEvents = [System.Collections.Generic.List[object]]::new()
$head = (git rev-parse HEAD 2>$null)
if (-not $head) { $head = 'unknown' }

# 唯一租户号：T + 6 位数字（服务端 ^T[0-9]{3,6}$）。
# 毫秒末 4 位 + 随机 2 位；同一毫秒重复运行也不撞（409 留给「重复建店」步骤单独演示）。
$ms = [int](Get-Date -Format 'fff')
$tenantId = 'T' + ('{0:D4}{1:D2}' -f ($ms % 10000), (Get-Random -Minimum 10 -Maximum 99))
# 探测用租户号同样符合 ^T[0-9]{3,6}$：把主号的 6 位数字拆出，换末位做不同 ID。
$digits = $tenantId.Substring(1)
$probeIds = @{}
foreach ($tag in @('anon', 'ops', 'admin', 'fail', 'recover')) {
    $offset = @{ anon = 1; ops = 2; admin = 3; fail = 4; recover = 5 }[$tag]
    $probeIds[$tag] = 'T' + $digits.Substring(0, 5) + (([int]$digits[5] + $offset) % 10)
}
Write-Host "B15-SP 演示：$tenantId  HEAD=$head  t=$(Elapsed)s"

function Record([string]$name, [string]$status, [string]$detail) {
    $results.Add([PSCustomObject]@{ Step = $name; Status = $status; Detail = $detail; AtSeconds = (Elapsed) })
    Write-Host ("{0,-32} {1,-6} {2}" -f $name, $status, $detail)
}

function Invoke-Step([string]$method, [string]$path, [object]$body, [hashtable]$headers, [string]$name) {
    $start = Elapsed
    $json = $null
    if ($null -ne $body) { $json = $body | ConvertTo-Json -Compress -Depth 8 }
    # SkipHttpErrorCheck：4xx/5xx 也按正常响应返回，失败路径的响应体（如 503 的理由码）才读得到；
    # 否则 PS7 的 catch 分支拿不到 body，会把「503 + tenant.catalog.unavailable」误判成空体。
    $params = @{ Uri = "$BaseUrl$path"; Method = $method; Headers = $headers; TimeoutSec = 20
        UseBasicParsing = $true; SkipHttpErrorCheck = $true }
    if ($null -ne $json) { $params.Body = [System.Text.Encoding]::UTF8.GetBytes($json); $params.ContentType = 'application/json; charset=utf-8' }
    $commands.Add("$method $path  (t=$start s, name=$name)")
    $respHeaders = @{}
    try {
        $res = Invoke-WebRequest @params
        $code = [int]$res.StatusCode
        $raw = if ($res.Content -is [byte[]]) { [System.Text.Encoding]::UTF8.GetString($res.Content) } else { [string]$res.Content }
        # 响应头也要留证：AC7 要求目录不可达时 /chat 无 X-Fallback-Ticket、无 Retry-After。
        if ($res.Headers) {
            foreach ($k in $res.Headers.Keys) { $respHeaders[$k] = (@($res.Headers[$k]) -join ',') }
        }
    } catch {
        $resp = $_.Exception.Response
        $code = if ($resp) { [int]$resp.StatusCode } else { 0 }
        $raw = ''
        try {
            if ($resp -and ($resp -is [System.Net.Http.HttpResponseMessage])) {
                $raw = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            } elseif ($resp -and $resp.GetResponseStream()) {
                $reader = [System.IO.StreamReader]::new($resp.GetResponseStream())
                $raw = $reader.ReadToEnd(); $reader.Dispose()
            }
        } catch {}
        if (-not $raw) { $raw = $_.Exception.Message }
    }
    $parsed = $null
    try { $parsed = $raw | ConvertFrom-Json } catch {}
    $keys = if ($parsed) { @($parsed.PSObject.Properties.Name) } else { @() }
    $requests.Add([PSCustomObject]@{ Step = $name; Method = $method; Path = $path; Status = $code; BodyKeys = $keys; AtSeconds = $start })
    return [PSCustomObject]@{ Status = $code; Body = $parsed; Raw = $raw; Headers = $respHeaders }
}

function Body-Text([object]$r) { if ($r.Body) { return ($r.Body | ConvertTo-Json -Compress -Depth 6) } else { return '' } }
function Has-Text([object]$r, [string]$needle) { return ((Body-Text $r) -match [regex]::Escape($needle)) }
function Has-Header([object]$r, [string]$name) {
    if (-not $r.Headers) { return $false }
    foreach ($k in $r.Headers.Keys) { if ($k -ieq $name) { return $true } }
    return $false
}

function Decode-Jwt([string]$token) {
    try {
        $part = $token.Split('.')[1].Replace('-', '+').Replace('_', '/')
        while ($part.Length % 4) { $part += '=' }
        return ([System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String($part)) | ConvertFrom-Json)
    } catch { return $null }
}

# 2. §9.2-1 平台账号 bootstrap（一次性）+ 平台登录 + 令牌形状。
$bootHeaders = @{ 'X-Ops-Token' = $opsToken }
$boot = Invoke-Step 'POST' '/auth/platform-bootstrap' @{ username = $platformUser; password = $platformPassword; displayName = '平台运营' } $bootHeaders 'bootstrap'
if ($boot.Status -in 201, 409) { Record 'bootstrap' 'PASS' "HTTP $($boot.Status)（409=已初始化，一次性语义）" }
else { Record 'bootstrap' 'FAIL' "HTTP $($boot.Status)" }

$login = Invoke-Step 'POST' '/auth/platform/login' @{ username = $platformUser; password = $platformPassword } @{} 'platform-login'
$platformToken = $null
if ($login.Status -eq 200 -and $login.Body.token) {
    $platformToken = $login.Body.token
    $claims = Decode-Jwt $platformToken
    if ($null -ne $claims -and $claims.scope -eq 'PLATFORM' -and -not $claims.tid -and -not $claims.cid) {
        Record 'platform-login' 'PASS' 'HTTP 200；scope=PLATFORM 且无 tid/cid；令牌只留内存'
    } else { Record 'platform-login-token-shape' 'FAIL' 'JWT scope/tid 形状不符契约' }
} else { Record 'platform-login' 'FAIL' "HTTP $($login.Status)" }

# 3. §9.2-2 身份边界 401×3（需租户 JWT → bootstrap 后从 demo-login 或 /auth/login 获取）。
$tenantJwt = $null
# 首管理员建好后才能用真实租户 JWT；此处先跑「无令牌/ops token」两条。
$anonWrite = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
    tenantId = $probeIds.anon; name = '边界探测'; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "anon-$tenantId"
} @{} 'identity-boundary-anon'
if ($anonWrite.Status -eq 401) { Record 'identity-boundary-anon-401' 'PASS' 'HTTP 401' }
else { Record 'identity-boundary-anon-401' 'FAIL' "HTTP $($anonWrite.Status)" }

$opsWrite = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
    tenantId = $probeIds.ops; name = '边界探测'; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "ops-$tenantId"
} @{ 'X-Ops-Token' = $opsToken } 'identity-boundary-ops-token'
if ($opsWrite.Status -in 401, 403) { Record 'identity-boundary-ops-token' 'PASS' "HTTP $($opsWrite.Status)" }
else { Record 'identity-boundary-ops-token' 'FAIL' "HTTP $($opsWrite.Status)" }

$platformOps = Invoke-Step 'GET' '/api/v1/support/ops/tenants' $null @{ Authorization = "Bearer $platformToken" } 'identity-boundary-platform-to-ops'
if ($platformOps.Status -eq 401) { Record 'identity-boundary-platform-to-ops-401' 'PASS' 'HTTP 401' }
else { Record 'identity-boundary-platform-to-ops-401' 'FAIL' "HTTP $($platformOps.Status)" }

if (-not $platformToken) { Record 'tenant-chain' 'SKIP' '平台登录失败，后续步骤未执行' } else {
$auth = @{ Authorization = "Bearer $platformToken" }
$adminHeaders = @{ Authorization = "Bearer $platformToken"; 'X-Actor' = 'demo-operator'; 'X-Actor-Authenticated' = 'true' }

# 4. §9.2-3 建店 DRAFT + 首管理员 + 邀请码；重复 ID → 409；目录不含该店。
$createBody = @{
    tenantId = $tenantId; name = "演示店-$tenantId"; domain = 'ECOMMERCE'; rateLimitQps = 200
    adminUsername = "admin-$tenantId"; adminDisplayName = '首管理员'
}
$create = Invoke-Step 'POST' '/api/v1/support/platform/tenants' $createBody $auth 'tenant-create'
$code = $null
$adminUser = "admin-$tenantId"
if ($create.Status -eq 201 -and $create.Body.activation.code -and $create.Body.status -eq 'DRAFT') {
    $code = $create.Body.activation.code
    $adminUser = if ($create.Body.activation.username) { $create.Body.activation.username } else { $adminUser }
    Record 'tenant-create' 'PASS' "HTTP 201；status=$($create.Body.status)；邀请码只留内存"
} else { Record 'tenant-create' 'FAIL' "HTTP $($create.Status) body=$(Body-Text $create)" }

$dup = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
    tenantId = $tenantId; name = "重复店-$tenantId"; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "admin2-$tenantId"
} $auth 'duplicate-tenant'
if ($dup.Status -eq 409) { Record 'duplicate-tenant-409' 'PASS' 'HTTP 409' }
else { Record 'duplicate-tenant-409' 'FAIL' "HTTP $($dup.Status)" }

$catBefore = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'catalog-before-enable'
if ($catBefore.Status -eq 200 -and -not (Has-Text $catBefore $tenantId)) { Record 'catalog-excludes-draft' 'PASS' 'HTTP 200；DRAFT 不在目录' }
else { Record 'catalog-excludes-draft' 'FAIL' "HTTP $($catBefore.Status)" }

# 5. §9.2-4 弱口令 400；正确码激活；租户登录；/auth/me ADMIN+STAFF+TENANTS。
if ($code) {
    $weak = Invoke-Step 'POST' '/auth/activate' @{
        tenantId = $tenantId; username = $adminUser; code = $code; newPassword = '12345678'
    } @{} 'weak-password-400'
    if ($weak.Status -eq 400) { Record 'weak-password-400' 'PASS' 'HTTP 400；弱口令被拒' }
    else { Record 'weak-password-400' 'FAIL' "HTTP $($weak.Status)" }

    $act = Invoke-Step 'POST' '/auth/activate' @{
        tenantId = $tenantId; username = $adminUser; code = $code; newPassword = $newPassword
    } @{} 'first-admin-activate'
    if ($act.Status -eq 200) { Record 'first-admin-activate' 'PASS' 'HTTP 200；首管理员已设密' }
    else { Record 'first-admin-activate' 'FAIL' "HTTP $($act.Status)" }

    $adminLogin = Invoke-Step 'POST' '/auth/login' @{
        tenantId = $tenantId; username = $adminUser; password = $newPassword
    } @{} 'tenant-admin-login'
    if ($adminLogin.Status -eq 200 -and $adminLogin.Body.token) {
        $tenantJwt = $adminLogin.Body.token
        Record 'tenant-admin-login' 'PASS' 'HTTP 200'
        # 身份边界 3/3：租户 ADMIN JWT 调平台建店 → 401。
        $adminWrite = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
            tenantId = $probeIds.admin; name = '边界探测'; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "adminp-$tenantId"
        } @{ Authorization = "Bearer $tenantJwt" } 'identity-boundary-tenant-admin'
        if ($adminWrite.Status -eq 401) { Record 'identity-boundary-tenant-admin-401' 'PASS' 'HTTP 401' }
        else { Record 'identity-boundary-tenant-admin-401' 'FAIL' "HTTP $($adminWrite.Status)" }
    } else { Record 'tenant-admin-login' 'FAIL' "HTTP $($adminLogin.Status)" }

    $me = Invoke-Step 'GET' '/auth/me' $null @{ Authorization = "Bearer $tenantJwt" } 'admin-me'
    # §9.2-4 明确要求 ADMIN / STAFF / TENANTS 三者都在；旧断言把 STAFF 匹配了两次，
    # 等于从没验证过 TENANTS——改成逐项解析 capabilities，缺任何一项都 FAIL。
    $adminCaps = if ($me.Body -and $null -ne $me.Body.capabilities) { @($me.Body.capabilities) } else { @() }
    $adminRole = if ($me.Body) { [string]$me.Body.role } else { '' }
    if ($me.Status -eq 200 -and $adminRole -eq 'ADMIN' -and ($adminCaps -contains 'STAFF') -and ($adminCaps -contains 'TENANTS')) {
        Record 'admin-me-capabilities' 'PASS' 'role=ADMIN；capabilities 含 STAFF/TENANTS'
    } else { Record 'admin-me-capabilities' 'FAIL' "HTTP $($me.Status) role=$adminRole caps=$($adminCaps -join ',')" }

    # 6. §9.2-5 启用 + 目录可见耗时 + 店铺资料返回 DB 名称。
    $enableAt = Elapsed
    $enable = Invoke-Step 'POST' "/api/v1/support/platform/tenants/$tenantId/status" @{ status = 'ACTIVE' } $auth 'tenant-enable'
    if ($enable.Status -eq 200) { Record 'tenant-enable' 'PASS' 'HTTP 200' }
    else { Record 'tenant-enable' 'FAIL' "HTTP $($enable.Status)" }
    $visibleAt = $null
    for ($i = 0; $i -lt 12; $i++) {
        $cat = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'catalog-visible-poll'
        if ($cat.Status -eq 200 -and (Has-Text $cat $tenantId)) { $visibleAt = [math]::Round((Elapsed - $enableAt), 2); break }
        Start-Sleep -Milliseconds 500
    }
    if ($null -ne $visibleAt -and $visibleAt -le 5) { Record 'catalog-visible-within-5s' 'PASS' "HTTP 200；耗时 $visibleAt s" }
    else { Record 'catalog-visible-within-5s' 'FAIL' "未能在 5s 内可见（last HTTP $($cat.Status)，耗时 $(Elapsed - $enableAt) s）" }

    $profile = Invoke-Step 'GET' '/api/v1/support/store-profile' $null @{ Authorization = "Bearer $tenantJwt" } 'store-profile-db-name'
    if ($profile.Status -eq 200 -and (Has-Text $profile "演示店-$tenantId")) { Record 'store-profile-db-name' 'PASS' 'HTTP 200；name 来自 DB' }
    else { Record 'store-profile-db-name' 'FAIL' "HTTP $($profile.Status) body=$(Body-Text $profile)" }

    # 7. §9.2-6 建坐席 → 激活 → 登录 → /auth/me AGENT 无 STAFF → AGENT 员工列表 403。
    $agentUser = "agent-$tenantId"
    $staffCreate = Invoke-Step 'POST' '/auth/accounts' @{ username = $agentUser; displayName = '演示坐席' } @{ Authorization = "Bearer $tenantJwt" } 'staff-create'
    # AC6：建坐席的 201 回执必须直接带一次性邀请码；不留「建完再走平台重发取码」的绕行。
    if ($staffCreate.Status -eq 201 -and $staffCreate.Body.accountId -and $staffCreate.Body.code) {
        $agentCode = $staffCreate.Body.code
        Record 'staff-create' 'PASS' "HTTP 201；邀请码只留内存；expiresAt=$($staffCreate.Body.expiresAt)"
        $agentAct = Invoke-Step 'POST' '/auth/activate' @{
            tenantId = $tenantId; username = $agentUser; code = $agentCode; newPassword = $newPassword
        } @{} 'staff-activate'
        if ($agentAct.Status -eq 200) { Record 'staff-activate' 'PASS' 'HTTP 200' } else { Record 'staff-activate' 'FAIL' "HTTP $($agentAct.Status)" }
        $agentLogin = Invoke-Step 'POST' '/auth/login' @{ tenantId = $tenantId; username = $agentUser; password = $newPassword } @{} 'staff-login'
        if ($agentLogin.Status -eq 200 -and $agentLogin.Body.token) {
            $agentJwt = $agentLogin.Body.token
            Record 'staff-login' 'PASS' 'HTTP 200'
            $agentMe = Invoke-Step 'GET' '/auth/me' $null @{ Authorization = "Bearer $agentJwt" } 'staff-me'
            $caps = if ($agentMe.Body.capabilities) { @($agentMe.Body.capabilities) } else { @() }
            if ($agentMe.Status -eq 200 -and (Body-Text $agentMe) -match 'AGENT' -and ($caps -notcontains 'STAFF')) {
                Record 'staff-me-no-staff' 'PASS' 'role=AGENT；capabilities 不含 STAFF'
            } else { Record 'staff-me-no-staff' 'FAIL' "HTTP $($agentMe.Status) body=$(Body-Text $agentMe)" }
            $staffDenied = Invoke-Step 'GET' '/auth/accounts' $null @{ Authorization = "Bearer $agentJwt" } 'staff-list-403'
            if ($staffDenied.Status -eq 403) { Record 'staff-list-403' 'PASS' 'HTTP 403' }
            else { Record 'staff-list-403' 'FAIL' "HTTP $($staffDenied.Status)" }
        } else { Record 'staff-login' 'FAIL' "HTTP $($agentLogin.Status)" }
    } else { Record 'staff-create' 'FAIL' "HTTP $($staffCreate.Status) body=$(Body-Text $staffCreate)" }
    }

    # 10. §9.3-9 双账本审计：平台令牌读平台账本；内部 token + 目标租户读租户账本。
    if ($internalToken) {
        $platformAudit = Invoke-Step 'GET' "/api/v1/support/platform/audit?limit=50" $null $auth 'platform-audit'
        if ($platformAudit.Status -eq 200) {
            $events = @($platformAudit.Body)
            $actions = @($events | ForEach-Object { $_.action })
            $named = @($events | Where-Object { $_.actor -and $_.actor -ne 'system' -and $_.actorAuthenticated -eq $true })
            $leaks = @($events | Where-Object { ((Body-Text @{ e = $_.detail }) -match [regex]::Escape($code)) -or ((Body-Text @{ e = $_.detail }) -match [regex]::Escape($newPassword)) -or ((Body-Text @{ e = $_.detail }) -match [regex]::Escape($platformToken)) })
            foreach ($e in $events) { $auditEvents.Add([PSCustomObject]@{ Ledger = 'platform'; Action = $e.action; Actor = $e.actor; Authenticated = $e.actorAuthenticated }) }
            if (($actions -contains 'PLATFORM_TENANT_CREATED') -and ($actions -contains 'PLATFORM_TENANT_ACTIVATED') -and $named.Count -ge 2 -and $leaks.Count -eq 0) {
                Record 'platform-audit-ledger' 'PASS' '具名 actor + authenticated=true；detail 无码/口令/令牌'
            } else { Record 'platform-audit-ledger' 'FAIL' "events=$($events.Count) named=$($named.Count) leaks=$($leaks.Count)" }
        } else { Record 'platform-audit-ledger' 'FAIL' "HTTP $($platformAudit.Status)" }

        # 直接打 biz-mock 的 /api/audit：需内部 token + 目标租户上下文，gateway 无此路由。
        $commands.Add("GET $BizMockUrl/api/audit?limit=50  (tenant=$tenantId)")
        try {
            $ra = Invoke-WebRequest -Uri "$BizMockUrl/api/audit?limit=50" -Method GET -Headers @{
                'X-Internal-Token' = $internalToken; 'X-Tenant-Id' = $tenantId
            } -TimeoutSec 20 -UseBasicParsing
            $rows = @(([string]$ra.Content) | ConvertFrom-Json)
            $tenantActions = @($rows | ForEach-Object { $_.action })
            $tenantNamed = @($rows | Where-Object { $_.actor -and $_.actor -ne 'system' -and $_.actorAuthenticated -eq $true })
            $tenantLeaks = @($rows | Where-Object { ((Body-Text @{ e = $_.detail }) -match [regex]::Escape($code)) -or ((Body-Text @{ e = $_.detail }) -match [regex]::Escape($newPassword)) })
            foreach ($e in $rows) { $auditEvents.Add([PSCustomObject]@{ Ledger = 'tenant'; Action = $e.action; Actor = $e.actor; Authenticated = $e.actorAuthenticated }) }
            if ($tenantActions -contains 'TENANT_CREATED' -and $tenantNamed.Count -ge 1 -and $tenantLeaks.Count -eq 0) {
                Record 'tenant-audit-ledger' 'PASS' '内部 token + 租户上下文；具名 + authenticated=true；detail 无敏感值'
            } else { Record 'tenant-audit-ledger' 'FAIL' "events=$($rows.Count) named=$($tenantNamed.Count) leaks=$($tenantLeaks.Count)" }
        } catch {
            Record 'tenant-audit-ledger' 'FAIL' "直连 biz-mock /api/audit 失败：$($_.Exception.Message)"
        }
    } else {
        Record 'dual-ledger-audit' 'SKIP' '缺少 SHOPPILOT_INTERNAL_TOKEN，无法直连 biz-mock 租户账本；平台账本已由平台令牌验证'
    }
    # 买家令牌必须在 biz-mock 仍可达时注册/登录；停服后注册会 502。
    # 放在停用之前：§9.3-7 的「聊天按矩阵拒绝」也需要一个已存在的买家令牌。
    $buyer = Invoke-Step 'POST' '/auth/register' @{
        tenantId = $tenantId; username = "buyer-$tenantId"; password = $newPassword; displayName = '演示买家'
    } @{} 'buyer-register'
    if ($buyer.Status -eq 200 -and $buyer.Body.token) {
        Record 'buyer-register' 'PASS' 'HTTP 200；买家令牌只留内存'
    } else { Record 'buyer-register' 'FAIL' "HTTP $($buyer.Status)" }

    # 8. §9.3-7 DISABLED ≤5s 拒绝矩阵 + 恢复。
    $disable = Invoke-Step 'POST' "/api/v1/support/platform/tenants/$tenantId/status" @{ status = 'DISABLED' } $auth 'tenant-disable'
    if ($disable.Status -eq 200) { Record 'tenant-disable' 'PASS' 'HTTP 200' } else { Record 'tenant-disable' 'FAIL' "HTTP $($disable.Status)" }
    Start-Sleep -Seconds 6
    $disabledCat = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'disabled-catalog'
    if ($disabledCat.Status -eq 200 -and -not (Has-Text $disabledCat $tenantId)) { Record 'disabled-catalog-excludes' 'PASS' 'HTTP 200；DISABLED 不在目录' }
    else { Record 'disabled-catalog-excludes' 'FAIL' "HTTP $($disabledCat.Status)" }
    $disabledProfile = Invoke-Step 'GET' '/api/v1/support/store-profile' $null @{ Authorization = "Bearer $tenantJwt" } 'disabled-profile'
    if ($disabledProfile.Status -eq 404) { Record 'disabled-profile-404' 'PASS' 'HTTP 404' }
    else { Record 'disabled-profile-404' 'FAIL' "HTTP $($disabledProfile.Status)" }
    # §9.3-7「聊天按矩阵拒绝」：DISABLED 走 tenant.not_active → 429；这不是 AC7 的目录 503。
    $buyerTokenForDisabled = if ($buyer -and $buyer.Body.token) { [string]$buyer.Body.token } else { $null }
    $disabledHeaders = if ($buyerTokenForDisabled) { @{ Authorization = "Bearer $buyerTokenForDisabled" } } else { @{} }
    $disabledChat = Invoke-Step 'POST' '/api/v1/support/chat' @{ query = '你好'; idempotencyToken = "disabled-$tenantId" } $disabledHeaders 'disabled-chat'
    if ($buyerTokenForDisabled -and $disabledChat.Status -eq 429 -and -not (Has-Text $disabledChat 'tenant.catalog.unavailable')) {
        Record 'disabled-chat-429' 'PASS' 'HTTP 429（tenant.not_active；非目录 503）'
    } else { Record 'disabled-chat-429' 'FAIL' "HTTP $($disabledChat.Status) body=$(Body-Text $disabledChat)" }
    $reEnable = Invoke-Step 'POST' "/api/v1/support/platform/tenants/$tenantId/status" @{ status = 'ACTIVE' } $auth 'tenant-re-enable'
    if ($reEnable.Status -eq 200) { Record 'tenant-re-enable' 'PASS' 'HTTP 200；恢复 ACTIVE' }
    else { Record 'tenant-re-enable' 'FAIL' "HTTP $($reEnable.Status)" }

    # 9. §9.3-8 biz-mock 不可达：写 502（seam，零副作用）+ 公共目录 502 + 买家聊天 503；恢复后下一次成功。
    # seam 端点由网关内部直接返回 502，不需要停共享 biz-mock；真实停服路径在本机由下方显式 SKIP 给出替代验证点。
    $unreachableWrite = Invoke-Step 'POST' '/api/v1/support/platform/tenants/fail' @{
        tenantId = $probeIds.fail; name = '不可达探测'; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "fail-$tenantId"
    } $auth 'bizmock-unreachable-write'
    if ($unreachableWrite.Status -eq 502) { Record 'bizmock-unreachable-write-502' 'PASS' 'HTTP 502（seam）；无新增租户' }
    else { Record 'bizmock-unreachable-write-502' 'FAIL' "HTTP $($unreachableWrite.Status)" }
    $afterSeam = Invoke-Step 'GET' '/api/v1/support/platform/tenants' $null $auth 'zero-side-effects-list'
    if ($afterSeam.Status -eq 200 -and -not (Has-Text $afterSeam $probeIds.fail)) { Record 'bizmock-unreachable-zero-side-effects' 'PASS' '平台列表无误建租户' }
    else { Record 'bizmock-unreachable-zero-side-effects' 'FAIL' "HTTP $($afterSeam.Status)" }
    $recovery = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
        tenantId = $probeIds.recover; name = "恢复验证-$tenantId"; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "recover-$tenantId"
    } $auth 'bizmock-recovery-write'
    if ($recovery.Status -eq 201) { Record 'bizmock-recovery-next-write' 'PASS' 'HTTP 201；恢复后下一次成功' }
    else { Record 'bizmock-recovery-next-write' 'FAIL' "HTTP $($recovery.Status)" }

    # 真实停 biz-mock 目录/资料/聊天 502/503：本栈的 biz-mock 只用于本演示，可以安全停/起；
    # 但网关进程内缓存 TTL 5s，需在停服后等 >5s。
    # AC7 要求逐个入口验证同一条 fail-closed：chat / chat-stream / Channel(webhook,email) / Widget。
    # 任一项不满足即 FAIL——停服窗口里不再有 SKIP，也不把 429/其它状态写成通过。
    $stopped = $false
    $bizPid = @(Get-NetTCPConnection -LocalPort ([uri]$BizMockUrl).Port -State Listen -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique)
    if ($bizPid.Count -gt 0) {
        Stop-Process -Id $bizPid -Force -ErrorAction SilentlyContinue
        $stopped = $true
        Start-Sleep -Seconds 6
        $downCat = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'bizmock-down-catalog'
        if ($downCat.Status -eq 502) { Record 'bizmock-down-catalog-502' 'PASS' 'HTTP 502' }
        else { Record 'bizmock-down-catalog-502' 'FAIL' "HTTP $($downCat.Status)" }
        $downProfile = Invoke-Step 'GET' '/api/v1/support/store-profile' $null @{ Authorization = "Bearer $tenantJwt" } 'bizmock-down-profile'
        if ($downProfile.Status -eq 502) { Record 'bizmock-down-profile-502' 'PASS' 'HTTP 502' }
        else { Record 'bizmock-down-profile-502' 'FAIL' "HTTP $($downProfile.Status)" }

        $buyerToken = if ($buyer -and $buyer.Body.token) { [string]$buyer.Body.token } else { $null }
        $buyerHeaders = if ($buyerToken) { @{ Authorization = "Bearer $buyerToken" } } else { @{} }
        # 每次运行用唯一 visitorId：历史为空才证明本次请求零会话，而不是读到了旧数据。
        $visitorId = "demo-visitor-$tenantId"
        $widgetHeaders = @{ 'X-Widget-Key' = $widgetKey }

        # 入口 1/4 同步聊天：503 + tenant.catalog.unavailable，且无降级工单头、无 Retry-After（不是限流降级）。
        $chatDown = Invoke-Step 'POST' '/api/v1/support/chat' @{ query = '你好'; idempotencyToken = "demo-$tenantId" } $buyerHeaders 'bizmock-down-chat'
        $chatNoTicket = -not (Has-Header $chatDown 'X-Fallback-Ticket')
        $chatNoRetry = -not (Has-Header $chatDown 'Retry-After')
        if ($buyerToken -and $chatDown.Status -eq 503 -and (Has-Text $chatDown 'tenant.catalog.unavailable') -and $chatNoTicket -and $chatNoRetry) {
            Record 'bizmock-down-chat-503' 'PASS' 'HTTP 503；含 tenant.catalog.unavailable；无 X-Fallback-Ticket/Retry-After'
        } else { Record 'bizmock-down-chat-503' 'FAIL' "HTTP $($chatDown.Status)；no-ticket=$chatNoTicket no-retry=$chatNoRetry body=$(Body-Text $chatDown)" }

        # 入口 2/4 SSE：拒绝发生在任何帧之前 → 503 + 空体，不允许 500/NPE 痕迹。
        $streamDown = Invoke-Step 'POST' '/api/v1/support/chat/stream' @{ query = '你好' } $buyerHeaders 'bizmock-down-chat-stream'
        $streamRaw = if ($streamDown.Raw) { [string]$streamDown.Raw } else { '' }
        $streamClean = ($streamRaw.Trim().Length -eq 0) -and ($streamRaw -notmatch 'NullPointerException|Internal Server Error|"status"\s*:\s*500')
        if ($buyerToken -and $streamDown.Status -eq 503 -and $streamClean) {
            Record 'bizmock-down-chat-stream-503' 'PASS' 'HTTP 503；SSE 空体；无 NPE/无 500'
        } else {
            $preview = if ($streamRaw.Length -gt 200) { $streamRaw.Substring(0, 200) } else { $streamRaw }
            Record 'bizmock-down-chat-stream-503' 'FAIL' "HTTP $($streamDown.Status)；empty=$($streamRaw.Trim().Length -eq 0) body=$preview"
        }

        # 入口 3/4 Channel webhook：租户身份沿用仓库渠道约定（买家 JWT），载荷 {query}。
        $hookDown = Invoke-Step 'POST' '/api/v1/support/webhook/webhook' @{ query = '你好' } $buyerHeaders 'bizmock-down-webhook'
        if ($buyerToken -and $hookDown.Status -eq 503 -and (Has-Text $hookDown 'tenant.catalog.unavailable')) {
            Record 'bizmock-down-webhook-503' 'PASS' 'HTTP 503；响应体含 tenant.catalog.unavailable'
        } else { Record 'bizmock-down-webhook-503' 'FAIL' "HTTP $($hookDown.Status) body=$(Body-Text $hookDown)" }

        # 入口 3/4 Channel email：载荷 {body}（EmailAdapter 的必填字段）。
        $emailDown = Invoke-Step 'POST' '/api/v1/support/email' @{ body = '你好' } $buyerHeaders 'bizmock-down-email'
        if ($buyerToken -and $emailDown.Status -eq 503 -and (Has-Text $emailDown 'tenant.catalog.unavailable')) {
            Record 'bizmock-down-email-503' 'PASS' 'HTTP 503；响应体含 tenant.catalog.unavailable'
        } else { Record 'bizmock-down-email-503' 'FAIL' "HTTP $($emailDown.Status) body=$(Body-Text $emailDown)" }

        # 入口 4/4 Widget：公开 key 换 T001 身份；503 后历史仍应为 EMPTY（零会话/零消息）。
        $widgetDown = Invoke-Step 'POST' '/api/v1/widget/chat' @{ visitorId = $visitorId; message = '你好' } $widgetHeaders 'bizmock-down-widget'
        if ($widgetDown.Status -eq 503 -and (Has-Text $widgetDown 'tenant.catalog.unavailable')) {
            Record 'bizmock-down-widget-503' 'PASS' "HTTP 503；响应体含 tenant.catalog.unavailable（visitor=$visitorId）"
        } else { Record 'bizmock-down-widget-503' 'FAIL' "HTTP $($widgetDown.Status) body=$(Body-Text $widgetDown)" }
        $widgetHistory = Invoke-Step 'GET' "/api/v1/widget/chat/$visitorId" $null $widgetHeaders 'bizmock-down-widget-history'
        $widgetMessages = if ($widgetHistory.Body -and $null -ne $widgetHistory.Body.messages) { @($widgetHistory.Body.messages) } else { @() }
        $widgetStatus = if ($widgetHistory.Body) { [string]$widgetHistory.Body.status } else { '' }
        if ($widgetHistory.Status -eq 200 -and $widgetStatus -eq 'EMPTY' -and $widgetMessages.Count -eq 0) {
            Record 'bizmock-down-widget-empty' 'PASS' 'HTTP 200；status=EMPTY；零会话/零消息'
        } else {
            Record 'bizmock-down-widget-empty' 'FAIL' "HTTP $($widgetHistory.Status)；status=$widgetStatus；messages=$($widgetMessages.Count)"
        }
    } else {
        Record 'bizmock-down-matrix' 'FAIL' "端口 $(([uri]$BizMockUrl).Port) 无监听进程，AC7 四入口停服矩阵无法执行（不是通过；替代验证：/tenants/fail seam + JVM ChatAdmissionTenantStatusTest）"
    }
    if ($stopped) {
        # 恢复 biz-mock：仅重启刚才停掉的演示进程；不碰共享 infra。
        $launcher = Join-Path $PSScriptRoot 'start-bizmock.ps1'
        & $launcher | Out-Null
        $ready = $false
        for ($i = 0; $i -lt 40; $i++) {
            Start-Sleep -Milliseconds 500
            try {
                $health = Invoke-WebRequest -Uri "$BizMockUrl/actuator/health" -TimeoutSec 2 -UseBasicParsing
                if ([int]$health.StatusCode -eq 200) { $ready = $true; break }
            } catch {}
        }
        Record 'bizmock-restart' $(if ($ready) { 'PASS' } else { 'FAIL' }) $(if ($ready) { 'HTTP 200；演示进程已恢复' } else { '40×500ms 内未恢复' })
        $commands.Add('restart: pwsh -NoProfile -File scripts/start-bizmock.ps1')

        # §9.3-8「恢复后下一次成功」：health 200 只说明进程活了，还要证明业务真的恢复。
        # 重启后 H2 内存库被清空（演示租户已不存在），因此按脚本现有方式在 T001 重新注册买家拿 JWT，
        # 再打一次真实聊天：200 + 非空 answer + 不含 tenant.catalog.unavailable + 无降级工单头。
        # 先等 T001 重新出现在公共目录，避免 health 比 seed 先就绪的竞态（每次请求都进 requests.json 留证）。
        $recoverCatalogReady = $false
        for ($i = 0; $i -lt 12; $i++) {
            $recoverCat = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'bizmock-recovery-catalog-poll'
            if ($recoverCat.Status -eq 200 -and (Has-Text $recoverCat 'T001')) { $recoverCatalogReady = $true; break }
            Start-Sleep -Milliseconds 500
        }
        $recoverUser = "recover-$tenantId"
        $recoverReg = Invoke-Step 'POST' '/auth/register' @{
            tenantId = 'T001'; username = $recoverUser; password = $newPassword; displayName = '恢复验证买家'
        } @{} 'bizmock-recovery-buyer'
        $recoverChat = $null
        if ($recoverReg.Status -eq 200 -and $recoverReg.Body.token) {
            $recoverChat = Invoke-Step 'POST' '/api/v1/support/chat' @{
                query = '你好'; idempotencyToken = "recover-$tenantId"
            } @{ Authorization = "Bearer $($recoverReg.Body.token)" } 'bizmock-recovery-chat'
        }
        $recoverAnswer = if ($recoverChat -and $recoverChat.Body -and $recoverChat.Body.answer) { [string]$recoverChat.Body.answer } else { '' }
        $recoverNoCode = if ($recoverChat) { -not (Has-Text $recoverChat 'tenant.catalog.unavailable') } else { $false }
        $recoverNoTicket = if ($recoverChat) { -not (Has-Header $recoverChat 'X-Fallback-Ticket') } else { $false }
        if ($ready -and $recoverCatalogReady -and $recoverChat -and $recoverChat.Status -eq 200 -and
            $recoverAnswer.Trim().Length -gt 0 -and $recoverNoCode -and $recoverNoTicket) {
            Record 'bizmock-recovery-chat-after-restart' 'PASS' "HTTP 200；answer 非空（$($recoverAnswer.Length) 字符）；无 tenant.catalog.unavailable/降级工单"
        } else {
            $recoverChatStatus = if ($recoverChat) { $recoverChat.Status } else { 'n/a' }
            Record 'bizmock-recovery-chat-after-restart' 'FAIL' "catalogReady=$recoverCatalogReady register HTTP $($recoverReg.Status)；chat HTTP $recoverChatStatus；answerLen=$($recoverAnswer.Length)；noCode=$recoverNoCode noTicket=$recoverNoTicket"
        }
    }


}

# 11. 报告：§9.5 边界 + 每步真实读数 + evidence。
$commands.Add("HEAD=$head；总耗时 $(Elapsed) s")
$failCount = @($results | Where-Object Status -eq 'FAIL').Count
$skipCount = @($results | Where-Object Status -eq 'SKIP').Count
$passCount = @($results | Where-Object Status -eq 'PASS').Count

# 证据脱敏对**所有**证据文件生效（report.md / summary.json / results.json / requests.json /
# audit-events.json / commands.log）：口令、令牌、邀请码、internal/ops token 明文一律不落盘。
$secrets = @($code, $agentCode, $newPassword, $platformToken, $tenantJwt, $agentJwt, $internalToken, $opsToken) |
    Where-Object { $_ }
function Redact([string]$text) {
    if (-not $text) { return $text }
    foreach ($secret in $secrets) { $text = $text.Replace([string]$secret, '<redacted>') }
    return $text
}
foreach ($r in $results) { $r.Detail = Redact $r.Detail }
foreach ($e in $auditEvents) { $e.Actor = Redact $e.Actor }

$summary = [ordered]@{
    head = $head
    tenantId = $tenantId
    durationSeconds = (Elapsed)
    counts = [ordered]@{ pass = $passCount; fail = $failCount; skip = $skipCount }
    results = @($results)
    auditEvents = @($auditEvents)
    boundaries = @(
        '单实例 + 本机栈；多实例只声明 ≤TTL。',
        '平台令牌无 refresh（15 分钟过期重登）；真实邮件/短信投递、平台账号自助注册/审计大屏、多店铺、SP-CH、租户删除不在本轮。',
        '唯一租户号，不手工 SQL 清理；失败路径无法执行时显式 skip，不写成 pass。',
        '浏览器首页/员工页人工观察不在脚本内；替代验证：JS 单测 + 静态入口断言 + 目录/资料 HTTP 读数。',
        'biz-mock 真实停服导致平台进程缓存尚未过期时的 5s 窗口由 JVM 测试覆盖；脚本停服后等待 >5s 取稳态读数。',
        '真实停服重启后 H2 内存库被清空（演示租户随之消失），「恢复后下一次聊天成功」以 T001 新买家注册后实测。'
    )
}
Redact ($summary | ConvertTo-Json -Depth 8) | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'summary.json')
Redact ($results | ConvertTo-Json -Depth 4) | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'results.json')
Redact ($requests | ConvertTo-Json -Depth 4) | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'requests.json')
Redact ($auditEvents | ConvertTo-Json -Depth 4) | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'audit-events.json')
Redact ($commands -join "`n") | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'commands.log')

$md = [System.Collections.Generic.List[string]]::new()
$md.Add('# B15-SP 平台入驻演示证据')
$md.Add('')
$md.Add("- HEAD: $head")
$md.Add("- Tenant: $tenantId")
$md.Add("- Duration: $(Elapsed) s")
$md.Add("- PASS/FAIL/SKIP: $passCount/$failCount/$skipCount")
$md.Add('')
$md.Add('| Step | Status | At(s) | Detail |')
$md.Add('| --- | --- | --- | --- |')
foreach ($r in $results) { $md.Add("| $($r.Step) | $($r.Status) | $($r.AtSeconds) | $($r.Detail) |") }
$md.Add('')
$md.Add('## 演示边界（§9.5）')
foreach ($b in $summary.boundaries) { $md.Add("- $b") }
$md.Add('')
$md.Add('说明：令牌/口令/邀请码/internal token 明文不写入任何证据文件；audit detail 只记录动作与键名。')
Redact ($md -join "`n") | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'report.md')
Write-Host "证据目录：$EvidenceDir  耗时 $(Elapsed) s  PASS=$passCount FAIL=$failCount SKIP=$skipCount"
if ($failCount -gt 0) { exit 1 }
exit 0
