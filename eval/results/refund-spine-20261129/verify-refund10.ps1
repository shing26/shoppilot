param(
    [string]$BaseUrl = 'http://127.0.0.1:8082',
    [string]$BizMockUrl = 'http://127.0.0.1:8091',
    [string]$Tenant = 'T001',
    [string]$Customer = 'C001',
    [string]$AgentUser = 'agent',
    [int]$NormalRuns = 8,
    [int]$DegradedRuns = 2
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
while (-not (Test-Path (Join-Path $root 'scripts\lib-launch.ps1'))) {
    $parent = Split-Path -Parent $root
    if ($parent -eq $root) { throw '找不到仓库根（scripts/lib-launch.ps1）' }
    $root = $parent
}
. (Join-Path $root 'scripts\lib-launch.ps1')
$internalToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_INTERNAL_TOKEN'
$agentPassword = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_IDENTITY_DEMO_PASSWORD'
$opsToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_OPS_TOKEN'
if (-not $internalToken -or -not $agentPassword -or -not $opsToken) {
    Write-Host '缺少内部令牌 / 演示口令 / ops 令牌，先检查 .env' -ForegroundColor Red
    exit 2
}

$script:results = @()
$script:failures = @()

function Assert-Run([string]$name, [bool]$ok, [string]$detail) {
    $mark = if ($ok) { 'PASS' } else { 'FAIL' }
    $color = if ($ok) { 'Green' } else { 'Red' }
    Write-Host ("    {0}  {1}{2}" -f $mark, $name, $(if ($detail) { "  $detail" } else { '' })) -ForegroundColor $color
    if (-not $ok) { $script:failures += $name }
}

function Get-MockToken([string]$tenantId, [string]$customerId) {
    return (Invoke-RestMethod -Uri "$BaseUrl/auth/mock-token" -Method Post -ContentType 'application/json' `
        -Body (@{ tenantId = $tenantId; customerId = $customerId } | ConvertTo-Json -Compress)).token
}

function Get-AgentToken([string]$tenantId) {
    return (Invoke-RestMethod -Uri "$BaseUrl/auth/login" -Method Post -ContentType 'application/json' `
        -Body (@{ tenantId = $tenantId; username = $AgentUser; password = $agentPassword } | ConvertTo-Json -Compress)).token
}

function Invoke-Stream([string]$token, [string]$query, [string]$idemToken) {
    $headers = @{ Authorization = "Bearer $token"; 'X-Conversation-Id' = ('conv-r10-' + [guid]::NewGuid()) }
    $body = @{ query = $query; idempotencyToken = $idemToken } | ConvertTo-Json -Compress
    return (Invoke-WebRequest -Uri "$BaseUrl/api/v1/support/chat/stream" -Method Post -Headers $headers `
        -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType 'application/json; charset=utf-8' `
        -TimeoutSec 180 -UseBasicParsing).Content
}

function Invoke-Ask([string]$token, [string]$query) {
    $body = @{ query = $query } | ConvertTo-Json -Compress
    return (Invoke-RestMethod -Uri "$BaseUrl/api/v1/support/chat" -Method Post `
        -Headers @{ Authorization = "Bearer $token" } `
        -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType 'application/json; charset=utf-8' `
        -TimeoutSec 180).answer
}

function Get-Pending([string]$token) {
    return @(Invoke-RestMethod -Uri "$BaseUrl/api/v1/support/ops/refunds/pending" `
        -Headers @{ Authorization = "Bearer $token" })
}

function Invoke-Review([string]$token, [string]$refundId, [string]$decision) {
    return Invoke-RestMethod -Uri "$BaseUrl/api/v1/support/ops/refunds/$refundId/review" -Method Post `
        -Headers @{ Authorization = "Bearer $token" } `
        -Body (@{ decision = $decision } | ConvertTo-Json -Compress) -ContentType 'application/json'
}

function Get-OrderDetail([string]$token, [string]$orderNo) {
    return Invoke-RestMethod -Uri "$BaseUrl/api/v1/support/orders/mine/$orderNo" `
        -Headers @{ Authorization = "Bearer $token" }
}

function Get-OrderDetailStatus([string]$token, [string]$orderNo) {
    $r = Invoke-WebRequest -Uri "$BaseUrl/api/v1/support/orders/mine/$orderNo" `
        -Headers @{ Authorization = "Bearer $token" } -SkipHttpErrorCheck -UseBasicParsing
    return [int]$r.StatusCode
}

function Reset-Fixtures {
    Invoke-RestMethod -Uri "$BizMockUrl/api/admin/demo/reset" -Method Post `
        -Headers @{ 'X-Internal-Token' = $internalToken } | Out-Null
}

function Get-RefundCount {
    return (Invoke-RestMethod -Uri "$BizMockUrl/api/admin/stats" `
        -Headers @{ 'X-Internal-Token' = $internalToken }).refunds
}

