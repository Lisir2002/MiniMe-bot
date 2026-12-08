const http = require('http');
const { chromium } = require('playwright-core');

const PORT = Number(process.env.PORT || 8790);
const TOKEN = (process.env.BROWSER_TOKEN || '').trim();
const CHROME = process.env.CHROME_BIN || '/usr/bin/chromium';
const MAX_BODY = 2 * 1024 * 1024;
const MAX_TEXT = 32768;

let browser = null;
const profiles = new Map(); // profileId -> { context, pages: Map(tabId, pageState) }
const sessions = new Map(); // sessionId -> { profileId, tabs: Map, activeTabId, seq }

function json(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
  });
  res.end(body);
}

function fail(res, code, message) {
  json(res, 200, { ok: false, errorCode: code, errorMessage: message });
}

function authorized(req, url) {
  if (!TOKEN) return true;
  const header = req.headers['authorization'] || '';
  if (header === `Bearer ${TOKEN}`) return true;
  return url.searchParams.get('token') === TOKEN;
}

async function launch() {
  if (browser) return browser;
  browser = await chromium.launch({
    headless: true,
    executablePath: CHROME,
    args: [
      '--no-sandbox',
      '--disable-dev-shm-usage',
      '--disable-gpu',
      '--disable-background-networking',
      '--disable-features=Translate,MediaRouter',
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-popup-blocking',
      '--window-size=1440,1000',
    ],
  });
  return browser;
}

function pageState(tabId, page) {
  return {
    tabId,
    page,
    logs: [],
    dialog: null,
  };
}

async function profileState(profileId) {
  let state = profiles.get(profileId);
  if (state) return state;
  const b = await launch();
  const context = await b.newContext({
    viewport: { width: 1440, height: 1000 },
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    userAgent: 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 MiniBot/1.0',
  });
  state = { context, pages: new Map(), seq: 0 };
  profiles.set(profileId, state);
  return state;
}

async function attachPage(state, page, tabId) {
  const ps = pageState(tabId, page);
  page.on('console', (msg) => {
    const level = msg.type() === 'warning' ? 'warning' : msg.type();
    ps.logs.push({ level, text: msg.text(), at: Date.now() });
    if (ps.logs.length > 300) ps.logs.splice(0, ps.logs.length - 300);
  });
  page.on('pageerror', (error) => {
    ps.logs.push({ level: 'error', text: String(error), at: Date.now() });
    if (ps.logs.length > 300) ps.logs.splice(0, ps.logs.length - 300);
  });
  page.on('dialog', (dialog) => {
    ps.dialog = dialog;
  });
  page.on('close', () => {
    state.pages.delete(tabId);
  });
  state.pages.set(tabId, ps);
  return ps;
}

async function sessionState(sessionId, profileId) {
  const profile = await profileState(profileId);
  let state = sessions.get(sessionId);
  if (!state) {
    state = { profileId, tabs: new Map(), activeTabId: null };
    sessions.set(sessionId, state);
  }
  if (!state.activeTabId || !profile.pages.has(state.activeTabId)) {
    const page = await profile.context.newPage();
    profile.seq += 1;
    const tabId = `tab-${profile.seq}`;
    const ps = await attachPage(profile, page, tabId);
    state.tabs.set(tabId, ps);
    state.activeTabId = tabId;
  }
  // 同一 profile 下多个会话共享标签页集合，便于会话之间复用已登录状态。
  for (const [tabId, ps] of profile.pages) {
    if (!state.tabs.has(tabId)) state.tabs.set(tabId, ps);
  }
  return { profile, state };
}

function activePage(profile, state, tabId) {
  const id = tabId || state.activeTabId;
  const ps = id ? state.tabs.get(id) || profile.pages.get(id) : null;
  if (!ps) throw new Error(`标签页不存在: ${id || '(none)'}`);
  return ps;
}

function tabIdArg(args) {
  return String(args.tabId || '').trim() || null;
}

function truncate(value) {
  if (value == null) return '';
  const text = typeof value === 'string' ? value : JSON.stringify(value);
  return text.length > MAX_TEXT ? text.slice(0, MAX_TEXT) + '\n...[truncated]' : text;
}

