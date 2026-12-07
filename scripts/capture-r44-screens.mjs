// round44 的视觉证据：三入口 × 桌面宽 / 390px。
//
// 用法: $env:NODE_PATH="<repo>\.tools\node_modules"; node scripts/capture-r44-screens.mjs
//   环境变量：
//     SHOPPILOT_GATEWAY_BASE  默认 http://127.0.0.1:8082
//
// 产物落 `docs/r44-*.png`，由 `docs/EVIDENCE.md` 登记。
// **截图证不了「好不好看」**：它只证「这一刻页面长这样」。结论里必须把
// 「脚本实测的结构」与「所有者主观确认的观感」分开写。
import { createRequire } from 'node:module';
const { chromium } = createRequire(import.meta.url)('playwright');

const BASE = process.env.SHOPPILOT_GATEWAY_BASE || 'http://127.0.0.1:8082';
const OUT = new URL('../docs/', import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1');

const DESKTOP = { width: 1440, height: 900 };
const MOBILE = { width: 390, height: 844 };

const browser = await chromium.launch();
const shots = [];

async function shoot(name, path, { viewport, prepare, fullPage = false }) {
  const page = await browser.newPage({ viewport });
  const errors = [];
  page.on('pageerror', (error) => errors.push(String(error)));
  // `networkidle` 在本机等不到：/actuator/health/deps 在 ES/Qdrant 不可达时挂 40 s
  // （实测 40.04 s 后 503），页面永远不会「网络空闲」。截图要的是**渲染完成**，
  // 用 `load` + 下面那个固定停顿；`prepare` 里各自等自己的元素。
  await page.goto(BASE + path, { waitUntil: 'load' });
  if (prepare) await prepare(page);
  await page.waitForTimeout(350);
  const file = `${OUT}${name}.png`;
  await page.screenshot({ path: file, fullPage });
  shots.push({ name, path, viewport: `${viewport.width}x${viewport.height}`, errors });
  await page.close();
  console.log(`saved ${name}.png  ${viewport.width}x${viewport.height}${errors.length ? '  ⚠ ' + errors.join(' | ') : ''}`);
}

// 登录态的准备动作有三处共用：登录门默认收起口令表单，一键体验按钮是唯一稳定的入口。
const enterBuyer = async (page) => {
  await page.locator('.gate button:has-text("一键体验买家")').click();
  await page.waitForSelector('.buyer-layout', { timeout: 15000 }).catch(() => {});
  await page.waitForTimeout(600);
};

const enterWorkspace = async (page) => {
  await page.locator('.login-card button:has-text("一键体验坐席")').click();
  await page.waitForSelector('.console', { timeout: 15000 }).catch(() => {});
  await page.waitForSelector('.ticket-card', { timeout: 15000 }).catch(() => {});
};

// ① 演示门户（视觉基准）
await shoot('r44-index-desktop', '/', { viewport: DESKTOP });
await shoot('r44-index-mobile', '/', { viewport: MOBILE });

// ② 调试台（本票只改样式）
await shoot('r44-console-desktop', '/console.html', { viewport: DESKTOP });
await shoot('r44-console-mobile', '/console.html', { viewport: MOBILE });

// ③ 买家中心
await shoot('r44-buyer-desktop', '/buyer/?store=T001&guest=0', { viewport: DESKTOP, prepare: enterBuyer });
await shoot('r44-buyer-mobile', '/buyer/?store=T001&guest=0', { viewport: MOBILE, prepare: enterBuyer });

// ④ 坐席工作台：队列（票 189 的深度卡在工作台侧是生命周期与退款决策路径）
await shoot('r44-workspace-queue-desktop', '/workspace/', { viewport: DESKTOP, prepare: enterWorkspace });
await shoot('r44-workspace-queue-mobile', '/workspace/', { viewport: MOBILE, prepare: enterWorkspace });

// ⑤ 知识飞轮（票 190 的新面）
await shoot('r44-kb-desktop', '/workspace/', {
  viewport: DESKTOP,
  fullPage: true,
  prepare: async (page) => {
    await enterWorkspace(page);
    await page.locator('.side-nav button:has-text("知识飞轮")').click();
    await page.waitForSelector('.kb', { timeout: 15000 }).catch(() => {});
    await page.waitForTimeout(800);
  },
});
await shoot('r44-kb-mobile', '/workspace/', {
  viewport: MOBILE,
  fullPage: true,
  prepare: async (page) => {
    await enterWorkspace(page);
    await page.locator('.side-nav button:has-text("知识飞轮")').click();
    await page.waitForSelector('.kb', { timeout: 15000 }).catch(() => {});
    await page.waitForTimeout(800);
  },
});

// ⑥ README 既有三图（round51 门面刷新补齐 shot）：买家 Agent Run / 买家工单详情 390 /
//    坐席渠道会话 390。三张图此前没有生成脚本，README 直接引用；这里按真实页面走位复现。
//
// 买家提问后轨迹由 SSE 的 status / tool_executing / tool_result 帧累积，等回答收流
// （发送键从「停止」变回「发送」）再展开，避免截到半条轨迹。
const askBuyer = async (page, question) => {
  await page.locator('.composer input').fill(question);
  await page.locator('.composer button.primary').click();
  await page.waitForSelector('.composer button.primary', { timeout: 180000 });
  await page.waitForSelector('.msg.assistant .agent-run:not(.server-run) > summary', { timeout: 30000 });
  await page.waitForTimeout(600);
};

await shoot('buyer-agent-run', '/buyer/?store=T001&guest=0', {
  viewport: DESKTOP,
  prepare: async (page) => {
    await enterBuyer(page);
    await page.waitForSelector('.buyer-side .order-list, .buyer-side .empty', { timeout: 15000 }).catch(() => {});
    await askBuyer(page, '订单 90001 到哪了');
    await page.locator('.msg.assistant .agent-run:not(.server-run) > summary').last().click();
    await page.waitForTimeout(500);
  },
});

// 买家工单详情：先让「转人工」落一张真实工单，再从移动端抽屉打开进度。
await shoot('ui-ux03-mobile', '/buyer/?store=T001&guest=0', {
  viewport: MOBILE,
  prepare: async (page) => {
    await enterBuyer(page);
    await askBuyer(page, '转人工，订单 90001 的退款要人工处理');
    await page.locator('.activity-trigger').click();
    await page.locator('.side-tab:has-text("工单")').click();
    await page.waitForSelector('.ticket-card.clickable', { timeout: 30000 });
    await page.locator('.ticket-card.clickable').first().click();
    await page.waitForSelector('.drawer .detail-timeline', { timeout: 15000 });
    await page.waitForTimeout(600);
  },
});

// 坐席渠道会话：会话来自 Redis 收件箱。演示数据可在起栈后注入；没有时用公开
// widget key 走一笔真实入站（channel=web），保证脚本在干净栈上也能产出这张图。
await shoot('workspace-conversations-mobile', '/workspace/', {
  viewport: MOBILE,
  prepare: async (page) => {
    await enterWorkspace(page);
    await page.locator('.side-nav button:has-text("渠道会话")').click();
    if (!(await page.locator('.conversation-card').count())) {
      await page.request.post(BASE + '/api/v1/widget/chat', {
        headers: { 'X-Widget-Key': 'demo-widget-key' },
        data: { visitorId: 'readme-refresh', message: '订单 90001 什么时候发货？' },
      }).catch(() => {});
      await page.locator('.side-nav button:has-text("渠道会话")').click();
    }
    await page.waitForSelector('.conversation-card', { timeout: 15000 });
    await page.locator('.conversation-card').first().click();
    await page.waitForSelector('.conversation-detail-head', { timeout: 15000 });
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.waitForTimeout(400);
  },
});

await browser.close();

const noisy = shots.filter((shot) => shot.errors.length);
console.log(`\n共 ${shots.length} 张，落 ${OUT}`);
if (noisy.length) {
  console.log('有页面异常的截图：');
  for (const shot of noisy) console.log(`  ${shot.name}: ${shot.errors.join(' | ')}`);
  process.exit(1);
}