function Invoke-Ops([string]$method, [string]$path, $body, [string]$buyerToken) {
    $params = @{
        Uri = "$BaseUrl$path"
        Method = $method
        Headers = @{ Authorization = "Bearer $buyerToken"; 'X-Ops-Token' = $opsToken }
        TimeoutSec = 60
    }
    if ($null -ne $body) {
        $params.ContentType = 'application/json; charset=utf-8'
        $params.Body = [Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Compress))
    }
    return Invoke-RestMethod @params
}

function Reset-Faults([string]$buyerToken) {
    Invoke-Ops 'PUT' '/api/v1/support/ops/llm-fault' @{ mode = 'none' } $buyerToken | Out-Null
    Invoke-Ops 'PUT' '/api/v1/support/ops/fault' @{ delayMs = 0; failRate = 0.0 } $buyerToken | Out-Null
}

function Get-FallbackOf([string]$raw) {
    $m = [regex]::Match($raw, '(?m)^data:\{"reason":"([A-Z_]+)"(?:,"ticketId":"([^"]+)")?\}')
    if (-not $m.Success) { return @{ reason = ''; ticketId = '' } }
    return @{ reason = $m.Groups[1].Value; ticketId = $m.Groups[2].Value }
}

function Get-TokenText([string]$raw) {
    $parts = [regex]::Matches($raw, '(?m)^data:"([^"]*)"$') | ForEach-Object { $_.Groups[1].Value }
    return ($parts -join '')
}

function Get-TokensUsed([string]$buyerToken) {
    $c = Invoke-Ops 'GET' '/api/v1/support/ops/circuit' $null $buyerToken
    return [int]$c.tokensUsedToday
}

function Invoke-DirectApply([string]$orderNo, [string]$idemToken) {
    return Invoke-RestMethod -Uri "$BizMockUrl/api/tools/applyRefund" -Method Post -Headers @{
        'X-Internal-Token' = $internalToken
        'X-Tenant-Id' = $Tenant
        'X-Customer-Id' = $Customer
        'Idempotency-Token' = $idemToken
    } -ContentType 'application/json' -Body (@{ orderNo = $orderNo } | ConvertTo-Json -Compress)
}

$buyerProbe = Get-MockToken $Tenant $Customer
$tokensBefore = Get-TokensUsed $buyerProbe
$started = Get-Date
Write-Host "10x refund spine: normal=$NormalRuns degraded=$DegradedRuns" -ForegroundColor Cyan