function parseTextSelector(selector) {
  if (!selector) return null;
  if (selector.startsWith('text*=')) return { text: selector.slice(6), exact: false };
  if (selector.startsWith('text=')) return { text: selector.slice(5), exact: true };
  return null;
}

function parseRoleSelector(selector) {
  if (!selector || !selector.startsWith('role=')) return null;
  const rest = selector.slice(5);
  const match = rest.match(/^([a-zA-Z]+)(?:\[name=(?:"([^"]*)"|'([^']*)')\])?$/);
  if (!match) return null;
  return { role: match[1], name: match[2] || match[3] || undefined };
}

function locator(page, selector, timeout = 8000) {
  if (!selector) throw new Error('selector 不能为空');
  if (selector.startsWith('ref=')) {
    return page.locator(`[data-minibot-ref="${selector.slice(4)}"]`).first();
  }
  if (selector.startsWith('xpath=')) {
    return page.locator(`xpath=${selector.slice(6)}`).first();
  }
  const text = parseTextSelector(selector);
  if (text) return page.getByText(text.text, { exact: text.exact }).first();
  const role = parseRoleSelector(selector);
  if (role) return page.getByRole(role.role, { name: role.name }).first();
  return page.locator(selector).first();
}

function normalizeUrl(raw) {
  const input = String(raw || '').trim();
  if (!input) throw new Error('url 不能为空');
  if (/^https?:\/\//i.test(input)) return { url: input, search: false };
  if (/^(localhost|127\.0\.0\.1|\[::1\])(?::\d+)?(\/.*)?$/i.test(input)) {
    return { url: `http://${input}`, search: false };
  }
  if (/^[\w.-]+\.[a-z]{2,}(?::\d+)?(\/.*)?$/i.test(input)) {
    return { url: `https://${input}`, search: false };
  }
  return {
    url: `https://www.bing.com/search?q=${encodeURIComponent(input)}`,
    search: true,
  };
}

async function navigate(page, args) {
  const target = normalizeUrl(args.url);
  let lastError = null;
  const candidates = target.search
    ? [target.url]
    : target.url.startsWith('https://')
      ? [target.url, target.url.replace(/^https:/, 'http:')]
      : [target.url];
  for (const url of candidates) {
    try {
      await page.goto(url, { waitUntil: 'domcontentloaded', timeout: Number(args.timeout) || 30000 });
      return { url: page.url(), title: await page.title(), searched: target.search };
    } catch (error) {
      lastError = error;
    }
  }
  if (!target.search) {
    // 域名解析失败时退到搜索，避免 agent 在一个打不开的地址上反复重试。
    const searchUrl = `https://www.bing.com/search?q=${encodeURIComponent(String(args.url || ''))}`;
    await page.goto(searchUrl, { waitUntil: 'domcontentloaded', timeout: 30000 }).catch(() => {});
    return { url: page.url(), title: await page.title(), searched: true, warning: String(lastError || '') };
  }
  throw lastError || new Error('导航失败');
}

async function backbone(page, maxDepth) {
  return page.evaluate((limit) => {
    const roleOf = (el) => {
      const explicit = el.getAttribute('role');
      if (explicit) return explicit;
      const tag = el.tagName.toLowerCase();
      if (tag === 'a') return 'link';
      if (tag === 'button') return 'button';
      if (tag === 'input') {
        const type = (el.getAttribute('type') || 'text').toLowerCase();
        if (type === 'checkbox') return 'checkbox';
        if (type === 'radio') return 'radio';
        return 'textbox';
      }
      if (tag === 'textarea') return 'textbox';
      if (tag === 'select') return 'combobox';
      return tag;
    };
    const nameOf = (el) => (
      el.getAttribute('aria-label') ||
      el.getAttribute('placeholder') ||
      el.getAttribute('title') ||
      (el.innerText || '').trim() ||
      el.getAttribute('value') ||
      ''
    ).replace(/\s+/g, ' ').slice(0, 120);
    const depthOf = (el) => {
      let depth = 0;
      let node = el;
      while (node && node.parentElement && depth <= 40) {
        depth += 1;
        node = node.parentElement;
      }
      return depth;
    };
    const nodes = [];
    let seq = 0;
    const all = document.querySelectorAll('a,button,input,textarea,select,[role],[contenteditable="true"]');
    for (const el of all) {
      if (depthOf(el) > (limit || 15)) continue;
      if (!(el.offsetWidth || el.offsetHeight || el.getClientRects().length)) continue;
      seq += 1;
      const ref = `e${seq}`;
      el.setAttribute('data-minibot-ref', ref);
      nodes.push({
        role: roleOf(el),
        name: nameOf(el),
        ref,
        tag: el.tagName.toLowerCase(),
      });
      if (nodes.length >= 300) break;
    }
    return { nodes, url: location.href, title: document.title };
  }, maxDepth || 15);
}

async function waitCondition(page, args) {
  const condition = String(args.condition || '').trim();
  const timeout = Number(args.timeout) || 10000;
  if (condition.startsWith('selector=')) {
    await page.locator(condition.slice(9)).first().waitFor({ state: 'visible', timeout });
    return { waited: true, condition };
  }
  if (condition.startsWith('text*=')) {
    const text = condition.slice(6);
    await page.waitForFunction((value) => (document.body?.innerText || '').includes(value), text, { timeout });
    return { waited: true, condition };
  }
  if (condition.startsWith('text=')) {
    const text = condition.slice(5);
    await page.waitForFunction((value) => (document.body?.innerText || '').includes(value), text, { timeout });
    return { waited: true, condition };
  }
  if (condition === 'domStable' || condition === '') {
    await page.waitForFunction(() => {
      const now = (document.body?.innerText || '').length;
      window.__minibotLastLen = window.__minibotLastLen || now;
      window.__minibotStableAt = window.__minibotStableAt || Date.now();
      if (window.__minibotLastLen !== now) {
        window.__minibotLastLen = now;
        window.__minibotStableAt = Date.now();
      }
      return Date.now() - window.__minibotStableAt >= 800;
    }, null, { timeout });
    return { waited: true, condition: 'domStable' };
  }
  throw new Error(`不支持的等待条件: ${condition}`);
}

async function handleAction(profile, session, args) {
  const action = String(args.action || '').trim();
  const tabId = tabIdArg(args);
  const ps = activePage(profile, session, tabId);
  const page = ps.page;

  if (action === 'navigate') {
    return { result: await navigate(page, args), tabId: ps.tabId };
  }
  if (action === 'newTab') {
    const p = await profile.context.newPage();
    profile.seq += 1;
    const id = `tab-${profile.seq}`;
    const state = await attachPage(profile, p, id);
    session.tabs.set(id, state);
    session.activeTabId = id;
    if (args.url) await navigate(p, args);
    return { result: { tabId: id, url: p.url(), title: await p.title() }, tabId: id };
  }
  if (action === 'closeTab') {
    const targetId = tabId || session.activeTabId;
    const target = session.tabs.get(targetId);
    if (!target) throw new Error(`标签页不存在: ${targetId}`);
    await target.page.close().catch(() => {});
    session.tabs.delete(targetId);
    profile.pages.delete(targetId);
    const next = [...session.tabs.keys()][0] || null;
    session.activeTabId = next;
    return { result: { closed: targetId, activeTabId: next }, tabId: next };
  }
  if (action === 'selectTab') {
    if (!tabId || !session.tabs.has(tabId)) throw new Error(`标签页不存在: ${tabId}`);
    session.activeTabId = tabId;
    await session.tabs.get(tabId).page.bringToFront().catch(() => {});
    return { result: { activeTabId: tabId }, tabId };
  }
  if (action === 'listTabs') {
    const tabs = [];
    for (const [id, state] of session.tabs) {
      tabs.push({ tabId: id, url: state.page.url(), title: await state.page.title().catch(() => ''), active: id === session.activeTabId });
    }
    return { result: { tabs }, tabId: session.activeTabId };
  }

  if (action === 'evaluate') {
    const script = String(args.script || '');
    if (!script) throw new Error('script 不能为空');
    const value = await page.evaluate(script);
    return { result: { value: truncate(value), url: page.url() }, tabId: ps.tabId };
  }
  if (action === 'click') {
    const target = locator(page, args.selector);
    await target.click({ timeout: 8000 });
    return { result: { clicked: String(args.selector || ''), url: page.url() }, tabId: ps.tabId };
  }
  if (action === 'fill') {
    const target = locator(page, args.selector);
    await target.fill(String(args.value ?? ''), { timeout: 8000 });
    return { result: { filled: String(args.selector || ''), valueLength: String(args.value ?? '').length }, tabId: ps.tabId };
  }
  if (action === 'select') {
    const target = locator(page, args.selector);
    await target.selectOption(String(args.value ?? ''), { timeout: 8000 });
    return { result: { selected: String(args.selector || ''), value: String(args.value ?? '') }, tabId: ps.tabId };
  }
  if (action === 'hover') {
    const target = locator(page, args.selector);
    await target.hover({ timeout: 8000 });
    return { result: { hovered: String(args.selector || '') }, tabId: ps.tabId };
  }
  if (action === 'press') {
    const raw = String(args.key || 'Enter');
    const key = raw === '空格' ? 'Space' : raw;
    await page.keyboard.press(key);
    return { result: { key }, tabId: ps.tabId };
  }
  if (action === 'getText') {
    const text = args.selector ? await locator(page, args.selector).innerText({ timeout: 8000 }) : await page.locator('body').innerText();
    return { result: { text: truncate(text), url: page.url() }, tabId: ps.tabId };
  }
  if (action === 'getHtml') {
    const html = args.selector ? await locator(page, args.selector).evaluate((el) => el.outerHTML) : await page.content();
    return { result: { html: truncate(html), url: page.url() }, tabId: ps.tabId };
  }
  if (action === 'getBackbone') {
    return { result: await backbone(page, args.maxDepth), tabId: ps.tabId };
  }
  if (action === 'screenshot') {
    const buffer = await page.screenshot({ type: 'png', fullPage: false });
    return {
      result: { url: page.url(), title: await page.title(), width: 1440, height: 1000 },
      tabId: ps.tabId,
      image: { mimeType: 'image/png', base64: Buffer.from(buffer).toString('base64') },
    };
  }
  if (action === 'console') {
    const level = String(args.level || '').toLowerCase();
    const logs = ps.logs.filter((item) => !level || item.level === level);
    if (args.clear === true) ps.logs.length = 0;
    return { result: { logs: logs.slice(-200) }, tabId: ps.tabId };
  }
  if (action === 'wait') {
    return { result: await waitCondition(page, args), tabId: ps.tabId };
  }
  if (action === 'scroll') {
    if (args.selector) {
      await locator(page, args.selector).scrollIntoViewIfNeeded({ timeout: 8000 });
    } else {
      await page.mouse.wheel(0, 600);
    }
    return { result: { scrolled: String(args.selector || 'page') }, tabId: ps.tabId };
  }
  if (action === 'dialog') {
    const dialog = ps.dialog;
    if (!dialog) throw new Error('当前没有待处理的对话框');
    const accept = args.accept === false ? false : true;
    if (accept) await dialog.accept(String(args.text ?? '')); else await dialog.dismiss();
    ps.dialog = null;
    return { result: { accepted: accept }, tabId: ps.tabId };
  }
  if (action === 'back') {
    await page.goBack({ waitUntil: 'domcontentloaded', timeout: 20000 });
    return { result: { url: page.url(), title: await page.title() }, tabId: ps.tabId };
  }
  if (action === 'forward') {
    await page.goForward({ waitUntil: 'domcontentloaded', timeout: 20000 });
    return { result: { url: page.url(), title: await page.title() }, tabId: ps.tabId };
  }
  if (action === 'reload') {
    await page.reload({ waitUntil: 'domcontentloaded', timeout: 20000 });
    return { result: { url: page.url(), title: await page.title() }, tabId: ps.tabId };
  }
  throw new Error(`不支持的浏览器动作: ${action}`);
}

async function readBody(req) {
  return new Promise((resolve, reject) => {
    let body = '';
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY) {
        reject(new Error('请求体过大'));
        req.destroy();
        return;
      }
      body += chunk;
    });
    req.on('end', () => resolve(body));
    req.on('error', reject);
  });
}

