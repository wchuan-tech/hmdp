/**
 * 分页行为回归脚本（Playwright + 本机 Edge）。
 *
 * 用法：node pagination.js <输出子目录名>
 * 产物：tools/e2e/artifacts/<name>/result.json + 截图
 *
 * 覆盖：首页滚动分页、店铺评价、笔记评论（含楼中楼）、我的订单、空态、连点只发一次。
 * 断言是「不重不漏」：用 DOM 里的唯一 id/href 去重后应与页面项数一致。
 */
const { chromium } = require('playwright-core');
const fs = require('fs');
const path = require('path');

const BASE = process.env.E2E_BASE || 'http://127.0.0.1:8089';
const NAME = process.argv[2] || 'run';
const OUT = path.join(__dirname, 'artifacts', NAME);

const SHOP_ID = 10;      // 有 25 条 PAGETEST 评价
const BLOG_ID = 100059;  // 有 51 条评论
const TOKEN = 'e2e-token';

function log(...args) {
  console.log(...args);
}

async function waitCountGrow(page, sel, before, timeout = 8000) {
  await page.waitForFunction(
    ([s, n]) => document.querySelectorAll(s).length > n,
    [sel, before],
    { timeout }
  );
}

async function clickUntilGone(page, btnSel, itemSel, extract) {
  let pages = 0;
  let guard = 0;
  while (guard++ < 30) {
    const btn = await page.$(btnSel);
    if (!btn) break;
    const before = await page.$$eval(itemSel, els => els.length);
    await btn.click();
    try {
      await waitCountGrow(page, itemSel, before);
    } catch (e) {
      // 没有新增：说明到底了，但按钮还在（异常态）——记下来由断言暴露
      pages += 1;
      break;
    }
    pages += 1;
    await page.waitForTimeout(150);
  }
  const values = await page.$$eval(itemSel, (els, fn) => {
    // eslint-disable-next-line no-new-func
    const f = new Function('el', fn);
    return els.map(f);
  }, extract);
  return { pages, values };
}

function uniq(values) {
  return Array.from(new Set(values));
}

