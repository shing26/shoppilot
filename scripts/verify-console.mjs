// ticket 15 验收：浏览器打开调试台走完演示，并证明页面从不接触 biz-mock 与其内部凭证。
// 用法: $env:NODE_PATH="<repo>\.tools\node_modules"; node scripts/verify-console.mjs
// 用 createRequire 而不是静态 import：ESM 解析不吃 NODE_PATH，而 Playwright 装在 .tools 下，
// 不为一个验收脚本给项目拉一份 package.json。
import { createRequire } from 'node:module';
import { envValue, requireEnv } from './lib-dotenv.mjs';
const { chromium } = createRequire(import.meta.url)('playwright');

const BASE = process.env.SHOPPILOT_CONSOLE_BASE || 'http://127.0.0.1:8082';
// 票 21（ADR 0029）起页面不再预填运维令牌：凭证不该出现在网关下发的静态资源里。
// 本脚本按各 verify-*.ps1 的 $OpsToken 家法自带这个值，代人在输入框里敲一次。
// 15 条断言一字未改，改的只是「谁来提供凭证」这一步前置。
const OPS_TOKEN = requireEnv('SHOPPILOT_OPS_TOKEN',
  '缺少 SHOPPILOT_OPS_TOKEN：请在 .env 里给一个（python scripts/bootstrap_env.py）再跑。');
// 退款面板的读面是 staff-only（B3 / ADR 0063）：调试台要读队列必须先用坐席账号登录
// （2026-10-18 / R9）。口令按工作台与买家端门禁同一家法从环境读、缺则 exit 2——
// 仓库里不放默认口令（ADR 0056）。
const DEMO_PASSWORD = requireEnv('SHOPPILOT_IDENTITY_DEMO_PASSWORD',
  '缺少 SHOPPILOT_IDENTITY_DEMO_PASSWORD：退款面板走坐席账号登录才能读队列，'
    + '演示口令不进仓库（ADR 0056）。请在 .env / 容器档 .env 里给一个再跑。');
// 造一笔待审核退款的确定性回退路径（模型不可用时用）：直连 biz-mock 的工具边界，带内部令牌。
// 不给就退回到「只靠模型造数据」的旧形态——那条路在 3B 抖动或显存被占时会整段红，
// 而这一段门禁要量的是**面板**，不是模型肯不肯发工具调用。
const INTERNAL_TOKEN = envValue('SHOPPILOT_INTERNAL_TOKEN');
const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
};

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });

const seen = [];
const leaked = [];
const consoleErrors = [];
// 负向探针（空输入、超长、错令牌）必然各自吃一发 4xx，浏览器会把「Failed to load resource」
// 记成 console error。那三条安全断言量的是演示路径，不能因为探针自己打的请求而变红；
// 所以探针阶段的噪声单独收一份，只放过明确预期的 400/403，其余（含 5xx、pageerror）照判。
let phase = 'demo';
const probeErrors = [];
const expectedProbe = /Failed to load resource: the server responded with a status of (400|403)/;
page.on('request', (req) => {
  seen.push(req.url());
  if (req.url().includes(':8091')) leaked.push('url:' + req.url());
  const headers = req.headers();
  if (headers['x-internal-token']) leaked.push('header on ' + req.url());
});
page.on('console', (msg) => {
  if (msg.type() !== 'error') return;
  if (phase === 'probe' && expectedProbe.test(msg.text())) return;
  (phase === 'probe' ? probeErrors : consoleErrors).push(msg.text());
});
page.on('pageerror', (err) => (phase === 'probe' ? probeErrors : consoleErrors).push('pageerror:' + err.message));

// 这里原有一个 dialog 处理器（为退款面板的放行二次确认而挂）。round30 把面板改成只读、
// 放行/驳回搬去坐席工作台之后，控制台流程里已经没有任何 confirm 了（页面源码零命中），
// 处理器随之成为死代码——审核动作的二次确认由 verify-workspace.mjs 在那里接着量。
const dumpTimeline = async () => (await page.$$eval('#timeline .ev',
  (els) => els.map((e) => e.textContent.replace(/\s+/g, ' ').trim()))).join('\n    ');

// 卡住时把时间线原样吐出来：没有这份证据，超时只是一句"它没出现"，定位不了是哪一帧没渲染
process.on('unhandledRejection', async (err) => {
  console.log('ABORTED: ' + (err && err.message ? err.message : err));
  try { console.log('TIMELINE:\n    ' + await dumpTimeline()); } catch (e) { console.log('timeline dump failed'); }
  try { await page.screenshot({ path: 'docs/console-fail.png' }); } catch (e) { /* ignore */ }
  await browser.close();
  process.exit(1);
});

