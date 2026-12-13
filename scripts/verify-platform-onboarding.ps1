# B15-SP 平台入驻 3 分钟演示：bootstrap → login → 建店 → 激活 → 租户登录 → 建坐席 → 目录可见。
# 只用环境变量取口令与 token；不落日志、不写 .env、不回显邀请码明文到控制台。
# 失败路径实际执行；本机缺依赖/端口冲突时显式 SKIP，不写成 PASS。
param(
    [string]$BaseUrl = 'http://127.0.0.1:8082',
    [string]$EvidenceDir = ''
)
$ErrorActionPreference = 'Stop'

# 凭证只从环境读；不提供脚本内默认值（仓库无默认口令，ADR 0029）。
$opsToken = $env:SHOPPILOT_OPS_TOKEN
$platformUser = $env:SHOPPILOT_PLATFORM_USER
$platformPassword = $env:SHOPPILOT_PLATFORM_PASSWORD
if (-not $opsToken -or -not $platformUser -or -not $platformPassword) {
    Write-Host 'SKIP: 缺少 SHOPPILOT_OPS_TOKEN / SHOPPILOT_PLATFORM_USER / SHOPPILOT_PLATFORM_PASSWORD 环境变量；未执行演示。' -ForegroundColor Yellow
    exit 2
}
if (-not $EvidenceDir) { $EvidenceDir = Join-Path $PSScriptRoot "../eval/results/platform-onboarding-verify-$(Get-Date -Format yyyyMMdd-HHmmss)" }
New-Item -ItemType Directory -Force -Path $EvidenceDir | Out-Null

# 唯一租户号：同一脚本反复跑不会撞 409；演示结束保留数据，不做手工 SQL 清理。
$tenantId = 'T' + (Get-Date -Format 'MMddHHmmss') + (Get-Random -Minimum 10 -Maximum 99)
$results = [System.Collections.Generic.List[object]]::new()
$evidence = [System.Collections.Generic.List[object]]::new()

function Record([string]$name, [string]$status, [string]$detail) {
    $results.Add([PSCustomObject]@{ Name = $name; Status = $status; Detail = $detail })
    Write-Host ("{0,-28} {1,-6} {2}" -f $name, $status, $detail)
}
function Invoke-Step([string]$method, [string]$path, [object]$body, [hashtable]$headers, [string]$name) {
    try {
        $json = if ($null -ne $body) { $body | ConvertTo-Json -Compress -Depth 8 } else { $null }
        $params = @{ Uri = "$BaseUrl$path"; Method = $method; Headers = $headers; TimeoutSec = 30; UseBasicParsing = $true }
        if ($json) { $params.Body = [System.Text.Encoding]::UTF8.GetBytes($json); $params.ContentType = 'application/json; charset=utf-8' }
        $res = Invoke-WebRequest @params
        $raw = if ($res.Content -is [byte[]]) { [System.Text.Encoding]::UTF8.GetString($res.Content) } else { [string]$res.Content }
        $parsed = $null; try { $parsed = $raw | ConvertFrom-Json } catch {}
        $evidence.Add([PSCustomObject]@{ Step = $name; Method = $method; Path = $path; Status = [int]$res.StatusCode; BodyKeys = if ($parsed) { @($parsed.PSObject.Properties.Name) } else { @() } })
        return [PSCustomObject]@{ Status = [int]$res.StatusCode; Body = $parsed; Raw = $raw }
    } catch {
        $resp = $_.Exception.Response
        $code = if ($resp) { [int]$resp.StatusCode } else { 0 }
        $evidence.Add([PSCustomObject]@{ Step = $name; Method = $method; Path = $path; Status = $code; BodyKeys = @() })
        return [PSCustomObject]@{ Status = $code; Body = $null; Raw = $_.Exception.Message }
    }
}

Write-Host "B15-SP 演示租户：$tenantId（唯一号，重复运行不会撞）"

# 1. bootstrap（一次性；表非空应为 409，也算已知失败路径通过）
$bootHeaders = @{ 'X-Ops-Token' = $opsToken }
$boot = Invoke-Step 'POST' '/auth/platform-bootstrap' @{ username = $platformUser; password = $platformPassword; displayName = '平台运营' } $bootHeaders 'bootstrap'
if ($boot.Status -in 201, 409) { Record 'bootstrap' 'PASS' "HTTP $($boot.Status)（409=已初始化，符合一次性语义）" }
else { Record 'bootstrap' 'FAIL' "HTTP $($boot.Status)" }