async function handleActionRequest(req, res) {
  let payload;
  try {
    payload = JSON.parse(await readBody(req));
  } catch (error) {
    return json(res, 400, { ok: false, errorCode: 'invalid_json', errorMessage: String(error.message || error) });
  }
  const profileId = String(payload.profileId || '').trim();
  const sessionId = String(payload.sessionId || '').trim();
  const args = payload.arguments && typeof payload.arguments === 'object' ? payload.arguments : {};
  args.action = payload.action || args.action;
  if (!profileId || !sessionId) return fail(res, 'invalid_arguments', 'profileId 和 sessionId 必填');
  if (!args.action) return fail(res, 'invalid_arguments', 'action 必填');
  try {
    const { profile, state } = await sessionState(sessionId, profileId);
    const out = await handleAction(profile, state, args);
    const response = { ok: true, tabId: out.tabId || state.activeTabId, data: out.result || {} };
    if (out.image) response.image = out.image;
    json(res, 200, response);
  } catch (error) {
    fail(res, 'browser_action_failed', String(error && error.message ? error.message : error));
  }
}

async function previewPage(sessionId) {
  const state = sessions.get(sessionId);
  if (!state) throw new Error('会话还没有打开浏览器');
  const profile = profiles.get(state.profileId);
  if (!profile) throw new Error('profile 不存在');
  const ps = activePage(profile, state, state.activeTabId);
  return ps.page;
}