(async () => {
  fs.mkdirSync(OUT, { recursive: true });
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  const context = await browser.newContext({ viewport: { width: 430, height: 950 } });
  await context.addInitScript(t => localStorage.setItem('xl_token', t), TOKEN);
  const page = await context.newPage();
  const result = {};

  // ---------------- 1. 首页滚动分页 ----------------
  await page.goto(BASE + '/#/home');
  await page.waitForSelector('#shopList .shop', { timeout: 15000 });
  const home = await clickUntilGone(page, '#moreBtn', '#shopList .shop', 'return el.getAttribute("href");');
  const homeUnix = uniq(home.values);
  result.home = {
    pages: home.pages,
    items: home.values.length,
    unique: homeUnix.length,
    duplicated: home.values.length - homeUnix.length,
    moreButtonGone: !(await page.$('#moreBtn')),
  };
  await page.screenshot({ path: path.join(OUT, '1-home.png'), fullPage: false });

  // ---------------- 2. 店铺评价分页 ----------------
  await page.goto(BASE + '/#/shop/' + SHOP_ID);
  await page.waitForSelector('#shopCommentList .comment', { timeout: 15000 });
  const shopComments = await clickUntilGone(
    page, '#moreShopComments', '#shopCommentList .comment',
    'var b = el.querySelector("[data-shop-like]"); return b ? b.getAttribute("data-shop-like") : el.innerText.slice(0, 40);'
  );
  const shopUniq = uniq(shopComments.values);
  result.shopComments = {
    pages: shopComments.pages,
    items: shopComments.values.length,
    unique: shopUniq.length,
    moreButtonGone: !(await page.$('#moreShopComments')),
  };
  await page.screenshot({ path: path.join(OUT, '2-shop-comments.png'), fullPage: false });

  // ---------------- 3. 笔记评论分页（含楼中楼） ----------------
  await page.goto(BASE + '/#/blog/' + BLOG_ID);
  await page.waitForSelector('#commentList .comment', { timeout: 15000 });
  const blogComments = await clickUntilGone(
    page, '#moreComments', '#commentList .comment', 'return el.innerText.trim();'
  );
  const blogUniq = uniq(blogComments.values);
  result.blogComments = {
    pages: blogComments.pages,
    items: blogComments.values.length,
    unique: blogUniq.length,
    moreButtonGone: !(await page.$('#moreComments')),
  };
  await page.screenshot({ path: path.join(OUT, '3-blog-comments.png'), fullPage: false });

  // ---------------- 4. 我的订单分页 ----------------
  await page.goto(BASE + '/#/orders');
  await page.waitForSelector('#orderList', { timeout: 15000 });
  await page.waitForTimeout(500);
  const orders = await clickUntilGone(
    page, '#moreOrders', '#orderList .comment',
    'var m = el.innerText.match(/订单号\\s*(\\d+)/); return m ? m[1] : el.innerText.slice(0, 40);'
  );
  const orderUniq = uniq(orders.values);
  result.orders = {
    pages: orders.pages,
    items: orders.values.length,
    unique: orderUniq.length,
    moreButtonGone: !(await page.$('#moreOrders')),
  };
  await page.screenshot({ path: path.join(OUT, '4-orders.png'), fullPage: false });

  // ---------------- 5. 空态 ----------------
  await page.goto(BASE + '/#/home');
  await page.waitForSelector('#searchInput', { timeout: 15000 });
  await page.fill('#searchInput', 'zzz-no-such-shop-zzz');
  await page.click('#searchBtn');
  await page.waitForSelector('#shopList .empty', { timeout: 15000 });
  const emptyText = await page.$eval('#shopList .empty', el => el.innerText.trim());
  result.empty = {
    shown: true,
    text: emptyText,
    shopCount: await page.$$eval('#shopList .shop', els => els.length),
  };
  await page.screenshot({ path: path.join(OUT, '5-empty.png'), fullPage: false });

  // ---------------- 6. 连点「加载更多」只发一次请求 ----------------
  let moreRequests = 0;
  page.on('request', req => {
    if (req.url().includes('/api/blog-comments/of/blog/')) moreRequests += 1;
  });
  await page.goto(BASE + '/#/blog/' + BLOG_ID);
  await page.waitForSelector('#moreComments', { timeout: 15000 });
  const beforeReq = moreRequests;
  const btn = await page.$('#moreComments');
  await btn.click({ clickCount: 3, delay: 30 }).catch(() => {});
  await page.waitForTimeout(1200);
  result.doubleClick = { requests: moreRequests - beforeReq };

  await browser.close();
  fs.writeFileSync(path.join(OUT, 'result.json'), JSON.stringify(result, null, 2));
  log(JSON.stringify(result, null, 2));

  // 硬断言：不重不漏
  const failures = [];
  if (result.home.duplicated !== 0) failures.push('首页存在重复店铺');
  if (result.shopComments.items !== result.shopComments.unique) failures.push('店铺评价存在重复项');
  if (result.shopComments.moreButtonGone !== true) failures.push('店铺评价加载更多未消失');
  if (result.blogComments.items !== result.blogComments.unique) failures.push('笔记评论存在重复项');
  if (result.orders.items !== result.orders.unique) failures.push('订单存在重复项');
  if (result.orders.items <= 0) failures.push('订单没有渲染出来');
  if (result.shopComments.items <= 0) failures.push('店铺评价没有渲染出来');
  if (result.empty.shopCount !== 0) failures.push('空态仍渲染了店铺');
  if (result.doubleClick.requests !== 1) failures.push('连点发出了 ' + result.doubleClick.requests + ' 次请求');
  if (failures.length) {
    console.error('FAIL: ' + failures.join('; '));
    process.exit(1);
  }
  console.log('PASS');
})().catch(err => {
  console.error(err);
  process.exit(1);
});
