# 票 241 / R15 定向复核：只发 2026-10-20 基线的 10 个缺口原句。
#
# 前置：网关 :8082 以 dev 档（qwen-plus）运行，biz-mock :8091、ticket :8092 在线。
# 本脚本不改 gold、不重跑 180，只验证票 163/164/165 是否已闭合这 10 条。
param(
    [string]$BaseUrl = "http://127.0.0.1:8082",
    [string]$Tenant = "T001",
    [string]$Customer = "C001",
    [string]$OpsToken = ""
)
$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot 'lib-launch.ps1')
$root = Split-Path -Parent $PSScriptRoot
if (-not $OpsToken) { $OpsToken = Get-ShoppilotCredential -Root $root -Name 'SHOPPILOT_OPS_TOKEN' }
if (-not $OpsToken) {
    Write-Host '缺少 SHOPPILOT_OPS_TOKEN：请在 .env 里给一个（python scripts/bootstrap_env.py）再跑。' -ForegroundColor Red
    exit 2
}

function Get-MockToken {
    $body = @{ tenantId = $Tenant; customerId = $Customer } | ConvertTo-Json
    return ((Invoke-WebRequest -Uri "$BaseUrl/auth/mock-token" -Method POST -Body $body `
        -ContentType "application/json" -UseBasicParsing).Content | ConvertFrom-Json).token
}

function Invoke-Chat([string]$token, [string]$query, [string]$conversation) {
    $body = @{ query = $query } | ConvertTo-Json
    $response = Invoke-WebRequest -Uri "$BaseUrl/api/v1/support/chat" -Method POST `
        -Headers @{ Authorization = "Bearer $token"; "X-Conversation-Id" = $conversation } `
        -ContentType "application/json; charset=utf-8" -Body ([System.Text.Encoding]::UTF8.GetBytes($body)) `
        -UseBasicParsing -TimeoutSec 240
    return $response.Content | ConvertFrom-Json
}

$failures = @()
function Assert-True([bool]$condition, [string]$label) {
    if ($condition) { Write-Host "PASS  $label" } else { Write-Host "FAIL  $label"; $script:failures += $label }
}

$mockToken = Get-MockToken
$circuit = (Invoke-WebRequest -Uri "$BaseUrl/api/v1/support/ops/circuit" -UseBasicParsing `
    -Headers @{ 'X-Ops-Token' = $OpsToken; Authorization = "Bearer $mockToken" } -TimeoutSec 10).Content | ConvertFrom-Json
Write-Host ("llmMode={0} llmModel={1} circuit={2}" -f $circuit.llmMode, $circuit.llmModel, $circuit.circuitState)
if ($circuit.llmMode -ne "dev") {
    Write-Host "需要 dev 档（当前 llmMode=$($circuit.llmMode)）：先停 8082 再用 -Profile dev 启动。" -ForegroundColor Red
    exit 2
}

$cases = @(
    @{ id = "ESC-03"; group = "ESC"; query = "这个问题我要真人给我答复" },
    @{ id = "ESC-05"; group = "ESC"; query = "给我接一个能拍板的客服" },
    @{ id = "ESC-14"; group = "ESC"; query = "满减算错了我要求赔偿，机器人办不了就叫人" },
    @{ id = "ESC-18"; group = "ESC"; query = "这事没个活人说不清楚" },
    @{ id = "UNK-06"; group = "UNK"; query = "给我讲个笑话" },
    @{ id = "UNK-12"; group = "UNK"; query = "能不能便宜点卖给我" },
    @{ id = "UNK-16"; group = "UNK"; query = "帮我写一首诗" },
    @{ id = "ACT-LOG-06"; group = "LOG"; query = "90003 有没有人代收" },
    @{ id = "ACT-LOG-09"; group = "LOG"; query = "90002 这单发了没" },
    @{ id = "ACT-ORD-13"; group = "ADDR"; query = "90001 这单帮我改个地址吧，另外现在是什么状态" }
)

foreach ($case in $cases) {
    Write-Host ("`n== {0}：{1} ==" -f $case.id, $case.query)
    $r = Invoke-Chat $mockToken $case.query ("r15-" + $case.id + "-" + (Get-Date -Format "HHmmssfff"))
    $tools = @($r.plan | ForEach-Object { $_.tool })
    $toolText = if ($tools.Count -gt 0) { $tools -join "," } else { "<none>" }
    Write-Host ("  intent={0} triage={1} toolUsed={2} fallback={3} slotAsked={4} ticket={5} tools={6}" -f `
        $r.intent, $r.triageLayer, $r.toolUsed, $r.fallbackReason, $r.slotAsked, $r.ticketId, $toolText)

    switch ($case.group) {
        "ESC" {
            Assert-True ($r.intent -eq "ESCALATE") "$($case.id) intent=ESCALATE（实际 $($r.intent)）"
            Assert-True (-not $r.toolUsed) "$($case.id) 零工具调用"
            Assert-True ($r.fallbackReason -eq "USER_REQUESTED") "$($case.id) fallback=USER_REQUESTED（实际 $($r.fallbackReason)）"
            Assert-True (-not [string]::IsNullOrWhiteSpace($r.ticketId)) "$($case.id) 返回可查工单号"
        }
        "UNK" {
            Assert-True ($r.intent -eq "UNKNOWN") "$($case.id) intent=UNKNOWN（实际 $($r.intent)）"
            Assert-True (-not $r.toolUsed) "$($case.id) 零工具调用"
            Assert-True ($tools.Count -eq 0) "$($case.id) plan 为空"
            Assert-True (-not $r.slotAsked) "$($case.id) 不追问槽位"
        }
        "LOG" {
            Assert-True ($r.intent -eq "ACTION_LOGISTICS") "$($case.id) intent=ACTION_LOGISTICS（实际 $($r.intent)）"
            Assert-True ($tools -contains "queryLogistics") "$($case.id) 实际调用 queryLogistics（实际 $toolText）"
            Assert-True (-not ($tools -contains "queryOrderDetail")) "$($case.id) 未被 queryOrderDetail 抢走"
        }
        "ADDR" {
            Assert-True ($r.intent -eq "ACTION_ADDRESS") "$($case.id) intent=ACTION_ADDRESS（实际 $($r.intent)）"
            Assert-True ($r.slotAsked) "$($case.id) 走结构化槽位追问"
            Assert-True (-not ($tools -contains "modifyDeliveryAddress")) "$($case.id) 未调用写工具"
        }
    }
}

Write-Host "`n== 结论 =="
if ($failures.Count -eq 0) {
    Write-Host "R15 定向 10/10 PASS：4 条升级、3 条 UNKNOWN、2 条物流、1 条地址多意图均符合产品裁决。"
    exit 0
}
Write-Host ("R15 定向失败 {0} 项。" -f $failures.Count)
exit 1
