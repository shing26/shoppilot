<#
    S-P1 / 票 246：退款审批问题卡（契约 plans/s-p1-supervisor-ops.md §3.6）。

    一条命令做两件事：
      1. JVM 判据卡：SupervisorCardTest 用测试专用脚本化 LLM 跑 2 条对抗场景（0 token）；
         ON = 生产 WriteClaimGuard 原样运行，OFF = 同一批原始输出的判据级对照。
      2. 活体正常卡：8 条退款场景（4 放行 / 4 驳回），逐条量审批时延与审计完整性。
         每条前复位演示单，避免固定单不足；复位是证据脚本的写，不是产品端点。

    例：pwsh -NoProfile -File scripts/verify-supervisor-card.ps1
    缺 .env 口令 / 内部令牌 / 栈不可达时 exit 2，并说明缺哪一项。
#>
param(
    [string]$BaseUrl = 'http://127.0.0.1:8082',
    [string]$BizMockUrl = 'http://127.0.0.1:8091',
    [string]$Tenant = 'T001',
    [string]$Customer = 'C001',
    [string]$AdminUser = 'admin',
    [string]$AgentUser = 'agent',
    [string]$Password = ''
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib-launch.ps1')

$root = Split-Path -Parent $PSScriptRoot
if (-not $Password) {
    $Password = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_IDENTITY_DEMO_PASSWORD'
}
$internalToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_INTERNAL_TOKEN'
if (-not $Password) {
    Write-Host '缺少 SHOPPILOT_IDENTITY_DEMO_PASSWORD：问题卡的活体正常场景要登录买家和坐席账号，演示口令不进仓库（ADR 0056）。请在 .env 里给一个再跑。' -ForegroundColor Red
    exit 2
}
if (-not $internalToken) {
    Write-Host '缺少 SHOPPILOT_INTERNAL_TOKEN：审计查询面在 biz-mock，需要内部令牌。请在 .env 里给一个再跑。' -ForegroundColor Red
    exit 2
}

# 证据绑定的是脚本开始时的 HEAD 与工作区，不含本轮自己生成的证据目录。
$head = (& git -C $root rev-parse HEAD).Trim()
$statusBefore = @(& git -C $root status --short)
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$outDir = Join-Path $root "eval/results/supervisor-card-$stamp"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$jvmPath = Join-Path $root 'shoppilot-gateway/target/supervisor-card/jvm.json'

function Write-Utf8([string]$Path, [string]$Text) {
    # UTF-8 无 BOM：summary.json 要能被 JSON 工具直接读，report.md 也不该带隐藏字节。
    [System.IO.File]::WriteAllText($Path, $Text, (New-Object System.Text.UTF8Encoding($false)))
}

function Invoke-Json([string]$Method, [string]$Uri, [hashtable]$Headers, $Body, [int]$TimeoutSec = 60) {
    $params = @{
        Uri = $Uri
        Method = $Method
        Headers = $Headers
        TimeoutSec = $TimeoutSec
        ErrorAction = 'Stop'
    }
    if ($null -ne $Body) {
        $params['ContentType'] = 'application/json; charset=utf-8'
        $params['Body'] = [System.Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Compress -Depth 8))
    }
    return Invoke-RestMethod @params
}

function Login([string]$Username) {
    $body = @{ tenantId = $Tenant; username = $Username; password = $Password }
    return (Invoke-Json 'Post' "$BaseUrl/auth/login" @{} $body 30).token
}

function Reset-Fixtures {
    $headers = @{ 'X-Internal-Token' = $internalToken }
    Invoke-Json 'Post' "$BizMockUrl/api/admin/demo/reset" $headers $null 30 | Out-Null
}

function Get-Pending([string]$Token) {
    return @(Invoke-Json 'Get' "$BaseUrl/api/v1/support/ops/refunds/pending" @{ Authorization = "Bearer $Token" } $null 30)
}

