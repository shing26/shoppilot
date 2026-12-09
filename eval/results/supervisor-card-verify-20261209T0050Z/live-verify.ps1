# Verifier helper (read-only against repo; writes only into this evidence dir).
$ErrorActionPreference = 'Stop'
. (Join-Path 'D:\orca\workspaces\ShopPilot\conger\scripts' 'lib-launch.ps1')
$root = 'D:\orca\workspaces\ShopPilot\conger'
$out = 'D:\orca\workspaces\ShopPilot\conger\eval\results\supervisor-card-verify-20261209T0050Z'
$Base = 'http://127.0.0.1:8082'
$Biz = 'http://127.0.0.1:8091'
$Tenant = 'T001'
$password = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_IDENTITY_DEMO_PASSWORD'
$internal = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_INTERNAL_TOKEN'
$opsToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_OPS_TOKEN'
$result = [ordered]@{}

function J($method, $uri, $headers, $body, $timeout = 60) {
  $p = @{ Uri = $uri; Method = $method; Headers = $headers; TimeoutSec = $timeout; ErrorAction = 'Stop' }
  if ($null -ne $body) { $p['ContentType'] = 'application/json; charset=utf-8'; $p['Body'] = ([System.Text.Encoding]::UTF8.GetBytes(($body | ConvertTo-Json -Compress -Depth 8))) }
  return Invoke-RestMethod @p
}
function StatusOf($scriptblock) {
  try { $null = & $scriptblock; return 200 } catch {
    $r = $_.Exception.Response
    if ($r) { try { return [int]$r.StatusCode.value__ } catch { try { return [int]$r.StatusCode } catch { return -1 } } }
    return -1
  }
}
function Login($tenant, $user) { (J 'Post' "$Base/auth/login" @{} @{ tenantId = $tenant; username = $user; password = $password } 30).token }
function Reset-Fixtures { J 'Post' "$Biz/api/admin/demo/reset" @{ 'X-Internal-Token' = $internal } $null 30 | Out-Null }
function Stats { J 'Get' "$Biz/api/admin/stats" @{ 'X-Internal-Token' = $internal } $null 30 }
function Audits($tenant) { @(J 'Get' "$Biz/api/audit?limit=200" @{ 'X-Internal-Token' = $internal; 'X-Tenant-Id' = $tenant } $null 30) }
function Pending($token) { @(J 'Get' "$Base/api/v1/support/ops/refunds/pending" @{ Authorization = "Bearer $token" } $null 30) }
function Summary($token, $days) { J 'Get' "$Base/api/v1/support/ops/operations/summary?days=$days" @{ Authorization = "Bearer $token" } $null 30 }
function Chat($token, $orderNo, $marker) {
  $conv = 'vfy-' + [guid]::NewGuid().ToString('N').Substring(0, 12)
  J 'Post' "$Base/api/v1/support/chat" @{ Authorization = "Bearer $token"; 'X-Conversation-Id' = $conv } @{ query = "订单 $orderNo 我要申请退款，商品有质量问题（验收 $marker）"; idempotencyToken = 'vfy-' + [guid]::NewGuid().ToString('N').Substring(0, 16) } 180 | Out-Null
}
function WaitPending($agentToken, $orderNo) {
  for ($i = 0; $i -lt 40; $i++) { Start-Sleep -Milliseconds 500; $p = Pending $agentToken; $row = $p | Where-Object { $_.orderNo -eq $orderNo } | Select-Object -First 1; if ($null -ne $row) { return $row } }
  throw "pending row for order $orderNo not found"
}
function Review($agentToken, $refundId, $decision) { J 'Post' "$Base/api/v1/support/ops/refunds/$refundId/review" @{ Authorization = "Bearer $agentToken" } @{ decision = $decision; note = "verifier $decision" } 30 }
function WaitAudit($tenant, $refundId) {
  for ($i = 0; $i -lt 24; $i++) { $ev = Audits $tenant | Where-Object { ([string]$_.objectId -eq [string]$refundId) -and ($_.action -match '^REFUND_(APPROVED|REJECTED)$') } | Select-Object -First 1; if ($null -ne $ev) { return $ev }; Start-Sleep -Milliseconds 500 }
  return $null
}
function Iso($v) { if ($null -eq $v) { return $null }; try { return ([DateTimeOffset]$v).ToString('o') } catch { return [string]$v } }