// round44 票 190：waitUntil 从 `networkidle` 换成 `load`。原因不是页面变慢了，而是
// `/actuator/health/deps` 在 ES/Qdrant 不可达时会**挂 40 s**（本机实测 40.04 s 后才回 503），
// `networkidle` 要求所有连接静默 500 ms，于是整页永远等不到网络空闲、30 s 超时先炸。
// 等「网络空闲」本来就不是这里的判据——要看的是页面自己启动完没有，所以改成等 `#claims`
// 从「未签发」变成真 claims（boot 时那次 mock-token 签发的结果），有界、可观测。
await page.goto(BASE + '/console.html', { waitUntil: 'load' });
await page.waitForFunction(() => (document.getElementById('claims')?.textContent || '').trim() !== '未签发',
  null, { timeout: 20000 });

// 运维令牌由输入框提供，页面每个请求都带上它，只有 ops 端点会读。必须在点「注入」之前填好。
// fill 触发的是 input（change 要等失焦），页面那边是输入后去抖 400ms 补读数，
// 于是 boot 时因令牌为空而跳过的那次 ops 读数在这里补回来；下面这 600ms 等的就是它。
await page.fill('#opsToken', OPS_TOKEN);
await page.waitForTimeout(600);

// 故障控件现在收在默认折叠的抽屉里。下面几次清缓存/注入/复位都先展开抽屉，
// 操作完再关掉，让问答与工单那几步仍在正常页面上做；判据本身一字未动。
await page.click('#btnFaults');

// 身份区：claims 必须解出来，租户下拉必须来自代理而不是写死
const claims = await page.textContent('#claims');
const parsedClaims = JSON.parse(claims);
// 断言值而不是键名：空 tenantId 签出来的 token 照样"有 tid 字段"，但整条链路会以无租户身份跑
check('identity claims decoded with real tenant', parsedClaims.tid === 'T001' && parsedClaims.cid === 'C001',
  claims.replace(/\s+/g, ' ').slice(0, 90));
const tenantOptions = await page.$$eval('#tenant option', (els) => els.map((e) => e.value));
check('tenant picker populated via proxy', tenantOptions.length >= 3, tenantOptions.join(','));
const tenantLabels = await page.$$eval('#tenant option', (els) => els.map((e) => e.textContent));
check('tenant picker shows shop names from biz-mock', tenantLabels.some((t) => t.includes('星选生活旗舰店')), tenantLabels.join(' | '));

// 票 23（ADR 0026）：这盏灯第一次有能力变红。三态各喂一份 deps 读数去断，不靠运气等一次真故障。
// 另开一个页面打桩：主页面那条「页面无失败请求」的断言不许被 DOWN 时的 503 污染成假红。
const LIGHT_STATES = [
  // want = data-state（灯知道自己是什么），cls = 它据此挂上的 class。两者都要断：
  // 只断 cls 会放过「靠 CSS 蒙对颜色但状态机是坏的」，只断 want 会放过「状态对但没上色」。
  { name: 'deps 三格齐时灯为绿', want: 'ok', cls: 'dot', http: 200,
    body: { status: 'UP', components: { qdrant: { status: 'UP' }, elasticsearch: { status: 'UP' },
      knowledgeBase: { status: 'UP' } } } },
  // 503 是真的：Spring Boot 默认把 DOWN 映射成 503。页面只认 body.status，不拿 HTTP 码当判据。
  { name: '词法侧 DOWN 时灯为红并点名', want: 'bad', cls: 'dot bad', http: 503,
    body: { status: 'DOWN', components: { qdrant: { status: 'UP' }, elasticsearch: { status: 'DOWN' },
      knowledgeBase: { status: 'DOWN' } } } },
  { name: '读不到 deps 读数时灯为灰', want: 'unknown', cls: 'dot unknown', http: 200,
    body: { note: 'not a health payload' } },
];
for (const light of LIGHT_STATES) {
  const probe = await browser.newPage();
  await probe.route('**/actuator/health/deps', (route) => route.fulfill({
    status: light.http, contentType: 'application/json', body: JSON.stringify(light.body),
  }));
  await probe.goto(BASE + '/console.html', { waitUntil: 'load' });
  const state = await probe.waitForFunction(
    () => document.getElementById('health').dataset.state || null, null, { timeout: 20000 })
    .then((handle) => handle.jsonValue()).catch(() => '');
  const cls = await probe.$eval('#health', (el) => el.className).catch(() => '');
  const tip = await probe.$eval('#health', (el) => el.title).catch(() => '');
  check(light.name, state === light.want && cls === light.cls,
    `state="${state}" class="${cls}" title="${tip}"`);
  await probe.close();
}

// 演示一：政策问答走打字机。先清一次答案缓存——上一轮跑测留下的 L1 命中会让"未命中路径"
// 退化成一次性下发，那条断言就变成在测缓存而不是测流式形态。
await page.click('#btnFlush');
await page.waitForTimeout(300);
await page.fill('#q', '生鲜坏了怎么赔');
await page.click('#btnSend');
await page.waitForSelector('.ev.done', { timeout: 90000 });
const frames = await page.$$eval('#timeline .ev', (els) => els.map((e) => e.className.replace('ev ', '')));
const tokenChunks = await page.$$eval('#timeline .ev.token .chip',
  (els) => els.map((e) => e.textContent || '')).catch(() => []);
