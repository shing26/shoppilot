# B14-SP / ADR 0092 三分钟演示：知识修订「发布即生效」纵切（契约 §8.2）。
#
# 一条命令跑完五步并落证据到 eval/results/knowledge-publish-<stamp>/：
#   ① 准备：坐席登录 + 买家点踩 → 复核 → 附稿；记录发布前 kbEpoch。
#   ② 成功路径：发布 → EFFECTIVE；完整快照两路 ruleId 集相等、kb_epoch=target；纪元恰好 +1。
#   ③ 买家立刻提问：新条款原文提问引用新条款；旧政策原文提问仍引用旧语料；再问一次走缓存仍引用新条款。
#   ④ 失败/降级：把 policy_rules 索引置 write block 当作 ES 故障 seam，发布另一条修订 →
#      FAILED、纪元不变、Qdrant 已回滚；解除 block 后原 id 重试成功、纪元 +1。
#   ⑤ 幂等与审计：已生效再发布 409；打印 PUBLISHED / EFFECTIVE / PUBLISH_FAILED 审计与计数器增量。
#
# v1.1：发布改为新纪元完整快照重建（文件语料 + 全部 PUBLISHED 修订），每次发布时延单独记录。
# 判据不依赖真模型：检索/双写/状态/审计全部是确定性读数；只有「买家提问」一步需要模型，
# 模型不可用时该步显式 SKIP 并写明原因，绝不假装跑过（契约 AC10）。
#
# 前置：`pwsh -NoProfile -File scripts/up.ps1`（网关 :8082、biz-mock :8091、ES :19200、
# Qdrant :16333、Redis 纪元与 .env 凭证都由它准备）。缺凭证按既有脚本口径 exit 2 并点名变量。
param(
    [string]$GatewayBase = $(if ($env:SHOPPILOT_GATEWAY_BASE) { $env:SHOPPILOT_GATEWAY_BASE } else { 'http://127.0.0.1:8082' }),
    [string]$BizMockBase = $(if ($env:SHOPPILOT_BIZMOCK_BASE) { $env:SHOPPILOT_BIZMOCK_BASE } else { 'http://127.0.0.1:8091' }),
    [string]$EsBase = $(if ($env:SHOPPILOT_ES_URL) { $env:SHOPPILOT_ES_URL } else { 'http://127.0.0.1:19200' }),
    [string]$QdrantBase = $(if ($env:SHOPPILOT_QDRANT_URL) { $env:SHOPPILOT_QDRANT_URL } else { 'http://127.0.0.1:16333' }),
    [string]$Tenant = 'T001',
    [string]$AgentUser = $(if ($env:SHOPPILOT_IDENTITY_AGENT) { $env:SHOPPILOT_IDENTITY_AGENT } else { 'agent' }),
    [string]$Customer = 'C190'
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'lib-launch.ps1')
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$outDir = Join-Path $root "eval/results/knowledge-publish-$stamp"
New-Item -ItemType Directory -Force $outDir | Out-Null
$started = Get-Date

$checks = [System.Collections.Generic.List[object]]::new()
$transcript = [System.Collections.Generic.List[string]]::new()
function Say([string]$text, [string]$color = 'Gray') {
    Write-Host $text -ForegroundColor $color
    $script:transcript.Add($text)
}
function Check([string]$name, [bool]$ok, [string]$detail = '') {
    $state = if ($ok) { 'PASS' } else { 'FAIL' }
    $color = if ($ok) { 'Green' } else { 'Red' }
    $checks.Add([pscustomobject]@{ name = $name; status = $state; detail = $detail })
    Say ("[{0}] {1}{2}" -f $state, $name, $(if ($detail) { "  — $detail" } else { '' })) $color
}
function Skip([string]$name, [string]$why) {
    $checks.Add([pscustomobject]@{ name = $name; status = 'SKIP'; detail = $why })
    Say ("[SKIP] {0}  — {1}" -f $name, $why) 'Yellow'
}

function Invoke-Api {
    param(
        [string]$Method, [string]$Uri,
        [hashtable]$Headers = @{}, $Body = $null, [int]$TimeoutSec = 180
    )
    $params = @{
        Method = $Method; Uri = $Uri; Headers = $Headers
        TimeoutSec = $TimeoutSec; SkipHttpErrorCheck = $true
    }
    if ($null -ne $Body) {
        $params.ContentType = 'application/json; charset=utf-8'
        $params.Body = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Depth 12 -Compress }
    }
    $response = Invoke-WebRequest @params
    # Actuator 的 Content-Type 是 application/vnd.spring-boot.actuator.v3+json，不带 charset：
    # PowerShell 7 会把这种响应体给成 byte[]，直接 ConvertFrom-Json 只会得到一串数字。
    $text = if ($response.Content -is [byte[]]) { [System.Text.Encoding]::UTF8.GetString($response.Content) } else { [string]$response.Content }
    $parsed = $null
    if ($text) {
        try { $parsed = $text | ConvertFrom-Json } catch { $parsed = $text }
    }
    [pscustomobject]@{ status = [int]$response.StatusCode; body = $parsed; text = $text }
}