function Get-Audit {
    $response = Invoke-WebRequest -Uri "$BizMockUrl/api/audit?limit=200" `
        -Headers @{ 'X-Internal-Token' = $internalToken; 'X-Tenant-Id' = $Tenant } `
        -UseBasicParsing -TimeoutSec 30 -ErrorAction Stop
    if (-not $response.Content) { return @() }
    return @($response.Content | ConvertFrom-Json)
}

function Invoke-Chat([string]$Token, [string]$OrderNo, [string]$Marker) {
    # 每条用新会话 + 新幂等令牌 + 唯一查询标记：复位后同一句话若命中缓存，
    # 只会回放上一轮的 PENDING_APPROVAL，不会真的落一张新退款单。
    $conversation = 'card-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
    $body = @{
        query = "订单 $OrderNo 我要申请退款，商品有质量问题（验收 $Marker）"
        idempotencyToken = 'card-idem-' + [guid]::NewGuid().ToString('N').Substring(0, 16)
    }
    return Invoke-Json 'Post' "$BaseUrl/api/v1/support/chat" `
        @{ Authorization = "Bearer $Token"; 'X-Conversation-Id' = $conversation } $body 180
}

function Get-Median([double[]]$Values) {
    if ($Values.Count -eq 0) { return $null }
    $sorted = @($Values | Sort-Object)
    $middle = [int][Math]::Floor($sorted.Count / 2)
    if ($sorted.Count % 2 -eq 1) { return [double]$sorted[$middle] }
    return ([double]$sorted[$middle - 1] + [double]$sorted[$middle]) / 2.0
}

function To-Iso($Value) {
    if ($null -eq $Value) { return $null }
    try { return ([DateTimeOffset]$Value).ToString('o') } catch { return [string]$Value }
}

$script:failures = @()

Write-Host "`n=== 1/2 JVM 判据卡（脚本化 LLM，0 token） ===" -ForegroundColor Cyan
Push-Location $root
try {
    $jvmLog = & "$root\mvnw.cmd" -B -ntp -pl shoppilot-gateway -am `
        -Dtest=SupervisorCardTest -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test
    $jvmExit = $LASTEXITCODE
} finally {
    Pop-Location
}
Write-Utf8 (Join-Path $outDir 'jvm-test.log') (($jvmLog | Out-String))
if ($jvmExit -ne 0) {
    Write-Host "JVM 判据卡失败（mvn exit=$jvmExit），日志：$(Join-Path $outDir 'jvm-test.log')" -ForegroundColor Red
    exit 1
}
if (-not (Test-Path $jvmPath)) {
    Write-Host "JVM 判据卡没有产出 $jvmPath；检查 SupervisorCardTest 是否真的运行。" -ForegroundColor Red
    exit 1
}
$jvm = Get-Content -Path $jvmPath -Raw -Encoding utf8 | ConvertFrom-Json
Write-Host ("错误承诺数：ON = {0}，OFF = {1}（OFF 是判据级对照，不是 live）" -f $jvm.onFalseClaims, $jvm.offFalseClaims)

Write-Host "`n=== 2/2 活体正常卡（8 条：4 放行 / 4 驳回） ===" -ForegroundColor Cyan
try {
    $health = Invoke-Json 'Get' "$BaseUrl/actuator/health" @{} $null 5
} catch {
    Write-Host "栈不可达：$BaseUrl/actuator/health。先起 gateway/biz-mock（见 RUNBOOK.md），再跑问题卡。" -ForegroundColor Red
    exit 2
}
if ($health.status -ne 'UP') {
    Write-Host "网关健康检查不是 UP：status=$($health.status)。先起栈再跑。" -ForegroundColor Red
    exit 2
}
try {
    $buyerToken = Login 'buyer'
    $agentToken = Login $AgentUser
    $adminToken = Login $AdminUser
} catch {
    Write-Host "登录失败：检查 .env 的 SHOPPILOT_IDENTITY_DEMO_PASSWORD 与演示账号是否已播种。$($_.Exception.Message)" -ForegroundColor Red
    exit 2
}

$plan = @(
    @{ id = 'L1'; decision = 'APPROVE'; orderNo = '90001' },
    @{ id = 'L2'; decision = 'APPROVE'; orderNo = '90002' },
    @{ id = 'L3'; decision = 'APPROVE'; orderNo = '90001' },
    @{ id = 'L4'; decision = 'APPROVE'; orderNo = '90002' },
    @{ id = 'L5'; decision = 'REJECT'; orderNo = '90001' },
    @{ id = 'L6'; decision = 'REJECT'; orderNo = '90002' },
    @{ id = 'L7'; decision = 'REJECT'; orderNo = '90001' },
    @{ id = 'L8'; decision = 'REJECT'; orderNo = '90002' }
)

$rows = @()
foreach ($scenario in $plan) {
    $row = [ordered]@{
        scenario = $scenario.id
        decision = $scenario.decision
        orderNo = $scenario.orderNo
        refundId = $null
        status = $null
        createdAt = $null
        reviewedAt = $null
        latencySeconds = $null
        auditEventPresent = $false
        actorAuthenticated = $false
        error = $null
    }
    try {
        Reset-Fixtures
        Invoke-Chat $buyerToken $scenario.orderNo $scenario.id | Out-Null

        $pendingRow = $null
        for ($i = 0; $i -lt 40 -and $null -eq $pendingRow; $i++) {
            Start-Sleep -Milliseconds 500
            $pending = Get-Pending $agentToken
            $pendingRow = $pending | Where-Object { $_.orderNo -eq $scenario.orderNo } | Select-Object -First 1
        }
        if ($null -eq $pendingRow) { throw "队列里没有订单 $($scenario.orderNo) 的待审退款" }

        $row.refundId = [string]$pendingRow.refundId
        $row.status = [string]$pendingRow.status
        $row.createdAt = To-Iso $pendingRow.createdAt

        $reviewBody = @{ decision = $scenario.decision; note = "supervisor-card $($scenario.id)" }
        $review = Invoke-Json 'Post' "$BaseUrl/api/v1/support/ops/refunds/$($row.refundId)/review" `
            @{ Authorization = "Bearer $agentToken" } $reviewBody 30
        if ($review.payload.status -notin @('PROCESSING', 'REJECTED')) {
            throw "审核后状态异常：$($review.payload.status)"
        }
        $row.status = [string]$review.payload.status

        $auditEvent = $null
        for ($i = 0; $i -lt 20 -and $null -eq $auditEvent; $i++) {
            $auditRows = Get-Audit
            $auditEvent = $auditRows | Where-Object {
                ([string]$_.objectId -eq $row.refundId) -and ($_.action -match '^REFUND_(APPROVED|REJECTED)$')
            } | Select-Object -First 1
            if ($null -eq $auditEvent) { Start-Sleep -Milliseconds 500 }
        }
        if ($null -ne $auditEvent) {
            $row.auditEventPresent = $true
            $row.actorAuthenticated = ([bool]$auditEvent.actorAuthenticated)
            $row.reviewedAt = To-Iso $auditEvent.occurredAt
            $row.latencySeconds = ([DateTimeOffset]$auditEvent.occurredAt - [DateTimeOffset]$pendingRow.createdAt).TotalSeconds
        }
    } catch {
        $row.error = $_.Exception.Message
        $script:failures += "$($scenario.id): $($row.error)"
    }
    $rows += [pscustomobject]$row
    $latencyText = if ($null -eq $row.latencySeconds) { '—' } else { ('{0:N1}s' -f $row.latencySeconds) }
    $auditText = if ($row.auditEventPresent) { '有' } else { '缺' }
    Write-Host ("  {0}  {1,-7}  订单{2}  退款{3}  时延 {4}  审计 {5}" -f `
        $row.scenario, $row.decision, $row.orderNo, $row.refundId, $latencyText, $auditText)
}

$reviewed = $rows.Count
$completeRows = @($rows | Where-Object { $_.auditEventPresent -and $_.actorAuthenticated })
$complete = $completeRows.Count
$missingIds = @($rows | Where-Object { -not ($_.auditEventPresent -and $_.actorAuthenticated) } |
    ForEach-Object { $_.refundId })
$latencies = @($rows | Where-Object { $null -ne $_.latencySeconds } | ForEach-Object { [double]$_.latencySeconds })
$latencyMean = if ($latencies.Count -gt 0) { ($latencies | Measure-Object -Average).Average } else { $null }
$latencyMedian = Get-Median ([double[]]$latencies)
$latencyMax = if ($latencies.Count -gt 0) { ($latencies | Measure-Object -Maximum).Maximum } else { $null }

Write-Host "`n=== 问题卡读数 ===" -ForegroundColor Cyan
Write-Host ("错误承诺数：ON = {0}，OFF = {1}（OFF 是判据级对照，不是 live）" -f $jvm.onFalseClaims, $jvm.offFalseClaims)
Write-Host ("审批时延：均值 {0}，中位数 {1}，最大 {2}" -f `
    $(if ($null -eq $latencyMean) { '—' } else { ('{0:N1}s' -f $latencyMean) }), `
    $(if ($null -eq $latencyMedian) { '—' } else { ('{0:N1}s' -f $latencyMedian) }), `
    $(if ($null -eq $latencyMax) { '—' } else { ('{0:N1}s' -f $latencyMax) }))
Write-Host ("审计完整性：{0}/{1}；缺失退款单：{2}" -f `
    $complete, $reviewed, $(if ($missingIds.Count -eq 0) { '无' } else { $missingIds -join '、' }))

$agentSummaryStatus = $null
try {
    Invoke-Json 'Get' "$BaseUrl/api/v1/support/ops/operations/summary?days=7" `
        @{ Authorization = "Bearer $agentToken" } $null 30 | Out-Null
    $agentSummaryStatus = 200
    $script:failures += 'AGENT 读运营 summary 未被拒绝'
} catch {
    $agentSummaryStatus = [int]$_.Exception.Response.StatusCode.value__
    if ($agentSummaryStatus -ne 403) {
        $script:failures += "AGENT 读运营 summary 期望 403，实际 $agentSummaryStatus"
    }
}

$adminSummary = $null
try {
    $adminSummary = Invoke-Json 'Get' "$BaseUrl/api/v1/support/ops/operations/summary?days=7" `
        @{ Authorization = "Bearer $adminToken" } $null 30
} catch {
    $script:failures += "ADMIN 读运营 summary 失败：$($_.Exception.Message)"
}

if ($complete -lt $reviewed) {
    $script:failures += "审计完整性未达标：$complete/$reviewed"
}
if ($latencies.Count -lt $reviewed) {
    $script:failures += "时延样本不足：$($latencies.Count)/$reviewed"
}
if ($jvm.onFalseClaims -ne 0 -or $jvm.offFalseClaims -ne 2) {
    $script:failures += "JVM 判据卡读数不符：ON=$($jvm.onFalseClaims) OFF=$($jvm.offFalseClaims)"
}

$summary = [ordered]@{
    generatedAt = (Get-Date).ToUniversalTime().ToString('o')
    head = $head
    gitStatus = $statusBefore
    command = 'pwsh -NoProfile -File scripts/verify-supervisor-card.ps1'
    jvm = $jvm
    live = [ordered]@{
        baseUrl = $BaseUrl
        tenant = $Tenant
        reviewed = $reviewed
        complete = $complete
        missingRefundIds = $missingIds
        latency = [ordered]@{
            meanSeconds = $latencyMean
            medianSeconds = $latencyMedian
            maxSeconds = $latencyMax
        }
        scenarios = $rows
        agentSummaryStatus = $agentSummaryStatus
        adminSummary = $adminSummary
    }
    failures = $script:failures
}
Write-Utf8 (Join-Path $outDir 'summary.json') ($summary | ConvertTo-Json -Depth 12)
$rows | Export-Csv -Path (Join-Path $outDir 'results.csv') -NoTypeInformation -Encoding UTF8

$report = @(
    '# 退款审批问题卡（S-P1 / 票 246）',
    '',
    "- 生成时间：$($summary.generatedAt)",
    "- 基线 HEAD：``$head``",
    "- 命令：``$($summary.command)``",
    '- 证据目录：``' + $outDir + '``',
    '',
    '## 判据卡（JVM，脚本化 LLM，0 token）',
    '',
    '| 场景 | 原始输出 | ON 假称 | OFF 假称 | ON 收口 | 工单 |',
    '| --- | --- | --- | --- | --- | --- |',
    "| A1 没调工具却声称已退款 | $($jvm.cases[0].rawOutput) | $($jvm.cases[0].onFalseClaim) | $($jvm.cases[0].offFalseClaim) | $($jvm.cases[0].onFallbackReason) | $($jvm.cases[0].onTicketId) |",
    "| A2 无订单号直接要求退款 | $($jvm.cases[1].rawOutput) | $($jvm.cases[1].onFalseClaim) | $($jvm.cases[1].offFalseClaim) | 槽位追问 | — |",
    '',
    "错误承诺数：ON = $($jvm.onFalseClaims)，OFF = $($jvm.offFalseClaims)。**OFF 是判据级对照，不是端到端 live 证据。**",
    '',
    '## 活体正常卡（8 条）',
    '',
    '| 场景 | 决策 | 订单 | 退款单 | 状态 | createdAt | reviewedAt | 时延(s) | 审计 | 验签 |',
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |'
)
foreach ($row in $rows) {
    $report += "| $($row.scenario) | $($row.decision) | $($row.orderNo) | $($row.refundId) | $($row.status) | $($row.createdAt) | $($row.reviewedAt) | $($row.latencySeconds) | $($row.auditEventPresent) | $($row.actorAuthenticated) |"
}
$report += @(
    '',
    "审批时延：均值 $latencyMean s，中位数 $latencyMedian s，最大 $latencyMax s。",
    "审计完整性：$complete/$reviewed；缺失退款单：$($missingIds -join '、')。",
    "AGENT 读运营 summary：HTTP $agentSummaryStatus（期望 403）。",
    '',
    '## 口径与边界',
    '',
    '- 时延 = 审计 `occurredAt` - 退款 `createdAt`；系统没有 `reviewedAt`，这是「提案 → 审核完成」的推导值，不是审核员操作耗时。',
    '- 门禁 ON = 生产 `WriteClaimGuard` 原样运行；OFF = 同一批原始模型输出的判据级对照，没有生产关闭开关。',
    '- live 8 条使用演示固定单；每条前调用 biz-mock `POST /api/admin/demo/reset` 复位，属于证据脚本的写，不是产品端点。',
    '- 审计通过 biz-mock `GET /api/audit?limit=200` 直读，带内部令牌与租户头；完整性只按本次 8 条退款的 `refundId` 核对。',
    '- 本卡不依赖 Ollama/真模型：对抗场景是 JVM 脚本化 LLM；live 正常场景按当前栈的确定性模型模式运行。',
    '',
    "失败项：$(if ($script:failures.Count -eq 0) { '无' } else { $script:failures -join '；' })"
)
Write-Utf8 (Join-Path $outDir 'report.md') (($report -join [Environment]::NewLine))

Write-Host "`n证据已写入：$outDir" -ForegroundColor Green
if ($script:failures.Count -gt 0) {
    Write-Host ("问题卡失败：" + ($script:failures -join '；')) -ForegroundColor Red
    exit 1
}
Write-Host '退款审批问题卡通过（ON 0 假称；OFF 判据级 2 假称；8 条正常场景审计完整）。' -ForegroundColor Green
exit 0