const chipCount = tokenChunks.length;
const streamedChars = tokenChunks.join('').replace(/\s+/g, '').length;
check('policy answer streams with timeline frames', frames.includes('meta') && frames.includes('done'), frames.join(' > '));
// 帧数本身随 Ollama 合批波动：门禁里实测过 3 帧，空机重跑同一句是 6 帧、8 帧。
// 这条要钉的不变量是"未命中路径分块推出、推出的就是最后那段答案"，
// 而一次性下发（缓存命中那条路径）只会有 1 块——两条判据仍然互斥，没有放宽成永远绿。
check('miss path renders as typewriter (chunked stream covering the answer)',
  chipCount > 1 && streamedChars > 60, `${chipCount} chunks / ${streamedChars} chars`);
const citations = await page.$$eval('#chat .cite', (els) => els.length);
check('citations rendered under the answer', citations >= 1, String(citations));

// 票 48/49（ADR 0044）：done 帧的两个新字段必须出现在**真实 SSE 流**里，不只是 JVM 层的 mock 断言。
// 页面把 done 渲染成一行摘要（引用数 + token），读不到原始载荷，所以这里另起一条流自己读原始帧。
// 判据只钉"确定的东西"：plan 是数组（空或非空都合法，取决于模型这一轮要不要工具）、
// context.ruleIds 非空且与 citations 同源同序（政策问句必然检索到条款，与模型行为无关）。
// 「plan 非空」那一半由 JVM 用例在确定性桩下钉住（GatewayMainPathJvmTest），不在这里赌模型行为。
await checkDoneFrameCarriesPlanAndContext();

// 走查第 2 项：首字到达之前那几秒界面是空的。这里清一次缓存保证是真冷启动，
// 然后在第一个 token 落地之前抓那行进行态，答完之后要求它已经撤掉。
await page.click('#btnFlush');
await page.waitForTimeout(300);
await page.fill('#q', '大促价保怎么算');
await page.click('#btnSend');
const typingText = await page.waitForSelector('#chat .typing', { timeout: 4000 })
  .then(() => page.textContent('#chat .typing'))
  .catch(() => null);
await page.waitForSelector('#timeline .ev.done', { timeout: 90000 }).catch(() => {});
const typingLeft = await page.$$eval('#chat .typing', (els) => els.length);
check('first-token wait shows an in-progress line and takes it away',
  !!typingText && /正在/.test(typingText) && typingLeft === 0,
  `typing="${(typingText || '(never shown)').trim()}" left=${typingLeft}`);

// 演示二：缓存命中路径的推送形态必须不同（一次性下发 = 1 帧）
await page.click('#btnFlush');
await page.click('#btnCloseFaults');
await page.fill('#q', '七天无理由怎么算');
await page.click('#btnSend');
await page.waitForFunction(() => document.querySelectorAll('#timeline .ev.done').length > 0, null, { timeout: 90000 });
await page.waitForTimeout(400);
await page.click('#btnSend');
// round37：入口层情绪分类也是一次真实 LLM 调用，命中路径整体约 1.3s 起。
// 固定 sleep 会把「刚好慢一点」判成功能坏——改成等那条「命中」meta 真出现。
// round44 票 190：等不到**不许让整个脚本崩掉**。原来这里没有 catch，检索降级时
// （ES/Qdrant 不可达 → 没有引用 → 写回资格不成立 → 永远不会命中）整轮在 60 s 后抛
// TimeoutError，后面二十多条断言一条都没跑，读数只剩「崩了」。改成有界等待 + 照常判红：
// 判据仍是「命中且只有 1 帧」，只是把崩溃换成一条可读的 FAIL，后面继续量。
const hitSeen = await page.waitForFunction(
  () => [...document.querySelectorAll('#timeline .ev.meta')].some((e) => e.textContent.includes('命中：一次性下发')),
  null,
  { timeout: 60000 },
).then(() => true).catch(() => false);
await page.waitForTimeout(300);
const hitMeta = await page.$$eval('#timeline .ev.meta', (els) => els.map((e) => e.textContent).pop());
const hitChips = await page.$$eval('#timeline .ev.token .chip', (els) => els.length).catch(() => 0);
check('cache hit renders as one-shot (1 token frame)', hitSeen && hitChips === 1,
  `hit=${hitSeen} meta="${(hitMeta || '').trim()}" chips=${hitChips}`);