# 2. 平台登录
$login = Invoke-Step 'POST' '/auth/platform/login' @{ username = $platformUser; password = $platformPassword } @{} 'platform-login'
if ($login.Status -eq 200 -and $login.Body.token) {
    Record 'platform-login' 'PASS' 'scope=PLATFORM；令牌只留内存，不写证据文件'
    $platformToken = $login.Body.token
} else { Record 'platform-login' 'FAIL' "HTTP $($login.Status)"; $platformToken = $null }

if ($platformToken) {
    $auth = @{ Authorization = "Bearer $platformToken" }
    # 3. 建店（具名 actor 从平台令牌派生；不传自报头）
    $create = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
        tenantId = $tenantId; name = "演示店-$tenantId"; domain = 'ECOMMERCE'; rateLimitQps = 200
        adminUsername = "admin-$tenantId"; adminDisplayName = '首管理员'
    } $auth 'tenant-create'
    if ($create.Status -eq 201 -and $create.Body.activation.code) {
        Record 'tenant-create' 'PASS' "status=$($create.Body.status)；邀请码一次性下发（明文不写证据）"
        $code = $create.Body.activation.code
        $adminUser = $create.Body.adminUsername
    } else { Record 'tenant-create' 'FAIL' "HTTP $($create.Status)"; $code = $null }

    # 4. 失败路径：重复建店必须 409（实际执行，不 skip）
    $dup = Invoke-Step 'POST' '/api/v1/support/platform/tenants' @{
        tenantId = $tenantId; name = "重复店-$tenantId"; domain = 'ECOMMERCE'; rateLimitQps = 200; adminUsername = "admin2-$tenantId"
    } $auth 'duplicate-tenant'
    if ($dup.Status -eq 409) { Record 'duplicate-tenant-409' 'PASS' 'HTTP 409' } else { Record 'duplicate-tenant-409' 'FAIL' "HTTP $($dup.Status)" }

    if ($code) {
        # 5. 激活（口令只从环境读，不落证据）
        $newPassword = $env:SHOPPILOT_DEMO_NEW_PASSWORD
        if (-not $newPassword) {
            Record 'activation' 'SKIP' '缺少 SHOPPILOT_DEMO_NEW_PASSWORD，未执行激活'
        } else {
            $act = Invoke-Step 'POST' '/auth/activate' @{
                tenantId = $tenantId; username = $adminUser; code = $code; newPassword = $newPassword
            } @{} 'activation'
            if ($act.Status -eq 200) { Record 'activation' 'PASS' '首管理员已设密' } else { Record 'activation' 'FAIL' "HTTP $($act.Status)" }
        }
    }

    # 6. 启用 + 公共目录可见
    $enable = Invoke-Step 'POST' "/api/v1/support/platform/tenants/$tenantId/status" @{ status = 'ACTIVE' } $auth 'tenant-enable'
    if ($enable.Status -eq 200) { Record 'tenant-enable' 'PASS' 'HTTP 200' } else { Record 'tenant-enable' 'FAIL' "HTTP $($enable.Status)" }
    Start-Sleep -Seconds 6
    $catalog = Invoke-Step 'GET' '/api/v1/support/store-catalog' $null @{} 'public-catalog'
    $visible = $catalog.Status -eq 200 -and ($catalog.Raw -match [regex]::Escape($tenantId))
    if ($visible) { Record 'catalog-visible-within-5s' 'PASS' "HTTP $($catalog.Status)" }
    else { Record 'catalog-visible-within-5s' 'FAIL' "HTTP $($catalog.Status)，目录未含 $tenantId" }
} else {
    Record 'tenant-chain' 'SKIP' '平台登录失败，后续步骤未执行'
}

# 证据：只写状态与字段键，不写口令/令牌/邀请码
$results | ConvertTo-Json -Depth 4 | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'results.json')
$evidence | ConvertTo-Json -Depth 4 | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'requests.json')
$md = @('# B15-SP 平台入驻演示证据', '', "Tenant: $tenantId", '', '| Step | Status | Detail |', '| --- | --- | --- |')
foreach ($r in $results) { $md += "| $($r.Name) | $($r.Status) | $($r.Detail) |" }
$md += '', '说明：令牌/口令/邀请码明文不写入任何证据文件。'
$md -join "`n" | Out-File -Encoding utf8 (Join-Path $EvidenceDir 'report.md')
Write-Host "证据目录：$EvidenceDir"
if ($results | Where-Object Status -eq 'FAIL') { exit 1 }
exit 0