function Get-KbEpoch {
    $health = Invoke-Api GET "$GatewayBase/actuator/health"
    $epoch = $health.body.components.knowledgeBase.details.kbEpoch
    if ($null -eq $epoch) { throw '健康明细里没有 components.knowledgeBase.details.kbEpoch' }
    [long]$epoch
}

function Get-Revision([string]$id, [hashtable]$headers) {
    $list = Invoke-Api GET "$GatewayBase/api/v1/support/ops/knowledge/revisions" -Headers $headers
    if ($list.status -ne 200) { throw "修订列表 HTTP $($list.status)" }
    @($list.body) | Where-Object { $_.id -eq $id } | Select-Object -First 1
}

function Get-EsDocs([string]$revisionId) {
    $body = @{
        size = 100
        _source = @('ruleId', 'kbEpoch', 'text', 'sourceDoc', 'title')
        query = @{ term = @{ sourceDoc = "rev-$revisionId" } }
    }
    $response = Invoke-Api POST "$EsBase/policy_rules/_search" -Body $body
    if ($response.status -ne 200) { throw "ES 查询 HTTP $($response.status)：$($response.text)" }
    @($response.body.hits.hits | ForEach-Object { $_.'_source' })
}

function Get-QdrantPoints([string]$revisionId) {
    $body = @{
        limit = 100
        with_payload = $true
        with_vector = $false
        filter = @{ must = @(@{ key = 'source_doc'; match = @{ value = "rev-$revisionId" } }) }
    }
    $response = Invoke-Api POST "$QdrantBase/collections/policy_rules/points/scroll" -Body $body
    if ($response.status -ne 200) { throw "Qdrant 查询 HTTP $($response.status)：$($response.text)" }
    @($response.body.result.points | ForEach-Object { $_.payload })
}

function Set-EsWriteBlock([bool]$blocked) {
    $body = @{ index = @{ blocks = @{ write = $blocked } } }
    $response = Invoke-Api PUT "$EsBase/policy_rules/_settings" -Body $body
    if ($response.status -ne 200) { throw "ES 写块设置失败 HTTP $($response.status)：$($response.text)" }
    $settings = Invoke-Api GET "$EsBase/policy_rules/_settings"
    $actual = $settings.body.policy_rules.settings.index.blocks.write
    "$actual"
}

# 审计要读 biz-mock 内部口（跨租户读同一条修订的事件），凭证不进仓库（ADR 0029/0056）。
$internalToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_INTERNAL_TOKEN'
if ([string]::IsNullOrWhiteSpace($internalToken)) {
    Say '缺少 SHOPPILOT_INTERNAL_TOKEN：演示脚本要直连 biz-mock /api/audit 读三条审计事件。' 'Red'
    Say '请在 .env 或环境里给一个再跑（脚本已按契约 AC10 exit 2，点名变量）。' 'Red'
    exit 2
}
$demoPassword = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_IDENTITY_DEMO_PASSWORD'
if ([string]::IsNullOrWhiteSpace($demoPassword)) {
    Say '缺少 SHOPPILOT_IDENTITY_DEMO_PASSWORD：§8.2 第 1 步要登录坐席/管理员账号。' 'Red'
    Say '请在 .env 或环境里给一个再跑（脚本已按契约 AC10 exit 2，点名变量）。' 'Red'
    exit 2
}
$opsToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_OPS_TOKEN'
if ([string]::IsNullOrWhiteSpace($opsToken)) { $opsToken = 'dev-ops-token' }

Say "B14-SP 发布即生效演示  $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')" 'Cyan'
Say "证据目录：$outDir"

# ---------------------------------------------------------------- 0. 前置
$gw = Invoke-Api GET "$GatewayBase/actuator/health/readiness"
if ($gw.status -ne 200 -or $gw.body.status -ne 'UP') {
    Say "网关未就绪（HTTP $($gw.status)）。先跑 pwsh -NoProfile -File scripts/up.ps1" 'Red'
    exit 2
}
$bm = Invoke-Api GET "$BizMockBase/actuator/health/readiness"
if ($bm.status -ne 200) { Say "biz-mock 未就绪（HTTP $($bm.status)）。先跑 scripts/up.ps1" 'Red'; exit 2 }
$es = Invoke-Api GET "$EsBase/"
$qd = Invoke-Api GET "$QdrantBase/readyz"
if ($es.status -ne 200 -or $qd.status -ne 200) {
    Say "ES/Qdrant 未就绪（ES $($es.status) / Qdrant $($qd.status)）。先跑 scripts/up.ps1" 'Red'
    exit 2
}
$index = Invoke-Api GET "$EsBase/policy_rules"
if ($index.status -eq 404) {
    Say 'ES 里没有 policy_rules 索引：先跑一次全量 ingest（scripts/ingest.ps1）再演示。' 'Red'
    exit 2
}
Check '0 栈与索引就绪（网关/biz-mock/ES/Qdrant）' $true "docs=$($index.body.policy_rules.docs.count)"