// 演示三：故障注入经代理生效，并落一张可查工单
await page.click('#btnFaults');
await page.fill('#failRate', '1');
await page.click('#btnApply');
await page.waitForTimeout(400);
// 运维回执落在自己那条流里（走查第 10 项）：#timeline 只放问答事件，#opslog 放运维动作的回执。
const applied = await page.$$eval('#opslog .ops', (els) => els.map((e) => e.textContent).filter((t) => t.includes('已注入')).pop());
check('fault injection applied through gateway proxy', !!applied, (applied || '').trim());
const opsInStream = await page.$$eval('#timeline .ev', (els) => els.filter((e) => /(^|\s)ops(\s|$)/.test(e.className)).length);
const opsLogged = await page.$$eval('#opslog .ops', (els) => els.length);
check('ops receipts stay out of the answer event stream', opsInStream === 0 && opsLogged >= 1,
  `#timeline ops rows=${opsInStream}, #opslog rows=${opsLogged}`);
// 换新会话再问：3B 模型在带历史的多轮里可能直接沿用上一轮结论而不发 function call，
// 那样降级帧根本不该出现——断言会测到模型的记忆而不是降级链路。
await page.click('#btnNewConv');
await page.fill('#q', '订单 90002 到哪了');
await page.click('#btnSend');
const sawFallback = await page
  .waitForFunction(() => [...document.querySelectorAll('#timeline .ev.fallback')].length > 0, null, { timeout: 90000 })
  .then(() => true)
  .catch(async () => { console.log('  timeline was:\n    ' + await dumpTimeline()); return false; });
const fallbackText = sawFallback
  ? await page.$$eval('#timeline .ev.fallback', (els) => els.pop().textContent)
  : '';
check('injected failure degrades to a queryable ticket', /TOOL_UNAVAILABLE/.test(fallbackText) && /T\d{10}/.test(fallbackText), (fallbackText || '(no fallback frame)').trim());
await page.click('#btnClear');
await page.click('#btnCloseFaults');

// 工单抽屉
await page.click('#btnTickets');
await page.waitForSelector('#tickets .tk', { timeout: 15000 });
const ticketCount = await page.$$eval('#tickets .tk', (els) => els.length);
check('ticket drawer lists tickets via proxy', ticketCount > 0, ticketCount + ' tickets');
const assignBtn = page.locator('#tickets button[data-to="ASSIGNED"]').first();
await assignBtn.click();
await page.waitForTimeout(900);
const badges = await page.$$eval('#tickets .badge', (els) => els.map((e) => e.textContent));
check('ticket status transition works', badges.includes('ASSIGNED'), badges.join(','));

// 走查第 11 项：抽屉盖住 header 时，第二次点「工单队列」会被自己的抽屉拦住（那轮跑器在这里超时崩过）
const scrimUp = await page.$eval('#scrim', (el) => !el.hidden);
check('drawer opens with a scrim over the page', scrimUp, `scrim visible=${scrimUp}`);
const headerHit = await page.evaluate(() => {
  const box = document.getElementById('btnTickets').getBoundingClientRect();
  const top = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
  return top ? (top.id || top.tagName) : 'none';
});
check('open drawer does not intercept the header button under the cursor',
  headerHit === 'btnTickets', 'elementFromPoint=' + headerHit);
await page.keyboard.press('Escape');
await page.waitForTimeout(250);
const escClosed = await page.evaluate(() => ({
  open: document.querySelectorAll('#drawer.open').length,
  scrimHidden: document.getElementById('scrim').hidden,
}));
check('Esc closes the drawer and takes the scrim with it',
  escClosed.open === 0 && escClosed.scrimHidden, JSON.stringify(escClosed));
await page.click('#btnTickets');
await page.waitForTimeout(250);
await page.click('#scrim');
await page.waitForTimeout(250);
const scrimClosed = await page.evaluate(() => ({
  open: document.querySelectorAll('#drawer.open').length,
  scrimHidden: document.getElementById('scrim').hidden,
}));
check('clicking the scrim closes the drawer', scrimClosed.open === 0 && scrimClosed.scrimHidden,
  JSON.stringify(scrimClosed));