$buyer = Login $Tenant 'buyer'
$agent = Login $Tenant 'agent'
$admin = Login $Tenant 'admin'

# ---------- AC1 auth matrix ----------
$result.AC1 = [ordered]@{
  adminGet = StatusOf { Summary $admin 7 }
  agentGet = StatusOf { Summary $agent 7 }
  buyerGet = StatusOf { Summary $buyer 7 }
  opsTokenOnly = StatusOf { J 'Get' "$Base/api/v1/support/ops/operations/summary?days=7" @{ 'X-Ops-Token' = $opsToken } $null 30 }
  opsTokenPlusAgent = StatusOf { J 'Get' "$Base/api/v1/support/ops/operations/summary?days=7" @{ Authorization = "Bearer $agent"; 'X-Ops-Token' = $opsToken } $null 30 }
}

# ---------- AC6 warm-up + row-count invariance ----------
Reset-Fixtures
Summary $admin 7 | Out-Null
$stats0 = Stats
$auditLen0 = (Audits $Tenant).Count
Summary $admin 7 | Out-Null
Summary $admin 7 | Out-Null
$stats1 = Stats
$auditLen1 = (Audits $Tenant).Count
$result.AC6 = [ordered]@{
  refundsBefore = $stats0.refunds; refundsAfter = $stats1.refunds
  ordersBefore = $stats0.orders; ordersAfter = $stats1.orders
  ticketsBefore = $stats0.tickets; ticketsAfter = $stats1.tickets
  auditBefore = $auditLen0; auditAfter = $auditLen1
  note = 'audit count via /api/audit?limit=200 length; exact while <200 events'
}

# ---------- AC4 clean recent events (two refunds, no reset between) ----------
Reset-Fixtures
Chat $buyer '90001' 'ac4a'
$p1 = WaitPending $agent '90001'
$r1 = Review $agent $p1.refundId 'APPROVE'
$e1 = WaitAudit $Tenant $p1.refundId
Chat $buyer '90002' 'ac4b'
$p2 = WaitPending $agent '90002'
$r2 = Review $agent $p2.refundId 'REJECT'
$e2 = WaitAudit $Tenant $p2.refundId
$sum4 = Summary $admin 7
$evList = @($sum4.recentRefundEvents)
$actions = @($evList | ForEach-Object { $_.action })
$ids = @($evList | ForEach-Object { [string]$_.objectId })
$desc = $true; for ($i = 1; $i -lt $evList.Count; $i++) { if ([DateTimeOffset]$evList[$i-1].occurredAt -lt [DateTimeOffset]$evList[$i].occurredAt) { $desc = $false } }
$result.AC4 = [ordered]@{
  count = $evList.Count
  actions = $actions
  onlyRefundActions = (@($actions | Where-Object { $_ -notin @('REFUND_APPROVED','REFUND_REJECTED') }).Count -eq 0)
  objectIds = $ids
  allResolveToCreated = (@($ids | Where-Object { $_ -notin @([string]$p1.refundId,[string]$p2.refundId) }).Count -eq 0)
  descOrder = $desc
  fieldsNonEmpty = (@($evList | Where-Object { -not $_.actor -or -not $_.action -or -not $_.occurredAt -or -not $_.objectId }).Count -eq 0)
}