async function handle(req, res) {
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);
  if (url.pathname === '/health') {
    return json(res, 200, { ok: true, browser: browser != null, sessions: sessions.size });
  }
  if (!authorized(req, url)) {
    return json(res, 401, { ok: false, errorCode: 'unauthorized', errorMessage: '浏览器服务需要鉴权' });
  }
  if (req.method === 'POST' && url.pathname === '/action') {
    return handleActionRequest(req, res);
  }
  if (req.method === 'GET' && url.pathname === '/preview') {
    const sessionId = url.searchParams.get('sessionId') || '';
    try {
      const page = await previewPage(sessionId);
      const buffer = await page.screenshot({ type: 'png', fullPage: false });
      res.writeHead(200, { 'content-type': 'image/png', 'cache-control': 'no-store' });
      return res.end(buffer);
    } catch (error) {
      return json(res, 404, { ok: false, errorCode: 'preview_unavailable', errorMessage: String(error.message || error) });
    }
  }
  if (req.method === 'GET' && url.pathname === '/view') {
    const sessionId = url.searchParams.get('sessionId') || '';
    const token = TOKEN ? `&token=${encodeURIComponent(TOKEN)}` : '';
    const html = `<!doctype html><html><head><meta charset="utf-8"><title>MiniMe 云端浏览器</title>
<style>body{margin:0;background:#111;color:#ddd;font:14px system-ui}header{padding:10px 14px;background:#1d1f23;display:flex;gap:16px;align-items:center}img{display:block;width:100%;max-width:1440px;margin:0 auto}small{color:#888}</style></head>
<body><header><b>云端浏览器</b><small>会话 ${sessionId || '(未指定)'}</small><small>画面每 1.5 秒刷新</small></header>
<img id="screen" src="/preview?sessionId=${encodeURIComponent(sessionId)}${token}" onerror="this.style.opacity=.3">
<script>setInterval(()=>{const i=document.getElementById('screen');i.src='/preview?sessionId=${encodeURIComponent(sessionId)}${token}&t='+Date.now();i.style.opacity=1},1500)</script>
</body></html>`;
    res.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' });
    return res.end(html);
  }
  json(res, 404, { ok: false, errorCode: 'not_found', errorMessage: 'not found' });
}

async function shutdown() {
  await Promise.all([...profiles.values()].map((p) => p.context.close().catch(() => {})));
  if (browser) await browser.close().catch(() => {});
  process.exit(0);
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);

http.createServer((req, res) => {
  handle(req, res).catch((error) => {
    json(res, 500, { ok: false, errorCode: 'internal_error', errorMessage: String(error && error.message ? error.message : error) });
  });
}).listen(PORT, '0.0.0.0', () => {
  console.log(`minibot browser sidecar listening on ${PORT}`);
});