// ---- 退款审核面板（票 61 / ADR 0047；读面 staff-only 起于 B3 / ADR 0063）----
// 一道只存在于 curl 里的闸门在演示现场等于不存在，所以这条要造一笔待审核退款再看面板。
// **造数据经网关 SSE 带一个新 token**（不是用页面输入框发的）：页面发的体里没有
// `idempotencyToken`，网关就按「租户|买家|工具|参数」派生一个**确定性** token —— 同一句
// 退款请求在 Redis 里已存过结果，之后每次重发都命中 `IDEMPOTENT_REPLAY`，闸门再也走不到。
// 而 `#btnDemo`（复位演示单）只重置数据库、**不重置 Redis 幂等键**，所以这条残留能跨轮复现。
// 客户端带自己的 token 本来就是 `idempotencyToken` 的正确用法（"同一逻辑请求"由客户端定义），
// 这里正是照它用。① 闸门必须在真实 SSE 流里可见；② 未登录时抽屉给可读原因；③ 坐席登录后
// 面板经代理列出它、且保持**只读**（round30 起审核搬去坐席工作台，这里不再点放行/驳回）。
async function pendingRefundViaChat(orderNo, tries = 3) {
  for (let i = 0; i < tries; i++) {
    const { token } = await (await fetch(BASE + '/auth/mock-token', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tenantId: 'T001', customerId: 'C001' }),
    })).json();
    const stream = await fetch(BASE + '/api/v1/support/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token,
        'X-Conversation-Id': 'conv-refund-panel-' + orderNo + '-' + Date.now() },
      body: JSON.stringify({ query: `订单 ${orderNo} 我要申请退款，商品有质量问题`,
        idempotencyToken: 'panel-' + orderNo + '-' + Date.now() + '-' + i }),
    });
    // 本地 3B 的 function calling 是概率性的：这句有时不发 applyRefund。那是模型抖动，
    // 不是闸门问题，所以给造数据 3 次机会；3 次都拿不到仍是 FAIL（判据没放宽）。
    if (/PENDING_APPROVAL/.test(await stream.text())) return true;
  }
  return false;
}

// 模型不可用（显存被占、3B 抖动）时的确定性造数回退：直连 biz-mock 的工具边界（不是页面——
// 页面接触 8091 的负向探针照常生效）。这一段门禁量的是**面板**，数据怎么来的不该决定它红绿。
async function pendingRefundViaTool(orderNo) {
  if (!INTERNAL_TOKEN) return false;
  try {
    const res = await fetch('http://127.0.0.1:8091/api/tools/applyRefund', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Internal-Token': INTERNAL_TOKEN,
        'X-Tenant-Id': 'T001', 'X-Customer-Id': 'C001',
        'Idempotency-Token': 'panel-tool-' + orderNo + '-' + Date.now() },
      body: JSON.stringify({ orderNo }),
    });
    return res.status === 200 && /PENDING_APPROVAL/.test(await res.text());
  } catch (unreachable) {
    return false;
  }
}

await page.click('#btnFaults');
await page.click('#btnDemo');
await page.waitForTimeout(1200);
await page.click('#btnCloseFaults');
const sawPendingViaChat = await pendingRefundViaChat('90001');
const sawPending = sawPendingViaChat || await pendingRefundViaTool('90001');
check('refund request surfaces PENDING_APPROVAL in the live stream (ticket 61)', sawPendingViaChat,
  sawPendingViaChat ? 'tool_result=PENDING_APPROVAL'
    : (sawPending ? '(SSE 没拿到，回退直连工具边界造数据成功；模型路径这次没绿)'
      : '(no PENDING_APPROVAL frame after 3 tries; 回退路径也没造出来)'));

// ① 未登录：抽屉必须说清为什么要坐席身份，而不是空态或一句看不懂的失败（R9 的回归钉子）
await page.click('#btnRefunds');
await page.waitForSelector('#refundQueue .refund-need-staff', { timeout: 5000 }).catch(() => {});
check('未登录时退款抽屉说清要坐席身份，而不是空态（R9 回归）',
  (await page.locator('#refundQueue').innerText().catch(() => '')).includes('坐席'),
  (await page.locator('#refundQueue').innerText().catch(() => '(读不到抽屉)')).replace(/\s+/g, ' ').slice(0, 100));

// ② 走页面上的坐席登录表单（口令来自环境；静态资源里不预填任何凭证）
await page.fill('#agentUser', 'agent');
await page.fill('#agentPass', DEMO_PASSWORD);
await page.click('#btnAgentLogin');
await page.waitForFunction(() => (document.querySelector('#agentWho')?.textContent || '').includes('当前坐席'),
  null, { timeout: 10000 }).catch(() => {});
check('坐席登录后页面显示当前坐席（令牌只活在内存里，刷新即失效）',
  (await page.locator('#agentWho').innerText().catch(() => '')).includes('当前坐席'),
  await page.locator('#agentWho').innerText().catch(() => '(没有 #agentWho)'));
check('口令用完即清，不留在页面输入框里',
  (await page.inputValue('#agentPass').catch(() => 'x')) === '', '输入框已清空');

// ③ 登录后抽屉自动刷新（页面在登录成功时对已打开的抽屉重拉一次）
await page.waitForSelector('#refundQueue .tk', { timeout: sawPending ? 15000 : 1500 }).catch(() => {});
const pendingBadges = await page.$$eval('#refundQueue .badge', (els) => els.map((e) => e.textContent));
check('refund review drawer lists the pending refund via proxy (ticket 61)',
  pendingBadges.includes('PENDING_REVIEW'), pendingBadges.join(','));
// 黑盒 QA 补的：审核者要判断「这笔钱该不该放」，光有金额拍不了板 —— 面板必须显示退款原因。
const refundRow = await page.$$eval('#refundQueue .tk', (els) => els.map((e) => e.textContent));
check('refund card carries the reason the reviewer needs (black-box QA fix)',
  refundRow.some((t) => t.includes('退款原因')), refundRow.join(' | ').slice(0, 120));