$staffLogin = Invoke-Api POST "$GatewayBase/auth/login" -Body @{
    tenantId = $Tenant; username = $AgentUser; password = $demoPassword
}
if ($staffLogin.status -ne 200) {
    Say "坐席登录失败（HTTP $($staffLogin.status)）：$($staffLogin.text)" 'Red'
    exit 2
}
$staffHeaders = @{
    Authorization = "Bearer $($staffLogin.body.token)"
    'X-Ops-Token' = $opsToken
}
$buyerToken = (Invoke-Api POST "$GatewayBase/auth/mock-token" -Body @{
    tenantId = $Tenant; customerId = $Customer
}).body.token
if ([string]::IsNullOrWhiteSpace($buyerToken)) { Say 'mock-token 领取失败' 'Red'; exit 2 }
$buyerHeaders = @{ Authorization = "Bearer $buyerToken" }
$internalHeaders = @{
    'X-Internal-Token' = $internalToken
    'X-Tenant-Id' = $Tenant
    'X-Customer-Id' = $Customer
}
Check '0b 坐席登录 + 买家身份就绪' ($staffLogin.body.role -in @('AGENT', 'ADMIN')) "role=$($staffLogin.body.role)"

$metricBefore = (Invoke-Api GET "$GatewayBase/actuator/prometheus").text
function Metric([string]$text, [string]$result) {
    $m = [regex]::Match($text, "shoppilot_knowledge_revisions_total\{[^}]*result=`"$result`"[^}]*\}\s+([0-9.]+)")
    if (-not $m.Success) { return $null }
    [double]$m.Groups[1].Value
}

# ---------------------------------------------------------------- 1. 准备
Say "`n== 1. 准备：点踩 → 复核 → 附稿 ==" 'Cyan'
# 旧政策原文（文件语料）与提问意图一致：检索按 triage 意图过滤，发布后必须仍可引用。
$preChatQuery = '签收后七天内可申请无理由退货，生鲜类目按平台规则另行处理，本店不额外加收手续费'
$preChat = Invoke-Api POST "$GatewayBase/api/v1/support/chat" -Headers $buyerHeaders -Body @{
    query = $preChatQuery; idempotencyToken = "verify-kp-pre-$stamp"
}
$preCitations = if ($preChat.status -eq 200) { @($preChat.body.citations).Count } else { -1 }
if ($preChat.status -ne 200) {
    Skip '1 发布前买家问答可用且能检索到旧语料' "问答 HTTP $($preChat.status)（模型不可用；后续判据不依赖模型）"
} else {
    Check '1 发布前买家问答可用且能检索到旧语料' ($preCitations -gt 0) `
        "status=$($preChat.status) citations=$preCitations"
}

$conversationA = "verify-kp-a-$stamp"
$feedbackA = Invoke-Api POST "$GatewayBase/api/v1/support/chat/feedback" -Headers $buyerHeaders -Body @{
    conversationId = $conversationA; verdict = 'DOWN'; reason = 'B14-SP 演示：发布即生效'
}
$feedbackIdA = $feedbackA.body.feedbackId
Check '1b 点踩落行并进复核队列' ($feedbackA.status -eq 200 -and $null -ne $feedbackIdA -and $feedbackA.body.reviewQueued) `
    "feedbackId=$feedbackIdA"
$reviewA = Invoke-Api PATCH "$GatewayBase/api/v1/support/ops/feedback/$feedbackIdA/review" -Headers $staffHeaders `
    -Body @{ decision = 'REVIEWED' }
Check '1c 复核完成（REVIEWED）' ($reviewA.status -eq 200) "status=$($reviewA.status)"

$clauseA = '本店破损理赔按 48 小时受理：签收后 48 小时内拍照可申请全额理赔。'
$bodyA = "## 破损理赔时效`n$clauseA`n该条款由人工复核后附稿，正文原样进入检索语料，系统不生成也不润色。"
# intent 必须与问句的 triage 意图一致：检索按 triage 意图过滤（HybridRetriever），
# 「破损理赔/时效」在这套词表里是 POLICY_FRESH；声明成别的意图会让新块对本次提问不可见。
$fileA = Invoke-Api POST "$GatewayBase/api/v1/support/ops/feedback/$feedbackIdA/revision" -Headers $staffHeaders -Body @{
    title = "破损理赔时效（B14-SP 演示 $stamp）"; body = $bodyA
    intent = 'POLICY_FRESH'; domain = 'ECOMMERCE'; scope = 'SHOP'
}
$revA = $fileA.body.id
Check '1d 附稿成功且为 DRAFT' ($fileA.status -eq 200 -and $fileA.body.status -eq 'DRAFT') "revisionId=$revA"

# KbEpoch.refresh 是 fixedDelay=5s 的本地缓存；等一轮刷新再读，避免拿 ingest 刚推进前的旧值当基线。
Start-Sleep -Seconds 6
$epochBeforeA = Get-KbEpoch
Say "发布前 kbEpoch=$epochBeforeA"

# ---------------------------------------------------------------- 2. 发布成功路径
Say "`n== 2. 成功路径：发布 → 双写 → 纪元 +1 ==" 'Cyan'
$publishStarted = Get-Date
$publishA = Invoke-Api POST "$GatewayBase/api/v1/support/ops/knowledge/revisions/$revA/publish" `
    -Headers $staffHeaders
$publishASeconds = [math]::Round(((Get-Date) - $publishStarted).TotalSeconds, 1)
Say "  成功路径发布耗时（完整快照重建）：${publishASeconds}s" 'DarkGray'
$targetA = $publishA.body.targetEpoch
$kbA = $publishA.body.kbEpoch
Check '2 发布返回 EFFECTIVE，target 与 kbEpoch 相同且 = 发布前 + 1' `
    ($publishA.status -eq 200 -and $publishA.body.publishState -eq 'EFFECTIVE' `
        -and $targetA -eq $epochBeforeA + 1 -and $kbA -eq $targetA) `
    "status=$($publishA.status) target=$targetA kbEpoch=$kbA（发布前 $epochBeforeA）"

$rowA = Get-Revision $revA $staffHeaders
Check '2b 列表三态为 EFFECTIVE（前端数据源）' `
    ($rowA.publishState -eq 'EFFECTIVE' -and $rowA.status -eq 'PUBLISHED') `
    "publishState=$($rowA.publishState) status=$($rowA.status)"

# 快照完整性（AC2）：target 纪元两路总数相等且非空（文件语料 + 全部 PUBLISHED 修订）。
$esAtTarget = Invoke-Api POST "$EsBase/policy_rules/_count" -Body @{ query = @{ term = @{ kbEpoch = $targetA } } }
$qdAtTarget = Invoke-Api POST "$QdrantBase/collections/policy_rules/points/count" `
    -Body @{ exact = $true; filter = @{ must = @(@{ key = 'kb_epoch'; match = @{ value = $targetA } }) } }
$esTargetCount = if ($esAtTarget.status -eq 200) { [long]$esAtTarget.body.count } else { -1 }
$qdTargetCount = if ($qdAtTarget.status -eq 200) { [long]$qdAtTarget.body.result.count } else { -1 }
Check '2a target 纪元完整快照：两路块数相等且非空' ($esTargetCount -gt 0 -and $esTargetCount -eq $qdTargetCount) `
    "ES=$esTargetCount Qdrant=$qdTargetCount target=$targetA"

$esA = Get-EsDocs $revA
$qdA = Get-QdrantPoints $revA
$esIds = @($esA | ForEach-Object { $_.ruleId } | Sort-Object)
$qdIds = @($qdA | ForEach-Object { $_.rule_id } | Sort-Object)
$esEpochs = @($esA | ForEach-Object { [long]$_.kbEpoch } | Sort-Object -Unique)
$qdEpochs = @($qdA | ForEach-Object { [long]$_.kb_epoch } | Sort-Object -Unique)
Check '2c 双写：两路 ruleId 集合相等且非空' `
    ($esIds.Count -gt 0 -and ($esIds -join ',') -eq ($qdIds -join ',')) `
    "ES=$($esIds.Count) Qdrant=$($qdIds.Count)"
Check '2d 两路 kb_epoch 都等于 target' `
    (($esEpochs -join ',') -eq "$targetA" -and ($qdEpochs -join ',') -eq "$targetA") `
    "ES=$($esEpochs -join ',') Qdrant=$($qdEpochs -join ',') target=$targetA"
$textA = ($esA | ForEach-Object { $_.text }) -join "`n"
Check '2e 新块正文是修订原文（含精确子串）' ($textA.Contains($clauseA)) "含「$clauseA」"

# ---------------------------------------------------------------- 3. 买家立刻提问
Say "`n== 3. 买家立刻提问（引用新条款） ==" 'Cyan'
# 契约 §8.2 第 3 步：直接用新条款原文提问。
$postPublishQuery = $clauseA
$ask1 = Invoke-Api POST "$GatewayBase/api/v1/support/chat" -Headers $buyerHeaders -Body @{
    query = $postPublishQuery; idempotencyToken = "verify-kp-post-$stamp"
}
$cited1 = @($ask1.body.citations | Where-Object { $esIds -contains $_ })
$chatOk1 = $ask1.status -eq 200 -and $cited1.Count -gt 0
if ($ask1.status -ne 200) {
    Skip '3 发布后立刻提问引用新条款' "问答 HTTP $($ask1.status)（模型不可用；检索/双写证据见 2c-2e）"
} else {
    Check '3 发布后立刻提问引用新条款' $chatOk1 `
        "citations=$(($ask1.body.citations | Measure-Object).Count) 命中新 ruleId=$($cited1.Count) cacheLayer=$($ask1.body.cacheLayer) degraded=$($ask1.body.degraded)"
    if ($cited1.Count -gt 0) {
        $quoted = @($esA | Where-Object { $cited1 -contains $_.ruleId } | ForEach-Object { $_.text }) -join ' | '
        Say "  引用原文：$quoted" 'DarkGray'
    }
}

$ask2 = Invoke-Api POST "$GatewayBase/api/v1/support/chat" -Headers $buyerHeaders -Body @{
    query = $postPublishQuery; idempotencyToken = "verify-kp-post-again-$stamp"
}
if ($ask2.status -ne 200) {
    Skip '3b 重复提问走缓存仍引用新条款' "问答 HTTP $($ask2.status)"
} else {
    $cited2 = @($ask2.body.citations | Where-Object { $esIds -contains $_ })
    Check '3b 重复提问走缓存仍引用新条款' `
        ($cited2.Count -gt 0 -and $ask2.body.cacheLayer -in @('L1', 'L2')) `
        "cacheLayer=$($ask2.body.cacheLayer) 命中新 ruleId=$($cited2.Count)"
}

# AC1 / AC10 v1.1：发布后旧政策（文件语料，非本次修订）仍可检索，回答引用包含旧政策原句。
$oldAfter = Invoke-Api POST "$GatewayBase/api/v1/support/chat" -Headers $buyerHeaders -Body @{
    query = $preChatQuery; idempotencyToken = "verify-kp-old-after-$stamp"
}
$oldAfterCitations = if ($oldAfter.status -eq 200) { @($oldAfter.body.citations).Count } else { -1 }
if ($oldAfter.status -ne 200) {
    Skip '3c 发布后旧政策仍可检索' "问答 HTTP $($oldAfter.status)"
} else {
    Check '3c 发布后旧政策仍可检索' ($oldAfterCitations -gt 0) `
        "citations=$oldAfterCitations（发布前 $preCitations）"
}

# ---------------------------------------------------------------- 4. 失败 / 降级路径
Say "`n== 4. 失败路径：ES write block → FAILED → 恢复 → 原 id 重试 ==" 'Cyan'
$conversationB = "verify-kp-b-$stamp"
$feedbackB = Invoke-Api POST "$GatewayBase/api/v1/support/chat/feedback" -Headers $buyerHeaders -Body @{
    conversationId = $conversationB; verdict = 'DOWN'; reason = 'B14-SP 演示：失败可重试'
}
$feedbackIdB = $feedbackB.body.feedbackId
$null = Invoke-Api PATCH "$GatewayBase/api/v1/support/ops/feedback/$feedbackIdB/review" -Headers $staffHeaders `
    -Body @{ decision = 'REVIEWED' }
$clauseB = '本店安装服务按 72 小时预约：下单后 72 小时内客服会电话确认上门时间。'
$bodyB = "## 安装预约时效`n$clauseB`n该条款用于验证写失败回滚与同 id 重试。"
$fileB = Invoke-Api POST "$GatewayBase/api/v1/support/ops/feedback/$feedbackIdB/revision" -Headers $staffHeaders -Body @{
    title = "安装预约时效（B14-SP 演示 $stamp）"; body = $bodyB
    intent = 'POLICY_SHIPPING'; domain = 'ECOMMERCE'; scope = 'SHOP'
}
$revB = $fileB.body.id
Check '4 第二条修订附稿为 DRAFT' ($fileB.status -eq 200 -and $fileB.body.status -eq 'DRAFT') "revisionId=$revB"

$epochBeforeB = Get-KbEpoch
$blockState = Set-EsWriteBlock $true
Check '4b ES 故障 seam 已起（policy_rules 写块）' ($blockState -eq 'true') "index.blocks.write=$blockState"

# 发布放后台异步发（HttpClient task），同时轮询列表，尽量抓到 PENDING 的「发布中…」。
$httpClient = [System.Net.Http.HttpClient]::new()
$httpClient.Timeout = [TimeSpan]::FromSeconds(120)
$publishRequest = [System.Net.Http.HttpRequestMessage]::new('POST',
    "$GatewayBase/api/v1/support/ops/knowledge/revisions/$revB/publish")
$null = $publishRequest.Headers.TryAddWithoutValidation('Authorization', "Bearer $($staffLogin.body.token)")
$null = $publishRequest.Headers.TryAddWithoutValidation('X-Ops-Token', $opsToken)
$publishTask = $httpClient.SendAsync($publishRequest)
$sawPending = $false
$pendingDeadline = (Get-Date).AddSeconds(20)
while (-not $publishTask.IsCompleted -and (Get-Date) -lt $pendingDeadline) {
    $polled = Get-Revision $revB $staffHeaders
    if ($polled.publishState -eq 'PENDING') { $sawPending = $true; break }
    Start-Sleep -Milliseconds 40
}
$publishBResponse = $publishTask.GetAwaiter().GetResult()
$publishBText = $publishBResponse.Content.ReadAsStringAsync().GetAwaiter().GetResult()
$publishBStatus = [int]$publishBResponse.StatusCode
$publishB = try { $publishBText | ConvertFrom-Json } catch { $null }
Check '4c 发布失败返回 502（downstream_unreachable）' `
    ($publishBStatus -eq 502 -and $publishB.code -eq 'downstream_unreachable') `
    "status=$publishBStatus code=$($publishB.code)"
$pendingState = if ($sawPending) { 'PASS' } else { 'SKIP' }
$checks.Add([pscustomobject]@{
    name = '4d 捕获到 PENDING「发布中…」'; status = $pendingState
    detail = if ($sawPending) { '轮询列表命中' } else { '编排太快未捕获；三态文案由前端组件测试覆盖' }
})
Say ("[{0}] 4d 捕获到 PENDING「发布中…」  — {1}" -f $pendingState,
    $(if ($sawPending) { '轮询列表命中' } else { '编排太快未捕获；三态文案由前端组件测试覆盖' })) `
    $(if ($sawPending) { 'Green' } else { 'Yellow' })

$rowBFailed = Get-Revision $revB $staffHeaders
$epochAfterB = Get-KbEpoch
Check '4e 状态 FAILED、错误可读、纪元不变' `
    ($rowBFailed.publishState -eq 'FAILED' -and -not [string]::IsNullOrWhiteSpace($rowBFailed.publishError) `
        -and $epochAfterB -eq $epochBeforeB) `
    "publishState=$($rowBFailed.publishState) kbEpoch=$epochAfterB（失败前 $epochBeforeB） error=$($rowBFailed.publishError)"
$esB = @(Get-EsDocs $revB)
$qdB = @(Get-QdrantPoints $revB)
Check '4f 失败回滚：Qdrant 与 ES 都没有本次新块' ($esB.Count -eq 0 -and $qdB.Count -eq 0) `
    "ES=$($esB.Count) Qdrant=$($qdB.Count)"

$unblocked = Set-EsWriteBlock $false
Check '4g 故障 seam 已解除' ($unblocked -eq 'false') "index.blocks.write=$unblocked"

$retryBStarted = Get-Date
$retryB = Invoke-Api POST "$GatewayBase/api/v1/support/ops/knowledge/revisions/$revB/retry" -Headers $staffHeaders
$retryBSeconds = [math]::Round(((Get-Date) - $retryBStarted).TotalSeconds, 1)
Say "  失败重试发布耗时（完整快照重建）：${retryBSeconds}s" 'DarkGray'
$targetB = $retryB.body.targetEpoch
Check '4h 原 id 重试成功，纪元 +1' `
    ($retryB.status -eq 200 -and $retryB.body.publishState -eq 'EFFECTIVE' `
        -and $targetB -eq $epochBeforeB + 1 -and $retryB.body.kbEpoch -eq $targetB) `
    "status=$($retryB.status) target=$targetB kbEpoch=$($retryB.body.kbEpoch)"
$esB2 = @(Get-EsDocs $revB)
$qdB2 = @(Get-QdrantPoints $revB)
$esB2Ids = @($esB2 | ForEach-Object { $_.ruleId } | Sort-Object)
$qdB2Ids = @($qdB2 | ForEach-Object { $_.rule_id } | Sort-Object)
Check '4i 重试后两路块齐全且同集' `
    ($esB2Ids.Count -gt 0 -and ($esB2Ids -join ',') -eq ($qdB2Ids -join ',') `
        -and (@($esB2 | ForEach-Object { [long]$_.kbEpoch } | Sort-Object -Unique) -join ',') -eq "$targetB" `
        -and (@($qdB2 | ForEach-Object { [long]$_.kb_epoch } | Sort-Object -Unique) -join ',') -eq "$targetB") `
    "ES=$($esB2Ids.Count) Qdrant=$($qdB2Ids.Count) target=$targetB"

# ---------------------------------------------------------------- 5. 幂等与审计
Say "`n== 5. 幂等、审计与计数器 ==" 'Cyan'
$dupA = Invoke-Api POST "$GatewayBase/api/v1/support/ops/knowledge/revisions/$revA/publish" -Headers $staffHeaders
Check '5 已生效修订再次发布 → 409' ($dupA.status -eq 409) `
    "status=$($dupA.status) error=$($dupA.body.error)"

function Get-Audit([string]$action) {
    $response = Invoke-Api GET "$BizMockBase/api/audit?action=$action&limit=200" -Headers $internalHeaders
    if ($response.status -ne 200) { throw "审计查询 HTTP $($response.status)" }
    @($response.body)
}
$auditPublished = @(Get-Audit 'KNOWLEDGE_REVISION_PUBLISHED' | Where-Object { $_.objectId -eq $revA })
$auditEffective = @(Get-Audit 'KNOWLEDGE_REVISION_EFFECTIVE' | Where-Object { $_.objectId -eq $revA })
$auditFailed = @(Get-Audit 'KNOWLEDGE_REVISION_PUBLISH_FAILED' | Where-Object { $_.objectId -eq $revB })
$auditRetryEffective = @(Get-Audit 'KNOWLEDGE_REVISION_EFFECTIVE' | Where-Object { $_.objectId -eq $revB })
Check '5b PUBLISHED / EFFECTIVE / PUBLISH_FAILED 审计各一条' `
    ($auditPublished.Count -ge 1 -and $auditEffective.Count -ge 1 -and $auditFailed.Count -ge 1) `
    "published=$($auditPublished.Count) effective=$($auditEffective.Count) failed=$($auditFailed.Count)"
if ($auditEffective.Count -gt 0) {
    Check '5c EFFECTIVE 审计 detail 含 targetEpoch / kbEpoch / result' `
        ($auditEffective[0].detail -match "targetEpoch=$targetA" -and $auditEffective[0].detail -match "kbEpoch=$targetA" `
            -and $auditEffective[0].detail -match 'result=EFFECTIVE') `
        $auditEffective[0].detail
}
if ($auditFailed.Count -gt 0) {
    Check '5d FAILED 审计 detail 的 kbEpoch 是失败时现值（不是 target）' `
        ($auditFailed[0].detail -match "targetEpoch=$($epochBeforeB + 1)" `
            -and $auditFailed[0].detail -match "kbEpoch=$epochBeforeB") `
        $auditFailed[0].detail
}
Say "  PUBLISHED 审计：$($auditPublished[0].actor) / $($auditPublished[0].occurredAt)" 'DarkGray'
if ($auditRetryEffective.Count -gt 0) {
    Say "  重试后 EFFECTIVE 审计：$($auditRetryEffective[0].detail)" 'DarkGray'
}

$metricAfter = (Invoke-Api GET "$GatewayBase/actuator/prometheus").text
$metricResults = [ordered]@{}
foreach ($result in @('filed', 'published', 'retried', 'effective')) {
    $before = Metric $metricBefore $result
    $after = Metric $metricAfter $result
    # 计数器在第一次自增前不会出现在 /actuator/prometheus：before 缺失按 0 计。
    if ($null -eq $before) { $before = 0 }
    $delta = if ($null -ne $after) { $after - $before } else { $null }
    $metricResults[$result] = [pscustomobject]@{ before = $before; after = $after; delta = $delta }
    Say ("  计数器 {0}: {1} → {2} (Δ{3})" -f $result, $before, $after, $delta) 'DarkGray'
}
Check '5e 计数器增量符合动作数（filed≥2 / published≥2 / retried≥1 / effective≥2）' `
    ($metricResults.filed.delta -ge 2 -and $metricResults.published.delta -ge 2 `
        -and $metricResults.retried.delta -ge 1 -and $metricResults.effective.delta -ge 2) `
    "filed=$($metricResults.filed.delta) published=$($metricResults.published.delta) retried=$($metricResults.retried.delta) effective=$($metricResults.effective.delta)"

# 前端产物三态文案：直接读网关实际 servings 的 workspace bundle，防止「源码改了、产物没重打」。
$page = Invoke-Api GET "$GatewayBase/workspace/"
$bundleText = ''
if ($page.status -eq 200) {
    $asset = [regex]::Match($page.text, 'assets/(index-[A-Za-z0-9_-]+\.js)').Groups[1].Value
    if ($asset) {
        $bundle = Invoke-Api GET "$GatewayBase/workspace/assets/$asset"
        if ($bundle.status -eq 200) { $bundleText = $bundle.text }
    }
}
if ([string]::IsNullOrEmpty($bundleText)) {
    Skip '5f 前端产物含三态文案' '读不到 /workspace/ 的 JS 产物（可能未构建前端）'
} else {
    $hasPending = $bundleText.Contains('发布中…')
    $hasEffective = $bundleText.Contains('已生效（纪元')
    $hasFailed = $bundleText.Contains('失败，可重试')
    $hasStateAttr = $bundleText.Contains('data-publish-state')
    Check '5f 前端产物含三态文案与 data-publish-state' `
        ($hasPending -and $hasEffective -and $hasFailed -and $hasStateAttr) `
        "pending=$hasPending effective=$hasEffective failed=$hasFailed attr=$hasStateAttr"
}

$elapsed = [math]::Round(((Get-Date) - $started).TotalSeconds, 1)
Check '6 三分钟内完成（AC10）' ($elapsed -le 180) "elapsed=${elapsed}s"

# ---------------------------------------------------------------- 证据落盘
$failed = @($checks | Where-Object { $_.status -eq 'FAIL' })
$summary = [ordered]@{
    ticket = 'B14-SP / ADR 0092'
    generatedAt = (Get-Date).ToString('o')
    tenant = $Tenant
    durationSeconds = $elapsed
    publishDurationsSeconds = [ordered]@{ success = $publishASeconds; failureRetry = $retryBSeconds }
    snapshotCounts = [ordered]@{ esAtTarget = $esTargetCount; qdrantAtTarget = $qdTargetCount }
    revisions = [ordered]@{
        success = [ordered]@{
            id = $revA; clause = $clauseA; targetEpoch = $targetA; kbEpoch = $kbA
            ruleIds = $esIds; esText = $textA
        }
        failureRetry = [ordered]@{
            id = $revB; clause = $clauseB; failedTargetEpoch = $epochBeforeB + 1
            epochAfterFailure = $epochAfterB; retryTargetEpoch = $targetB
            ruleIds = $esB2Ids
        }
    }
    chats = [ordered]@{
        beforePublish = [ordered]@{ status = $preChat.status; citations = $preCitations }
        afterPublish = [ordered]@{ query = $postPublishQuery; status = $ask1.status; citations = @($ask1.body.citations); cacheLayer = $ask1.body.cacheLayer }
        repeatAsk = [ordered]@{ query = $postPublishQuery; status = $ask2.status; citations = @($ask2.body.citations); cacheLayer = $ask2.body.cacheLayer }
        oldPolicyAfterPublish = [ordered]@{ status = $oldAfter.status; citations = @($oldAfter.body.citations) }
    }
    audits = [ordered]@{
        published = $auditPublished; effective = $auditEffective
        failed = $auditFailed; retryEffective = $auditRetryEffective
    }
    metrics = $metricResults
    residualRisks = @(
        '同步完整快照重建时延进入发布请求（历史全量 ingest ~32s），大语料/慢模型可能超时；本次实测见 publishDurationsSeconds。',
        '多实例 KbEpoch 有最多 5 秒陈旧窗口（契约 §9.3），本脚本单实例演示未覆盖。',
        'DEMO 用 ES write block 模拟 ES 故障；真实 ES 宕机的 DNS/连接错误路径由 JVM 用例覆盖，未在本脚本实测。'
    )
    checks = $checks
}
$summary | ConvertTo-Json -Depth 12 | Set-Content (Join-Path $outDir 'summary.json') -Encoding utf8

$md = [System.Collections.Generic.List[string]]::new()
$md.Add("# B14-SP 发布即生效演示 $stamp")
$md.Add('')
$md.Add("- 耗时：${elapsed}s")
$md.Add("- 成功路径修订：$revA（target=$targetA / kbEpoch=$kbA）")
$md.Add("- 失败重试修订：$revB（失败时纪元 $epochAfterB 不变；重试 target=$targetB）")
$md.Add("- 发布前旧政策引用数：$preCitations；发布后旧政策引用数：$oldAfterCitations
- target 纪元快照块数：ES=$esTargetCount / Qdrant=$qdTargetCount
- 完整快照重建耗时：成功路径 ${publishASeconds}s / 失败重试 ${retryBSeconds}s")
$md.Add('')
$md.Add('| 检查 | 结果 | 细节 |')
$md.Add('| --- | --- | --- |')
foreach ($c in $checks) {
    $detail = ($c.detail -replace '\|', '\|')
    $md.Add("| $($c.name) | $($c.status) | $detail |")
}
$md.Add('')
$md.Add('## 残留风险')
foreach ($risk in $summary.residualRisks) { $md.Add("- $risk") }
Set-Content (Join-Path $outDir 'summary.md') -Value ($md -join "`n") -Encoding utf8
Set-Content (Join-Path $outDir 'commands.log') -Value ($transcript -join "`n") -Encoding utf8

$passed = @($checks | Where-Object { $_.status -eq 'PASS' }).Count
$skipped = @($checks | Where-Object { $_.status -eq 'SKIP' }).Count
Say "`n证据：$(Join-Path $outDir 'summary.json')" 'Cyan'
if ($failed.Count -eq 0) {
    Say "ALL PASS：$passed 通过 / $skipped 跳过 / 0 失败，耗时 ${elapsed}s" 'Green'
    exit 0
}
Say "FAILED：$($failed.Count) 项失败 / $passed 通过 / $skipped 跳过，耗时 ${elapsed}s" 'Red'
foreach ($f in $failed) { Say "  - $($f.name)：$($f.detail)" 'Red' }
exit 1