for ($i = 1; $i -le ($NormalRuns + $DegradedRuns); $i++) {
    $kind = if ($i -le $NormalRuns) { 'normal' } else { 'degraded' }
    Write-Host "`n=== run $i/$($NormalRuns + $DegradedRuns) ($kind) ===" -ForegroundColor Cyan
    $script:failures = @()
    $readbackWording = $null
    try {
        Reset-Fixtures
        $buyer = Get-MockToken $Tenant $Customer
        $agent = Get-AgentToken $Tenant

        if ($kind -eq 'normal') {
            $before = Get-RefundCount
            $idem = 'r10-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
            $raw = Invoke-Stream $buyer "订单 90001 我要申请退款，商品有质量问题" $idem
            Assert-Run 'apply 90001 -> PENDING_APPROVAL' ($raw -match 'PENDING_APPROVAL') ''

            $pending = Get-Pending $agent
            $row = $pending | Where-Object { $_.orderNo -eq '90001' } | Select-Object -First 1
            Assert-Run '90001 appears in review queue' ($null -ne $row -and $row.status -eq 'PENDING_REVIEW') `
                $(if ($row) { "refundId=$($row.refundId)" } else { "queue=$($pending.Count)" })
            $approved = Invoke-Review $agent $row.refundId 'APPROVE'
            Assert-Run 'approve -> PROCESSING' ($approved.payload.status -eq 'PROCESSING') $approved.payload.status

            $detail = Get-OrderDetail $buyer '90001'
            Assert-Run '90001 detail RELEASED + PAYMENT_CHANNEL' `
                (($detail.refundReview -eq 'RELEASED') -and ($detail.payoutBoundary -eq 'PAYMENT_CHANNEL')) `
                "refundReview=$($detail.refundReview), payoutBoundary=$($detail.payoutBoundary)"

            $readback = Invoke-Ask $buyer '帮我查一下订单 90001 现在的状态'
            $readbackWording = [bool]($readback -match '放行')
            Assert-Run 'buyer readback states approval + payout boundary' `
                (($readback -match '放行|审核通过|通过审核|已通过退款审核|已通过审核') -and ($readback -match '支付渠道')) $readback
            Assert-Run 'buyer readback does not claim money moved' `
                (-not ($readback -match '已退款|退款成功|已到账')) ''

            $dup = Invoke-DirectApply '90001' $idem
            $afterDup = Get-RefundCount
            Assert-Run 'duplicate submit is IDEMPOTENT_REPLAY and adds no refund' `
                (($dup.status -eq 'IDEMPOTENT_REPLAY') -and ($afterDup -eq ($before + 1))) `
                "status=$($dup.status), refunds=$before->$afterDup"

            $otherBuyer = Get-MockToken 'T002' 'C001'
            $crossStatus = Get-OrderDetailStatus $otherBuyer '90001'
            Assert-Run 'cross-tenant order read is 404' ($crossStatus -eq 404) "status=$crossStatus"

            $idem2 = 'r10-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
            $raw2 = Invoke-Stream $buyer "订单 90002 我要申请退款" $idem2
            Assert-Run 'apply 90002 -> PENDING_APPROVAL' ($raw2 -match 'PENDING_APPROVAL') ''
            $pending2 = Get-Pending $agent
            $row2 = $pending2 | Where-Object { $_.orderNo -eq '90002' } | Select-Object -First 1
            $rejected = Invoke-Review $agent $row2.refundId 'REJECT'
            Assert-Run 'reject 90002 -> REJECTED' ($rejected.payload.status -eq 'REJECTED') $rejected.payload.status
            $detail2 = Get-OrderDetail $buyer '90002'
            Assert-Run '90002 detail REJECTED + PAYMENT_CHANNEL' `
                (($detail2.refundReview -eq 'REJECTED') -and ($detail2.payoutBoundary -eq 'PAYMENT_CHANNEL')) `
                "refundReview=$($detail2.refundReview), payoutBoundary=$($detail2.payoutBoundary)"

            $idem3 = 'r10-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
            $rollback = Invoke-DirectApply '90002' $idem3
            Assert-Run 'rejected 90002 can apply again' ($rollback.status -eq 'PENDING_APPROVAL') $rollback.status
        }
        else {
            Reset-Faults $buyer
            Invoke-Ops 'PUT' '/api/v1/support/ops/llm-fault' @{ mode = 'timeout' } $buyer | Out-Null
            try {
                $raw = Invoke-Stream $buyer "订单 90001 我要申请退款，商品有质量问题" ('r10-' + [guid]::NewGuid().ToString('N').Substring(0, 12))
                $fb = Get-FallbackOf $raw
                Assert-Run 'degraded refund returns LLM_TIMEOUT + queryable ticket' `
                    (($fb.reason -eq 'LLM_TIMEOUT') -and ($fb.ticketId -ne '')) `
                    "reason=$($fb.reason), ticket=$($fb.ticketId)"
                $answer = Get-TokenText $raw
                Assert-Run 'degraded answer does not claim the refund was handled' `
                    (-not ($answer -match '已提交|已受理|已办理|已退款|已修改|已成功')) $answer
                $detail = Get-OrderDetail $buyer '90001'
                Assert-Run 'degraded refund did not change order/refund state' `
                    (($null -eq $detail.refundReview) -and ($detail.status -ne 'REFUNDING')) `
                    "status=$($detail.status), refundReview=$($detail.refundReview)"
                $otherBuyer = Get-MockToken 'T002' 'C001'
                $crossStatus = Get-OrderDetailStatus $otherBuyer '90001'
                Assert-Run 'cross-tenant order read is 404' ($crossStatus -eq 404) "status=$($crossStatus)"
            }
            finally {
                Reset-Faults $buyer
            }
        }
    }
    catch {
        Assert-Run 'run completed without exception' $false $_.Exception.Message
    }

    $pass = ($script:failures.Count -eq 0)
    $script:results += [pscustomobject]@{
        Run = $i
        Kind = $kind
        Pass = $pass
        Failures = ($script:failures -join '; ')
        ReadbackSaysReleased = $readbackWording
    }
    if (-not $pass) {
        Write-Host ("run $i FAILED: " + ($script:failures -join '、')) -ForegroundColor Red
        break
    }
}

$tokensAfter = Get-TokensUsed $buyerProbe
$elapsed = (Get-Date) - $started
$script:results | Export-Csv -Path (Join-Path $PSScriptRoot 'results.csv') -NoTypeInformation -Encoding utf8
$summary = [pscustomobject]@{
    Started = $started.ToString('o')
    ElapsedSeconds = [int]$elapsed.TotalSeconds
    RunsRequested = $NormalRuns + $DegradedRuns
    RunsCompleted = @($script:results).Count
    Passed = @($script:results | Where-Object { $_.Pass }).Count
    TokenDelta = $tokensAfter - $tokensBefore
    ReadbackWordingPassed = @($script:results | Where-Object { $_.ReadbackSaysReleased -eq $true }).Count
}
$summary | ConvertTo-Json | Set-Content -Path (Join-Path $PSScriptRoot 'summary.json') -Encoding utf8
Write-Host "`n=== summary ===" -ForegroundColor Cyan
$script:results | Format-Table -AutoSize | Out-String | Write-Host
$summary | ConvertTo-Json | Write-Host

$failed = @($script:results | Where-Object { -not $_.Pass })
if ($failed.Count -gt 0 -or @($script:results).Count -ne ($NormalRuns + $DegradedRuns)) { exit 1 }
Write-Host '10x refund spine PASS' -ForegroundColor Green