// round30 起面板只读（B3 / ADR 0063）：队列能读、但放行/驳回的按钮一个都不许有，
// 且要明说去哪里审。放行/驳回的端到端路径由 verify-refund-approval.ps1 与工作台门禁量。
const decisionButtons = await page.$$('#refundQueue button[data-decision]');
check('退款面板保持只读：不放行/驳回按钮，并指向坐席工作台',
  decisionButtons.length === 0 && refundRow.some((t) => t.includes('坐席工作台')),
  `${decisionButtons.length} decision buttons; hint=${refundRow.some((t) => t.includes('坐席工作台'))}`);
await page.keyboard.press('Escape');
await page.waitForTimeout(250);

// 次一级那三项各要一格（票 26 第 10 勾）：时间戳是真渲染出来的、买家 id 有长度上限、
// 下发的那份 HTML 末尾不再躺着两根连着的闭合标签。最后一条量的是**服务器下发的那一份**，
// 不是 page.content() 里被解析器修过的那一份——游离标签恰恰会被解析器吃掉，量 DOM 等于自证。
const ticketMeta = await page.$$eval('#tickets .tk .id', (els) => els.map((e) => e.textContent));
const servedHtml = await page.evaluate(() => fetch('/').then((r) => r.text()));
const customerMax = await page.getAttribute('#customer', 'maxlength');
const strayScripts = (servedHtml.match(/<\/script>/g) || []).length;
check('ticket cards carry a real timestamp, identity input is capped, served html closes script once',
  ticketMeta.length > 0 && ticketMeta.every((t) => /\d{2}:\d{2}:\d{2}/.test(t))
    && customerMax === '32' && strayScripts === 1,
  `${ticketMeta.length} cards, maxlength=${customerMax}, /script x${strayScripts}`);

// 走查第 12 项：小字对比度。量的是算出来的比值，不靠人眼看「差不多够深」。
// 清单按那一轮点名的那一族小字来（label / .dim / #mode），再加本票新写的三处（.hint、
// #opslog .cap、.opslog .empty）——同一支 --ink-3 换到浅灰底上会掉到 AA 线下，只量白底等于没量。
// .empty 只在空态存在，跑到这里已被内容替换：临时在 .opslog 里插一个同结构的节点量一次再撤，
// 量的是那段真实级联，不是在脚本里重算一个背景色。
const contrast = await page.evaluate(() => {
  const chan = (v) => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4); };
  const lum = (c) => { const m = c.match(/[\d.]+/g).map(Number); return 0.2126 * chan(m[0]) + 0.7152 * chan(m[1]) + 0.0722 * chan(m[2]); };
  const ratio = (a, b) => { const x = lum(a), y = lum(b); return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05); };
  const opaque = (c) => { const m = c.match(/[\d.]+/g); return !c.startsWith('rgba') || Number(m[3]) > 0; };
  const backOf = (el) => { for (let n = el; n; n = n.parentElement) { const c = getComputedStyle(n).backgroundColor; if (c && opaque(c)) return c; } return 'rgb(255, 255, 255)'; };
  const probe = (sel) => { const el = document.querySelector(sel); if (!el) return null;
    return { sel, r: +ratio(getComputedStyle(el).color, backOf(el)).toFixed(2) }; };
  const host = document.querySelector('.opslog');
  const ghost = document.createElement('div');
  ghost.className = 'empty';
  ghost.textContent = 'contrast-probe';
  host.appendChild(ghost);
  const rows = ['label', '.dim', '#mode', '.ev.status .k', '#opslog .cap', '.hint', '.opslog .empty']
    .map(probe);
  ghost.remove();
  return rows.filter(Boolean);
});
check('secondary text clears WCAG AA (>= 4.5:1)',
  contrast.length >= 6 && contrast.every((c) => c.r >= 4.5), JSON.stringify(contrast));

// 布局稳定性：长事件文本不得把时间线挤变形
const widths = await page.evaluate(() => {
  const pane = document.getElementById('pane-events').getBoundingClientRect().width;
  const widest = Math.max(...[...document.querySelectorAll('#timeline .ev')].map((e) => e.getBoundingClientRect().width));
  return { pane, widest };
});
check('timeline keeps its column width under long events', widths.widest <= widths.pane + 1, JSON.stringify(widths));

// 走查第 7 项：窄屏下事件时间线整块消失（原先 @media 里一句 display:none）
await page.setViewportSize({ width: 900, height: 820 });
await page.waitForTimeout(200);
const narrowPane = await page.evaluate(() => {
  const pane = document.getElementById('pane-events').getBoundingClientRect();
  return { h: Math.round(pane.height), top: Math.round(pane.top),
    rows: document.querySelectorAll('#timeline .ev').length,
    chatBottom: Math.round(document.getElementById('pane-chat').getBoundingClientRect().bottom) };
});
check('narrow viewport keeps the event timeline on screen',
  narrowPane.h > 60 && narrowPane.rows > 0 && narrowPane.top >= narrowPane.chatBottom - 1,
  JSON.stringify(narrowPane));