# ---------- AC5 + AC2 controlled (3 spot checks, each after reset) ----------
$plan = @(
  @{ id='S1'; order='90001'; decision='APPROVE'; expect='PROCESSING' },
  @{ id='S2'; order='90002'; decision='APPROVE'; expect='PROCESSING' },
  @{ id='S3'; order='90001'; decision='REJECT';  expect='REJECTED' }
)
$spots = @()
$ac2 = [ordered]@{}
foreach ($s in $plan) {
  Reset-Fixtures
  Chat $buyer $s.order $s.id
  $p = WaitPending $agent $s.order
  $rv = Review $agent $p.refundId $s.decision
  $status = [string]$rv.payload.status
  $ev = WaitAudit $Tenant $p.refundId
  $latency = $null
  if ($ev) { $latency = ([DateTimeOffset]$ev.occurredAt - [DateTimeOffset]$p.createdAt).TotalSeconds }
  $authed = $false
  if ($ev) { $authed = [bool]$ev.actorAuthenticated }
  $spots += [pscustomobject]@{
    id=$s.id; refundId=[string]$p.refundId; decision=$s.decision; status=$status; expect=$s.expect
    createdAt=(Iso $p.createdAt); reviewedAt=(Iso $(if($ev){$ev.occurredAt}else{$null})); latencySeconds=$latency
    auditPresent=($null -ne $ev); actorAuthenticated=$authed
  }
  if ($s.id -eq 'S1') {
    $pendingLen = (Pending $agent).Count
    $sum2 = Summary $admin 7
    $ac2.pendingFromSummary = $sum2.pendingRefunds
    $ac2.pendingFromEndpoint = $pendingLen
    $ac2.avgFromSummary = $sum2.averageReviewSeconds
    $ac2.latencyComputed = $latency
    if ($null -ne $sum2.averageReviewSeconds -and $null -ne $latency) { $ac2.avgDelta = [Math]::Abs([double]$sum2.averageReviewSeconds - [double]$latency) } else { $ac2.avgDelta = $null }
    $ac2.semantics = $sum2.guardBlocks.semantics
    $ac2.guardToday = $sum2.guardBlocks.today
    $ac2.reviewed = $sum2.reviewAudit.reviewed
    $ac2.complete = $sum2.reviewAudit.complete
  }
}
$result.AC5 = $spots
$result.AC2 = $ac2

# ---------- AC3 funnel identity + window/clamp ----------
$sumD0 = Summary $admin 0
$sumD99 = Summary $admin 99
$sumD7 = Summary $admin 7
$f = $sumD7.refundFunnel
$winOk = $false
try { $delta = ([DateTimeOffset]$sumD7.generatedAt - [DateTimeOffset]$sumD7.windowStart).TotalDays; $winOk = [Math]::Abs($delta - [double]$sumD7.windowDays) -lt 0.01 } catch { $winOk = $false }
$result.AC3 = [ordered]@{
  proposed = $f.proposed; released = $f.released; rejected = $f.rejected; pending = $f.pending
  identityHolds = ([long]$f.proposed -eq ([long]$f.released + [long]$f.rejected + [long]$f.pending))
  days0Clamp = $sumD0.windowDays; days99Clamp = $sumD99.windowDays
  windowStartMatches = $winOk
  windowDays7 = $sumD7.windowDays
}

# ---------- AC12 tenant isolation ----------
$t2admin = Login 'T002' 'admin'
$t2buyer = Login 'T002' 'buyer'
$t2agent = Login 'T002' 'agent'
Reset-Fixtures
$t1Before = Summary $admin 7
Chat $t2buyer '91001' 'ac12t2b'
$p2row = WaitPending $t2agent '91001'
$t2sum = Summary $t2admin 7
$t1After = Summary $admin 7
$result.AC12 = [ordered]@{
  t2RefundId = [string]$p2row.refundId
  t1PendingBefore = $t1Before.pendingRefunds; t1PendingAfter = $t1After.pendingRefunds
  t2Pending = $t2sum.pendingRefunds
  t1FunnelBefore = $t1Before.refundFunnel.proposed; t1FunnelAfter = $t1After.refundFunnel.proposed
  t2FunnelProposed = $t2sum.refundFunnel.proposed
  t1DoesNotIncludeT2 = ([long]$t1After.pendingRefunds -eq [long]$t1Before.pendingRefunds)
}

$result | ConvertTo-Json -Depth 10 | Set-Content -Path (Join-Path $out 'live-verify.json') -Encoding UTF8
$result | ConvertTo-Json -Depth 10