// 走查第 8 项：390px 下页脚横向溢出（实测要 1264px，可见 390px）
await page.setViewportSize({ width: 390, height: 780 });
await page.waitForTimeout(200);
const overflow = await page.evaluate(() => {
  const f = document.querySelector('footer');
  return { foot: f.scrollWidth, footView: f.clientWidth, doc: document.documentElement.scrollWidth, view: window.innerWidth };
});
check('narrow footer wraps instead of running off the screen',
  overflow.foot <= overflow.footView + 1 && overflow.doc <= overflow.view + 1, JSON.stringify(overflow));
await page.setViewportSize({ width: 1440, height: 900 });
await page.waitForTimeout(200);

// 产品入口（round36 / 票 151）：两个产品页必须能从运维页到达，且产品页不回链这里。
const entries = await page.$$eval('footer a.entry', (els) =>
  els.map((a) => ({ text: a.textContent.trim(), href: a.getAttribute('href') })));
check(
  '两个产品入口可从调试台到达（买家端 / 坐席工作台）',
  entries.some((e) => e.text.includes('买家') && e.href === '/buyer/')
    && entries.some((e) => e.text.includes('坐席') && e.href === '/workspace/'),
  JSON.stringify(entries),
);

// 截图放在换身份那两格**之前**：那两格量的是「换买家把整段对话作废」，跑完 #chat 与 #timeline 是空的，
// 入仓那张 docs/console.png 就会变成一张空台子的照片——它作为「这一轮的调试台长什么样」的证据就没用了。
await page.screenshot({ path: 'docs/console.png', fullPage: false });

// 票 22 那条「换身份清屏」此前只有静态页结构断言兜着（票 22 收尾双轴审查 S4），这里补上浏览器那一半
const bubblesBefore = await page.$$eval('#chat .msg', (els) => els.length);
const convBefore = await page.textContent('#conv');
await page.click('#btnLogin');
await page.waitForTimeout(400);
const bubblesSameId = await page.$$eval('#chat .msg', (els) => els.length);
check('re-issuing the same identity keeps the conversation',
  bubblesBefore > 0 && bubblesSameId === bubblesBefore, `${bubblesBefore} -> ${bubblesSameId}`);
await page.fill('#customer', 'C777');
await page.click('#btnLogin');
await page.waitForTimeout(500);
const afterSwitch = await page.$$eval('#chat .msg', (els) => els.length);
const convAfter = await page.textContent('#conv');
check('switching identity clears the bubbles and rotates the conversation id',
  afterSwitch === 0 && convAfter !== convBefore, `${bubblesBefore} -> ${afterSwitch}, conv rotated=${convAfter !== convBefore}`);

// 这条是安全断言：页面只跟同源网关说话，内部凭证一次都没出现在浏览器侧
check('browser never touches biz-mock :8091 or internal token', leaked.length === 0, leaked.slice(0, 3).join(' | '));
check('no failed or throwing requests in the page', consoleErrors.length === 0, consoleErrors.slice(0, 3).join(' | '));
check('every request went to the gateway origin', seen.every((u) => u.startsWith(BASE)),
  [...new Set(seen.map((u) => new URL(u).origin))].join(', '));

// ---- 负向探针：以下几处是故意打出去的失败，放在那三条安全断言之后，免得污染「页面无失败请求」 ----
phase = 'probe';

// 走查第 3 项：空输入点发送，原先既不加气泡也不出一句话
await page.fill('#q', '   ');
const bubblesEmptyCase = await page.$$eval('#chat .msg', (els) => els.length);
await page.click('#btnSend');
await page.waitForTimeout(300);
const hintText = ((await page.textContent('#hint')) || '').trim();
const bubblesAfterEmpty = await page.$$eval('#chat .msg', (els) => els.length);
check('empty submission says so instead of going silent',
  /先输入/.test(hintText) && bubblesAfterEmpty === bubblesEmptyCase,
  `hint="${hintText}" bubbles ${bubblesEmptyCase} -> ${bubblesAfterEmpty}`);

// 走查第 4 项的前端那一半：票 25 把校验文案放进 message，这里要求它真的显在气泡里
await page.fill('#q', '退'.repeat(600));
await page.click('#btnSend');
const echoed = await page.waitForFunction(() => {
  const rows = document.querySelectorAll('#chat .msg');
  const last = rows.length ? rows[rows.length - 1].textContent : '';
  return /问题太长/.test(last) ? last : false;
}, null, { timeout: 20000 }).then((h) => h.jsonValue()).catch(async () => {
  const rows = await page.$$eval('#chat .msg', (els) => els.map((e) => e.textContent));
  return rows.length ? rows[rows.length - 1] : '(no bubble)';
});
const hintCleared = ((await page.textContent('#hint')) || '').trim();
check('overlong input echoes the backend validation message',
  /问题太长/.test(String(echoed)) && /500/.test(String(echoed)) && hintCleared === '',
  String(echoed).replace(/\s+/g, ' ').slice(0, 90));

// 走查第 9 项：读数格在失败时不许挂着上一次的成功值。两个失败原因各查一次，
// 外加「另一格不受牵连」——分家要的是每格有自己的状态，不是一起变灰。
const gauge = () => page.evaluate(() => ({
  refunds: document.getElementById('refunds').textContent,
  refundsState: document.getElementById('refunds').dataset.state,
  circuit: document.getElementById('circuit').textContent,
  circuitState: document.getElementById('circuit').dataset.state,
}));
const waitForGauge = (src) => page.waitForFunction(
  (pattern) => new RegExp(pattern).test(document.getElementById('refunds').textContent), src,
  { timeout: 8000, polling: 200 }).then(() => true).catch(() => false);

// 一：没有凭证。这不算出错，但也不能显示上一次的成功值
await page.fill('#opsToken', '');
const noTokenOk = await waitForGauge('未填令牌');
const noToken = await gauge();
check('empty ops token marks its own gauge stale instead of keeping the last value',
  noTokenOk && noToken.refundsState === 'stale' && noToken.circuitState === 'live',
  JSON.stringify(noToken));

// 二：凭证错。票 21 拆出的失败原因要能在格子里读到，票 25 之后报文里带着 code
await page.fill('#opsToken', 'definitely-not-the-ops-token');
const mismatchOk = await waitForGauge('token_mismatch');
const wrongToken = await gauge();
check('wrong ops token writes the failure reason into its own gauge',
  mismatchOk && /ops\.token_mismatch/.test(wrongToken.refunds)
    && wrongToken.refundsState === 'stale' && wrongToken.circuitState === 'live',
  JSON.stringify(wrongToken));
// 黑盒 QA 补的正对照：**网络级**失败（后端进程没了、fetch 自己 reject）时，页面不许冻结在初始的 "-"。
// 单开一页做，避免把主页面那条「页面无失败请求」断言污染成假红。
const abortPage = await browser.newPage();
await abortPage.route('**/api/v1/support/ops/**', (route) => route.abort('connectionrefused'));
await abortPage.goto(BASE + '/console.html', { waitUntil: 'load' });
await abortPage.fill('#opsToken', OPS_TOKEN);
await abortPage.waitForTimeout(1200);
const abortGauge = await abortPage.evaluate(() => ({
  circuit: document.getElementById('circuit').textContent,
  state: document.getElementById('circuit').dataset.state,
}));
check('network-level failure marks the gauge stale instead of freezing on "-" (black-box QA fix)',
  abortGauge.state === 'stale' && abortGauge.circuit.includes('读不到'), JSON.stringify(abortGauge));
await abortPage.close();

check('negative probes raise no page error and no unexpected status',
  probeErrors.length === 0, probeErrors.slice(0, 3).join(' | '));

await browser.close();
finish();

async function finish() {
  const failed = results.filter((r) => !r.ok);
  console.log(`\n${results.length - failed.length}/${results.length} console checks passed`);
  if (failed.length) console.log('failed: ' + failed.map((f) => f.name).join(', '));
  process.exit(failed.length ? 1 : 0);
}

/** 票 48/49：直接读原始 SSE 流，断言 done 帧带 plan 数组与 context 组成。 */
async function checkDoneFrameCarriesPlanAndContext() {
  const tokenResponse = await fetch(BASE + '/auth/mock-token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    // 另起一个买家：限流按（租户, 买家）分窗，不跟演示路径抢配额
    body: JSON.stringify({ tenantId: 'T001', customerId: 'C900' }),
  });
  const { token } = await tokenResponse.json();
  const stream = await fetch(BASE + '/api/v1/support/chat/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token },
    body: JSON.stringify({ query: '生鲜签收后多久之内可以申请理赔' }),
  });
  const lines = (await stream.text()).split('\n');
  const at = lines.findIndex((line) => /^event:\s*done\s*$/.test(line));
  const dataLine = at >= 0 ? lines.slice(at + 1).find((line) => /^data:/.test(line)) : null;
  const done = dataLine ? JSON.parse(dataLine.replace(/^data:\s*/, '')) : null;
  const ruleIds = done && done.context && done.context.ruleIds;
  check('done frame carries plan array and context composition (tickets 48/49)',
    !!done && Array.isArray(done.plan) && !!done.context && Array.isArray(ruleIds) && ruleIds.length > 0
      && ruleIds.join() === (done.citations || []).join(),
    done ? `plan=${done.plan.length} ruleIds=${ruleIds.length} citations=${(done.citations || []).length}`
      : 'no done frame in the raw stream');
}
