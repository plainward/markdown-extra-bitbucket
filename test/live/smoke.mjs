// Live smoke test against a running Bitbucket seeded by setup.sh.
// Usage: BB_URL=http://localhost:7990 [BROWSER=chromium|firefox|webkit] [BROWSER_PATH=...] node smoke.mjs
import pw from 'playwright';
const NAME = process.env.BROWSER || 'chromium';
import { mkdirSync, readFileSync } from 'node:fs';

const BB = process.env.BB_URL || 'http://localhost:7990';
const OUT = process.env.OUT_DIR || 'live-results';
mkdirSync(OUT, { recursive: true });

const results = [];
async function check(name, fn) {
  try {
    await fn();
    results.push({ name, ok: true });
    console.log(`PASS  ${name}`);
  } catch (e) {
    results.push({ name, ok: false, error: e.message });
    console.log(`FAIL  ${name}\n      ${e.message}`);
  }
}
function assert(cond, msg) {
  if (!cond) throw new Error(msg);
}

const basic = (u, p) => ({ Authorization: 'Basic ' + Buffer.from(`${u}:${p}`).toString('base64') });
const ADMIN = basic('admin', 'admin');
const ALICE = basic('alice', 'alice');

async function http(path, { method = 'GET', headers = {}, body } = {}) {
  const res = await fetch(BB + path, {
    method,
    redirect: 'manual',
    headers: { 'X-Atlassian-Token': 'no-check', ...headers },
    body,
  });
  return { status: res.status, location: res.headers.get('location') || '', text: await res.text() };
}
const json = (h) => ({ ...h, 'Content-Type': 'application/json', Accept: 'application/json' });

// ---------- HTTP / permission checks ----------

await check('admin servlet: anonymous is redirected to login', async () => {
  const r = await http('/plugins/servlet/markdownx/admin');
  assert(r.status === 302 || r.status === 303, `expected redirect, got ${r.status}`);
  assert(/login/i.test(r.location), `redirect target is not login: ${r.location}`);
});

await check('admin servlet: non-admin gets 403', async () => {
  const r = await http('/plugins/servlet/markdownx/admin', { headers: ALICE });
  assert(r.status === 403, `expected 403, got ${r.status}`);
});

await check('admin servlet: sysadmin gets the page', async () => {
  const r = await http('/plugins/servlet/markdownx/admin', { headers: ADMIN });
  assert(r.status === 200, `expected 200, got ${r.status}`);
  assert(r.text.includes('MarkdownX Settings'), 'page body missing');
});

await check('settings REST: non-admin cannot save', async () => {
  const r = await http('/rest/markdownx/1.0/settings', {
    method: 'PUT', headers: json(ALICE), body: JSON.stringify({ mermaidTheme: 'dark' }),
  });
  assert(r.status === 403, `expected 403, got ${r.status}`);
});

await check('settings REST: admin can save and read back', async () => {
  const put = await http('/rest/markdownx/1.0/settings', {
    method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ mermaidTheme: 'forest' }),
  });
  assert(put.status === 200, `PUT expected 200, got ${put.status}: ${put.text}`);
  const get = await http('/rest/markdownx/1.0/settings', { headers: json(ALICE) });
  assert(get.status === 200, `GET expected 200, got ${get.status}`);
  assert(JSON.parse(get.text).mermaidTheme === 'forest', `theme not saved: ${get.text}`);
  await http('/rest/markdownx/1.0/settings', {
    method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ mermaidTheme: 'default' }),
  });
});

await check('PlantUML REST: anonymous is rejected', async () => {
  const r = await http('/rest/markdownx/1.0/plantuml/render', {
    method: 'POST', headers: json({}), body: JSON.stringify({ source: 'A -> B' }),
  });
  assert(r.status === 401 || r.status === 403, `expected 401/403, got ${r.status}`);
});

await check('PlantUML REST: renders SVG, rejects empty and oversized input', async () => {
  const ok = await http('/rest/markdownx/1.0/plantuml/render', {
    method: 'POST', headers: json(ALICE), body: JSON.stringify({ source: 'Alice -> Bob : hi' }),
  });
  assert(ok.status === 200 && JSON.parse(ok.text).svg.includes('<svg'), `render failed: ${ok.status} ${ok.text.slice(0, 300)}`);
  const empty = await http('/rest/markdownx/1.0/plantuml/render', {
    method: 'POST', headers: json(ALICE), body: JSON.stringify({ source: '' }),
  });
  assert(empty.status === 400, `empty: expected 400, got ${empty.status}`);
  const big = await http('/rest/markdownx/1.0/plantuml/render', {
    method: 'POST', headers: json(ALICE), body: JSON.stringify({ source: 'A -> B\n'.repeat(10_000) }),
  });
  assert(big.status === 400, `oversized: expected 400, got ${big.status}`);
});

await check('PlantUML REST: sandbox blocks local file include', async () => {
  const r = await http('/rest/markdownx/1.0/plantuml/render', {
    method: 'POST', headers: json(ALICE), body: JSON.stringify({ source: '!include /etc/passwd\nA -> B' }),
  });
  assert(!r.text.includes('root:'), 'contents of /etc/passwd leaked into the response');
});

const RENDER = '/rest/markdownx/1.0/plantuml/render';
const SETTINGS = '/rest/markdownx/1.0/settings';

await check('settings REST: anonymous can read, but not save', async () => {
  const get = await http(SETTINGS, { headers: { Accept: 'application/json' } });
  assert(get.status === 200, `GET expected 200, got ${get.status}: ${get.text.slice(0, 200)}`);
  const keys = Object.keys(JSON.parse(get.text)).sort().join();
  assert(keys === 'mathEnabled,mermaidEnabled,mermaidTheme,plantumlEnabled,plantumlSecondsPerUser', `unexpected fields: ${keys}`);
  const put = await http(SETTINGS, { method: 'PUT', headers: json({}), body: JSON.stringify({ mathEnabled: false }) });
  assert(put.status === 401 || put.status === 403, `PUT expected 401/403, got ${put.status}`);
});

await check('PlantUML REST: refuses to render when PlantUML is turned off', async () => {
  const set = (on) => http(SETTINGS, { method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ plantumlEnabled: on }) });
  const render = () => http(RENDER, { method: 'POST', headers: json(ALICE), body: JSON.stringify({ source: 'A -> B' }) });
  try {
    assert((await set(false)).status === 200, 'cannot turn PlantUML off');
    const off = await render();
    assert(off.status === 403, `expected 403, got ${off.status}`);
  } finally {
    await set(true);
  }
  assert((await render()).status === 200, 'does not render after it was turned on again');
});

await check('REST: a 400000-byte JSON body reaches the renderer', async () => {
  const payload = JSON.stringify({ source: 'Alice -> Bob : BodyLimit' });
  const body = payload.padEnd(400_000, ' ');
  assert(Buffer.byteLength(body) === 400_000, 'wrong fixture length');
  const response = await http(RENDER, { method: 'POST', headers: json(ALICE), body });
  assert(response.status === 200 && JSON.parse(response.text).svg.includes('BodyLimit'),
    'expected a diagram at the limit, got ' + response.status);
});

await check('REST: a large body is refused before it is parsed', async () => {
  const body = JSON.stringify({ source: 'A', filler: 'x'.repeat(2_000_000) });
  const known = await http(RENDER, { method: 'POST', headers: json(ALICE), body });
  assert(known.status === 413, `expected 413, got ${known.status}`);
  const chunked = await fetch(BB + RENDER, {
    method: 'POST', duplex: 'half', headers: { 'X-Atlassian-Token': 'no-check', ...json(ALICE) },
    body: new ReadableStream({ start(c) { c.enqueue(new TextEncoder().encode(body)); c.close(); } }),
  }).then((r) => r.status, () => 'connection closed');
  assert(chunked === 411, `a body without Content-Length: expected 411, got ${chunked}`);
});

await check('another site cannot change the settings', async () => {
  const evil = { Origin: 'http://evil.example', Referer: 'http://evil.example/' };
  // PUT with JSON is never sent across sites without this preflight.
  const preflight = await fetch(BB + SETTINGS, { method: 'OPTIONS', headers: {
    ...evil, 'Access-Control-Request-Method': 'PUT', 'Access-Control-Request-Headers': 'content-type',
  } });
  assert(!preflight.headers.get('access-control-allow-origin'), `preflight allows ${preflight.headers.get('access-control-allow-origin')}`);
  // What a plain HTML form can send
  for (const [path, type] of [[SETTINGS, 'text/plain'], [SETTINGS + '?_method=PUT', 'application/x-www-form-urlencoded']]) {
    const r = await fetch(BB + path, { method: 'POST', redirect: 'manual', headers: { ...evil, ...ADMIN, 'Content-Type': type }, body: '{"mathEnabled":false}' });
    assert(r.status >= 400, `POST ${type} answered ${r.status}`);
  }
  const now = JSON.parse((await http(SETTINGS, { headers: json(ADMIN) })).text);
  assert(now.mathEnabled === true, 'the settings were changed');
});

await check('one user cannot occupy the PlantUML renderer', async () => {
  const slow = `@startuml\n${'A -> B : text\n'.repeat(3400)}@enduml`;
  const post = (who, source) => http(RENDER, { method: 'POST', headers: json(who), body: JSON.stringify({ source }) });
  const flood = Array.from({ length: 16 }, () => post(ALICE, slow));
  await new Promise((r) => setTimeout(r, 300));
  const other = await post(ADMIN, 'A -> B');
  const codes = (await Promise.all(flood)).map((r) => r.status);
  assert(other.status === 200, `another user got ${other.status}`);
  assert(codes.includes(503), `nothing was refused: ${codes}`);
});

await check('one user cannot ask for the same finished picture without a limit', async () => {
  const source = `@startuml\n${Array.from({ length: 150 }, (_, i) => `A${i % 12} -> B${i % 9} : message ${i}`).join('\n')}\n@enduml`;
  const post = (who) => http(RENDER, { method: 'POST', headers: json(who), body: JSON.stringify({ source }) });
  const first = await post(ALICE);
  assert(first.status === 200, `first: ${first.status}`);
  let codes = [];
  for (let i = 0; i < 5 && !codes.includes(503); i++) {
    const flood = Array.from({ length: 80 }, () => post(ALICE));
    const other = await post(ADMIN);
    codes = (await Promise.all(flood)).map((r) => r.status);
    assert(other.status === 200, `another user got ${other.status}`);
  }
  assert(codes.includes(200) && codes.includes(503) && codes.every((c) => c === 200 || c === 503), `answers: ${[...new Set(codes)]}`);
  const after = await post(ALICE);
  assert(after.status === 200, `afterwards: ${after.status}`);
});

await check('the drawing time of one user is limited, and only the administrator sets the limit', async () => {
  const save = (who, value) => http(SETTINGS, { method: 'PUT', headers: json(who), body: JSON.stringify({ plantumlSecondsPerUser: value }) });
  const post = (who, source) => http(RENDER, { method: 'POST', headers: json(who), body: JSON.stringify({ source }) });
  const small = 'A -> B : drawn before the limit';
  assert((await post(ALICE, small)).status === 200, 'the first diagram was not drawn');
  assert((await save(ALICE, 600)).status === 403, 'a user changed the limit');
  assert((await save(ADMIN, 5)).status === 400, 'a wrong limit was saved');
  assert((await save(ADMIN, 10)).status === 200, 'the limit was not saved');
  try {
    // Ends after ten seconds, so it uses up the time at once.
    const slow = await post(ALICE, `!function $f($n)\n!if $n < 2\n!return 1\n!endif\n!return $f($n - 1) + $f($n - 2)\n!endfunction\nA -> B : $f(40) ${Date.now()}`);
    // 429: the previous browser has used up the time on the same server less than five minutes ago.
    assert(slow.status === 400 || (slow.status === 429 && /drawing time/.test(slow.text)), `the endless diagram: ${slow.status} ${slow.text.slice(0, 200)}`);
    const next = await post(ALICE, `A -> B : ${Date.now()}`);
    assert(next.status === 429 && /drawing time/.test(next.text), `after the limit: ${next.status} ${next.text.slice(0, 200)}`);
    assert((await post(ALICE, small)).status === 200, 'a picture from the cache was refused');
    assert((await post(ADMIN, `A -> B : admin ${Date.now()}`)).status === 200, 'another user was refused');
  } finally {
    await save(ADMIN, 600);  // for the next browser on the same server
  }
});

// ---------- Browser checks ----------

const browser = await pw[NAME].launch({
  executablePath: process.env.BROWSER_PATH || undefined,
  ...(NAME === 'firefox' ? { firefoxUserPrefs: { 'dom.events.testing.asyncClipboard': true } } : {}),
});
console.log(NAME, browser.version());
// Authenticate every browser request with basic auth rather than driving the
// login form, whose markup differs between Bitbucket 8.x, 9.x and 10.x.
const context = await browser.newContext({
  viewport: { width: 1400, height: 1000 },
  extraHTTPHeaders: ADMIN,
  permissions: NAME === 'chromium' ? ['clipboard-read', 'clipboard-write'] : NAME === 'webkit' ? ['clipboard-read'] : [],
});
// PlantUML SVGs live in shadow roots under their wrappers, like the Mermaid ones
const helpers = () => {
  window.plantUmlSvgs = () => [...document.querySelectorAll('.markdownx-plantuml-diagram > *')]
    .map((e) => e.shadowRoot?.querySelector('svg')).filter(Boolean);
};
await context.addInitScript(helpers);
const page = await context.newPage();
const dialogs = [];
const consoleErrors = [];
page.on('dialog', (d) => { dialogs.push(d.message()); d.dismiss().catch(() => {}); });
page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });
page.on('pageerror', (e) => consoleErrors.push(String(e)));

await check('browser is signed in as admin', async () => {
  await page.goto(BB + '/plugins/servlet/markdownx/admin');
  assert(!page.url().includes('/login'), `redirected to login: ${page.url()}`);
});

// Collects rendering state across the document and any shadow roots.
async function renderState() {
  return page.evaluate(() => {
    const all = (root, sel) => {
      let out = [...root.querySelectorAll(sel)];
      for (const el of root.querySelectorAll('*')) if (el.shadowRoot) out = out.concat(all(el.shadowRoot, sel));
      return out;
    };
    const scope = [...document.querySelectorAll('[class^="markdownx-"], [class*=" markdownx-"]')];
    const jsLinks = scope.flatMap((el) => all(el, '[href], [*|href]'))
      .map((a) => a.getAttribute('href') || a.getAttributeNS('http://www.w3.org/1999/xlink', 'href') || '')
      .filter((h) => /^\s*javascript:/i.test(h));
    const handlers = scope.flatMap((el) => all(el, '*'))
      .filter((el) => [...el.attributes].some((a) => /^on/i.test(a.name))).length;
    return {
      // Mermaid SVG lives in a shadow root under the wrapper
      mermaid: [...document.querySelectorAll('.markdownx-mermaid-diagram')]
        .filter((w) => [...w.children].some((c) => c.shadowRoot && c.shadowRoot.querySelector('svg'))).length,
      plantuml: window.plantUmlSvgs().length,
      // PlantUML reports a missing Graphviz as an SVG, not as an error
      plantumlText: window.plantUmlSvgs().map((e) => e.textContent).join(' '),
      mathBlock: document.querySelectorAll('.markdownx-math-block .katex').length,
      mathInline: document.querySelectorAll('.markdownx-math-inline .katex').length,
      mathInlineText: [...document.querySelectorAll('.markdownx-math-inline')].map((e) => e.textContent),
      errors: [...document.querySelectorAll('.markdownx-mermaid-error, .markdownx-plantuml-error, .markdownx-math-error')].map((e) => e.textContent),
      jsLinks,
      handlers,
    };
  });
}

async function checkRenderedPage(label, path) {
  await check(`${label}: diagrams and math render`, async () => {
    await page.goto(BB + path);
    let s;
    for (let i = 0; i < 60; i++) {
      s = await renderState();
      if (s.mermaid && s.plantuml >= 2 && s.mathBlock && s.mathInline) break;
      await page.waitForTimeout(1000);
    }
    await page.screenshot({ path: `${OUT}/${label}.png`, fullPage: true });
    assert(s.errors.length === 0, `render errors: ${JSON.stringify(s.errors)}`);
    assert(s.mermaid > 0, 'no Mermaid SVG');
    assert(s.plantuml >= 2, `expected 2 PlantUML SVGs, got ${s.plantuml}`);
    assert(!/Graphviz|Cannot find/i.test(s.plantumlText), 'PlantUML rendered an error image (Graphviz)');
    assert(s.mathBlock > 0, 'no KaTeX block');
    assert(s.mathInline > 0, 'no KaTeX inline');
    assert(!s.mathInlineText.some((t) => t.includes('5 and')), 'prices "$5 and $10" rendered as math');
  });

  await check(`${label}: "View source" and "Copy" work for Mermaid, PlantUML and math`, async () => {
    const blocks = [
      ['.markdownx-mermaid-diagram', 'flowchart LR'],
      ['.markdownx-plantuml-diagram', 'Alice -> Bob'],
      ['.markdownx-math-block', 'E = mc^2'],
    ];
    for (const [block, needle] of blocks) {
      const wrapper = page.locator(block).first();
      const toggle = wrapper.locator(':scope > .markdownx-source-actions > .markdownx-source-toggle');
      assert(await toggle.count() === 1, `no "View source" button in ${block}`);
      const copy = wrapper.locator(':scope > .markdownx-source-actions > .markdownx-source-copy');
      assert(await copy.count() === 1, `no "Copy" button in ${block}`);
      await copy.click({ force: true });
      let copied;
      for (let i = 0; i < 10 && (copied = await copy.textContent()) === 'Copy'; i++) await page.waitForTimeout(100);
      assert(copied === 'Copied', `${block} copy failed: ${copied}`);
      const clip = await page.evaluate(() => navigator.clipboard.readText());
      assert(clip.includes(needle), `${block} clipboard has: ${clip.slice(0, 200)}`);
      await toggle.click({ force: true });
      const source = await wrapper.locator(':scope > .markdownx-source').textContent();
      assert(source && source.includes(needle), `${block} source not shown: ${source}`);
      await toggle.click({ force: true });
      assert(await wrapper.locator(':scope > .markdownx-source').count() === 0, `${block} source not hidden`);
    }
  });

  await check(`${label}: XSS payloads are neutralised`, async () => {
    const s = await renderState();
    // Without rendered output there is nothing to check, so this must not pass vacuously.
    assert(s.mermaid && s.plantuml && s.mathBlock, 'nothing rendered, XSS check would be vacuous');
    assert(s.jsLinks.length === 0, `javascript: links present: ${JSON.stringify(s.jsLinks)}`);
    assert(s.handlers === 0, `${s.handlers} inline event handler attribute(s) in rendered output`);
    // Click everything clickable in the rendered output; nothing may fire.
    const targets = await page.$$('.markdownx-plantuml-diagram a, .markdownx-math-block a, .markdownx-mermaid-diagram');
    for (const t of targets) await t.click({ force: true, timeout: 2000 }).catch(() => {});
    await page.waitForTimeout(1000);
    assert(dialogs.length === 0, `dialog fired: ${JSON.stringify(dialogs)}`);
  });
}

await checkRenderedPage('file-view', '/projects/TEST/repos/test-markdown/browse/README.md');
await checkRenderedPage('repo-browse', '/projects/TEST/repos/test-markdown/browse');

// ---------- Loading, caching and failure checks ----------

const README_PAGE = BB + '/projects/TEST/repos/test-markdown/browse';
const PLAIN_PAGE = README_PAGE + '/plain.txt';
const fixture = readFileSync(new URL('./fixture/README.md', import.meta.url), 'utf8');
const mermaidSource = fixture.match(/^```mermaid\r?\n([\s\S]*?)^```/m)[1].trim();
const pageErrors = [];

// A separate context has an empty browser cache. Playwright turns the cache off for routed pages.
async function withFreshPage(fn) {
  const c = await browser.newContext({ viewport: { width: 1400, height: 1000 }, extraHTTPHeaders: ADMIN });
  await c.addInitScript(helpers);
  const p = await c.newPage();
  p.on('pageerror', (e) => pageErrors.push(String(e)));
  try {
    return await fn(p, c);
  } finally {
    await c.close();
  }
}

// Every request for mermaid.min.js of the page and its rendering frame, as the browser saw it
const mermaidRequests = (p) => p.evaluate(() => {
  const out = [];
  const collect = (w) => {
    for (const e of w.performance.getEntriesByType('resource')) {
      if (e.name.includes('mermaid.min.js')) out.push({ url: e.name, type: e.initiatorType, transfer: e.transferSize, size: e.encodedBodySize });
    }
  };
  collect(window);
  for (const f of document.querySelectorAll('iframe')) {
    try { collect(f.contentWindow); } catch { /* foreign frame */ }
  }
  return out;
});
const rendered = (p) => p.waitForFunction(() =>
  [...document.querySelectorAll('.markdownx-mermaid-diagram > *')].some((e) => e.shadowRoot?.querySelector('svg')), null, { timeout: 60000 });
const CACHED_URL = /\/s\/mdx[0-9a-f]{16}\/_\//;

// WebKit has no <link rel=prefetch> and reports cached files with zero sizes.
if (NAME !== 'webkit') await check('Mermaid is downloaded once, then taken from the browser cache', () => withFreshPage(async (p) => {
  await p.goto(README_PAGE);
  await rendered(p);
  const first = await mermaidRequests(p);
  assert(first.some((r) => r.transfer > 500_000), `first view did not download it: ${JSON.stringify(first)}`);
  await p.goto(README_PAGE);
  await rendered(p);
  const second = await mermaidRequests(p);
  assert(second.length > 0, 'mermaid.min.js was not requested');
  for (const r of second) {
    assert(CACHED_URL.test(r.url), `not the cached URL: ${r.url}`);
    assert(r.size > 0 && r.transfer === 0, `downloaded again: ${JSON.stringify(r)}`);
  }
}));

await check('cached files are the same for everyone', async () => {
  const [{ url }] = await withFreshPage(async (p) => { await p.goto(README_PAGE); await rendered(p); return mermaidRequests(p); });
  const get = async (headers) => {
    const r = await fetch(url, { headers });
    return { status: r.status, cache: r.headers.get('cache-control') || '', body: await r.text(), type: r.headers.get('content-type') || '' };
  };
  const [anon, alice, admin] = await Promise.all([get({}), get(ALICE), get(ADMIN)]);
  assert(anon.status === 200 && /javascript/.test(anon.type), `anonymous: ${anon.status} ${anon.type}`);
  assert(/max-age=31536000/.test(admin.cache), `cache-control: ${admin.cache}`);
  assert(anon.body === alice.body && alice.body === admin.body, 'body depends on the user');
});

// WebKit has no <link rel=prefetch> and reports cached files with zero sizes.
if (NAME !== 'webkit') await check('Mermaid is fetched in advance on a page without diagrams and then used', () => withFreshPage(async (p) => {
  const [response] = await Promise.all([
    p.waitForResponse((r) => r.url().includes('mermaid.min.js'), { timeout: 30000 }),
    p.goto(PLAIN_PAGE),
  ]);
  assert(response.ok(), `prefetch answered ${response.status()}`);
  await response.finished();
  await p.goto(README_PAGE);
  await rendered(p);
  for (const r of await mermaidRequests(p)) assert(r.size > 0 && r.transfer === 0, `downloaded again: ${JSON.stringify(r)}`);
}));

await check('nothing is rendered while the settings cannot be read, and it is once they can', async () => {
  const diagrams = (p) => p.locator('.markdownx-mermaid-diagram, .markdownx-plantuml-diagram, .katex').count();
  const answers = [{ status: 503, body: '' }, { status: 200, contentType: 'application/json', body: '{}' }, { status: 200, contentType: 'application/json', body: 'null' }];
  for (const answer of answers) await withFreshPage(async (p) => {
    await p.route('**/rest/markdownx/1.0/settings', (r) => r.fulfill(answer));
    await p.goto(README_PAGE);
    await p.waitForTimeout(6500);
    assert(await diagrams(p) === 0, `rendered although the settings are unknown: ${answer.status} ${answer.body}`);
  });
  await withFreshPage(async (p) => {
    let n = 0;
    await p.route('**/rest/markdownx/1.0/settings', (r) => (n++ ? r.continue() : r.fulfill({ status: 503, body: '' })));
    await p.goto(README_PAGE);
    await rendered(p);
    assert(n === 2, `asked ${n} times`);
  });
});

await check('nothing is fetched in advance if Mermaid is off or the settings cannot be read', async () => {
  const asked = (prepare) => withFreshPage(async (p) => {
    let n = 0;
    p.on('request', (r) => { if (r.url().includes('mermaid.min.js')) n++; });
    if (prepare) await prepare(p);
    await p.goto(PLAIN_PAGE);
    await p.waitForTimeout(8000);
    return n;
  });
  assert(await asked((p) => p.route('**/rest/markdownx/1.0/settings', (r) => r.fulfill({ status: 503, body: '' }))) === 0,
    'fetched although the settings are unknown');
  const set = (on) => http('/rest/markdownx/1.0/settings', { method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ mermaidEnabled: on }) });
  try {
    assert((await set(false)).status === 200, 'cannot turn Mermaid off');
    assert(await asked() === 0, 'fetched although Mermaid is turned off');
  } finally {
    await set(true);
  }
  const back = JSON.parse((await http('/rest/markdownx/1.0/settings', { headers: json(ADMIN) })).text);
  assert(back.mermaidEnabled === true && back.plantumlEnabled === true && back.mathEnabled === true, `settings not restored: ${JSON.stringify(back)}`);
});

await check('cached URL fails: the plain URL is used for scripts and styles', () => withFreshPage(async (p) => {
  const refused = new Set();
  const plain = new Set();
  const name = (r) => r.url().split('/').pop().split('?')[0];
  await p.route(/\/s\/mdx[0-9a-f]+\//, (r) => { refused.add(name(r.request())); return r.abort(); });
  p.on('response', (r) => { if (r.ok() && /markdown-extra:(mermaid|katex)-lib/.test(r.url())) plain.add(name(r)); });
  await p.goto(README_PAGE);
  await rendered(p);
  await p.waitForSelector('.markdownx-math-block .katex', { timeout: 30000 });
  for (const f of ['mermaid.min.js', 'katex.min.js', 'katex.min.css']) {
    assert(refused.has(f), `cached URL of ${f} was not tried`);
    assert(plain.has(f), `plain URL of ${f} was not used`);
  }
  assert(await p.evaluate(async () => (await document.fonts.load('16px KaTeX_Main')).length) > 0, 'KaTeX fonts not loaded');
}));

await check('PlantUML and math do not wait for Mermaid; if it cannot be loaded, its source stays readable', () => withFreshPage(async (p) => {
  let release;
  const gate = new Promise((r) => { release = r; });
  await p.route(/mermaid\.min\.js/, async (r) => { await gate; await r.abort(); });
  try {
    await p.goto(README_PAGE, { waitUntil: 'domcontentloaded' });
    await p.waitForFunction(() => window.plantUmlSvgs().length >= 2
      && document.querySelector('.markdownx-math-block .katex') && document.querySelector('.markdownx-pending'), null, { timeout: 12000 });
  } finally {
    release();
  }
  await p.waitForSelector('pre + .markdownx-mermaid-error', { timeout: 30000 });
  const source = p.locator('pre:has(+ .markdownx-mermaid-error) > code');
  assert(await source.isVisible(), 'source is hidden');
  assert((await source.textContent()).trim() === mermaidSource, 'source was changed');
  assert(await p.locator('.markdownx-pending').count() === 0, 'a placeholder was left on the page');
}));

// Bitbucket is a React application: it may move or refill a block while the diagram is on its way.
const addPlantUml = (p, sources) => p.evaluate((all) => {
  for (const [id, source] of Object.entries(all)) {
    const pre = document.createElement('pre');
    pre.id = id;
    const code = document.createElement('code');
    code.className = 'language-plantuml';
    code.textContent = source;
    pre.appendChild(code);
    document.body.appendChild(pre);
  }
}, sources);

await check('a block that is moved or changed during rendering is never lost', () => withFreshPage(async (p) => {
  await p.goto(PLAIN_PAGE);
  await p.waitForTimeout(2000);
  const sent = [];
  let release;
  const gate = new Promise((r) => { release = r; });
  await p.route('**/rest/markdownx/1.0/plantuml/render', async (r) => {
    sent.push(r.request().postDataJSON().source);
    await gate;
    await r.continue();
  });
  // All at once: they are rendered one after another, and the first one is held by the gate.
  await addPlantUml(p, { moved: 'Moved -> Bob', changed: 'Old -> Bob', gone: 'Gone -> Bob' });
  await p.waitForFunction(() => document.querySelectorAll('.markdownx-pending').length === 3, null, { timeout: 5000 });
  await p.evaluate(() => {
    window.movedPre = document.getElementById('moved');
    window.movedPre.remove();
    document.getElementById('gone').remove();
    document.querySelector('#changed > code').textContent = 'New -> Bob';
  });
  release();
  await p.waitForFunction(() => window.plantUmlSvgs().some((d) => d.textContent.includes('New')), null, { timeout: 20000 });
  await p.evaluate(() => document.body.appendChild(window.movedPre));
  await p.waitForFunction(() => window.plantUmlSvgs().some((d) => d.textContent.includes('Moved')), null, { timeout: 20000 });
  const text = await p.evaluate(() => window.plantUmlSvgs().map((d) => d.textContent).join('|'));
  assert(!text.includes('Old'), `outdated diagram on the page: ${text}`);
  assert(!sent.some((s) => s.includes('Gone')), 'a removed block was still sent to the server');
  assert(await p.locator('.markdownx-pending').count() === 0, 'a placeholder was left on the page');
}));

await check('a server that does not answer does not hide the source for long', () => withFreshPage(async (p) => {
  await p.goto(PLAIN_PAGE);
  await p.waitForTimeout(2000);
  await p.route('**/rest/markdownx/1.0/plantuml/render', () => {});
  await addPlantUml(p, { stuck: 'Stuck -> Bob' });
  await p.waitForSelector('.markdownx-pending', { timeout: 5000 });
  await p.waitForSelector('#stuck', { state: 'visible', timeout: 20000 });
  await p.waitForSelector('#stuck + .markdownx-plantuml-error', { timeout: 25000 });
}));

await check('an empty block is rendered once it is filled in', () => withFreshPage(async (p) => {
  await p.goto(PLAIN_PAGE);
  await addPlantUml(p, { late: '' });
  await p.waitForTimeout(2500);
  await p.evaluate(() => { document.querySelector('#late > code').textContent = 'Late -> Bob'; });
  await p.waitForFunction(() => window.plantUmlSvgs().some((d) => d.textContent.includes('Late')), null, { timeout: 20000 });
}));

await check('PlantUML keeps text but drops active SVG content and external images', () => withFreshPage(async (p) => {
  const requests = [];
  await p.route('https://markdownx.invalid/**', (r) => { requests.push(r.request().url()); return r.abort(); });
  // Inert markers in a stubbed renderer response. Never make a real external request.
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="200" height="40">
    <text y="20" onclick="">Kept label</text>
    <script type="application/json">{}</script>
    <foreignObject width="10" height="10"><span xmlns="http://www.w3.org/1999/xhtml">HTML</span></foreignObject>
    <image width="1" height="1" href="https://markdownx.invalid/pixel.png"/>
    <filter id="sample"><feImage href="https://markdownx.invalid/filter.png"/></filter>
  </svg>`;
  await p.route('**/rest/markdownx/1.0/plantuml/render', (r) => r.fulfill({ json: { svg } }));
  await p.goto(PLAIN_PAGE);
  await addPlantUml(p, { clean: 'Alice -> Bob' });
  const diagram = p.locator('.markdownx-plantuml-diagram svg');
  await diagram.locator('text').waitFor();
  assert((await diagram.textContent()).includes('Kept label'), 'the safe label was removed');
  assert(await diagram.locator('script, [onclick], foreignObject, image, feImage').count() === 0, 'unsafe SVG nodes remain');
  assert(requests.length === 0, `external image requests: ${requests}`);
}));

await check('Mermaid settings cannot take a diagram out of its card or load a file', () => withFreshPage(async (p) => {
  const requests = [];
  await p.route('https://markdownx.invalid/**', (r) => { requests.push(r.request().url()); return r.abort(); });
  await p.goto(PLAIN_PAGE);
  await p.evaluate(() => {
    const card = ':host{position:fixed!important;contain:none!important;inset:0!important;display:flex!important}';
    const load = 'zz,text,rect{background-image:url(https://markdownx.invalid/a.png);fill:url(https://markdownx.invalid/b.svg#c)}';
    const values = [`red;x:"\n;}${card}${load}zz{y:"`, `red;x:url(a"b);}${card}${load}`, `red;}${card}${load}`, `red;}@import "https://markdownx.invalid/c.css";${card}`];
    const kinds = { packet: ['labelColor', 'packet-beta\n0-15: "a"'], radar: ['axisColor', 'radar-beta\naxis a, b, c\ncurve x{1, 2, 3}'] };
    const holder = document.createElement('div');
    holder.id = 'css-cards'; holder.className = 'markup-content';
    for (const [name, [key, body]] of Object.entries(kinds)) for (const value of values) {
      const pre = holder.appendChild(document.createElement('pre'));
      const code = pre.appendChild(document.createElement('code'));
      code.className = 'language-mermaid';
      code.textContent = `%%{init: ${JSON.stringify({ themeVariables: { [name]: { [key]: value } } })}}%%\n${body}`;
    }
    document.body.append(holder);
  });
  await p.waitForFunction(() => !document.querySelector('#css-cards > pre'), null, { timeout: 60_000 });
  const seen = await p.evaluate(() => {
    const hosts = [...document.querySelectorAll('#css-cards *')].filter((e) => e.shadowRoot?.querySelector('svg'));
    return { drawn: hosts.length, styles: [...new Set(hosts.map((h) => { const s = getComputedStyle(h); return `${s.position} ${s.contain} ${s.display}`; }))] };
  });
  assert(seen.drawn > 0, 'no diagram was drawn, nothing was checked');
  assert(seen.styles.join() === 'static paint block', `card styles: ${seen.styles}`);
  assert(requests.length === 0, `external requests: ${requests}`);
}));

await check('Mermaid preserves foreignObject labels and ignores themeCSS in init', () => withFreshPage(async (p) => {
  await p.goto(PLAIN_PAGE);
  await p.evaluate(() => {
    const pre = document.createElement('pre');
    const code = document.createElement('code');
    code.className = 'language-mermaid';
    code.textContent = '%%{init: {"themeCSS":"#ignoredMarker { fill: red; }"}}%%\nflowchart LR\n A[Kept label] --> B[Done]';
    pre.appendChild(code);
    document.body.appendChild(pre);
  });
  await rendered(p);
  const diagram = p.locator('.markdownx-mermaid-diagram svg').first();
  assert(await diagram.locator('foreignObject').filter({ hasText: 'Kept label' }).count() > 0, 'label missing');
  assert(!(await diagram.textContent()).includes('ignoredMarker'), 'themeCSS was accepted');
  assert(await diagram.locator('script, [onclick], [onload], [onerror]').count() === 0, 'unsafe elements in Mermaid');
}));

await check('no uncaught errors in the checks above', async () => {
  const ours = pageErrors.filter((e) => /markdownx|mermaid|katex|plantuml/i.test(e));
  assert(ours.length === 0, ours.join('\n'));
});

// Issue #2: two shell variables on one line looked like a formula.
const REPO = `${BB}/projects/TEST/repos/test-markdown`;
const LOGIN = '"$ADMIN_USR:$ADMIN_PSW"';
const sideBySide = async (p) => {
  await p.locator('[data-testid=diff-options-dropdown-trigger]').click();
  // In Safari, Bitbucket gives the items of this menu the role "radio".
  await p.locator('[role=menuitemradio], [role=radio]').filter({ hasText: 'Side-by-side' }).click();
  await p.waitForSelector('.diff-gutter.from-gutter', { timeout: 15000 });
};
const preview = async (p) => {
  await p.locator('.pull-request-new-comment-editor').locator('input, .comment-editor-collapsed-trigger').first().click();
  await p.locator('.pull-request-new-comment-editor .CodeMirror').click();
  await p.keyboard.type('Preview $z^2$ and `' + LOGIN + '`');
  await p.locator('.pull-request-new-comment-editor [data-testid=comment-enable-preview-button]').click();
  await p.waitForSelector('.editor-preview code', { timeout: 15000 });
};
// Where the variables must stay as they are: a selector and how many times at least.
for (const [place, path, formulas, code, act] of [
  ['file view', '/browse/shell.groovy', [], { 'pre.CodeMirror-line, td.diff-line, .cm-line': 1 }],
  ['pull request diff', '/pull-requests/1/diff#shell.groovy', ['c^2', 'd^2'], { 'td.diff-line': 2, 'td.suggestion-line': 2 }],
  ['side-by-side diff', '/pull-requests/1/diff#shell.groovy', ['c^2', 'd^2'], { 'td.diff-line': 2, 'td.suggestion-line': 2 }, sideBySide],
  ['commit', '/commits/shell-vars#shell.groovy', [], { 'td.diff-line': 2 }],
  ['pull request overview', '/pull-requests/1/overview', ['a^2', 'b^2', 'c^2', 'd^2'], { 'td.diff-line': 2, 'td.suggestion-line': 2 }],
  ['comment preview', '/pull-requests/1/overview', ['a^2', 'b^2', 'c^2', 'd^2', 'z^2'], { '.editor-preview code': 1 }, preview],
]) {
  await check(`shell variables are not math, formulas in Markdown are: ${place}`, () => withFreshPage(async (p) => {
    await p.goto(REPO + path);
    const count = (selector) => p.evaluate(([s, login]) => [...document.querySelectorAll(s)].filter((e) => e.textContent.includes(login)).length, [selector, LOGIN]);
    const first = path.startsWith('/browse') ? Object.keys(code)[0] : 'td.diff-line';
    await p.waitForFunction((s) => [...document.querySelectorAll(s)].some((e) => /ARTIFACT_ID/.test(e.textContent) || /ADMIN_USR/.test(e.textContent)), first, { timeout: 30000 });
    if (act) await act(p);
    // A control formula, added after the code: when it is rendered, the app has seen the page and KaTeX is ready.
    await p.evaluate(() => {
      const el = document.createElement('div');
      el.className = 'markup-content';
      el.textContent = 'Control $q^2$';
      document.body.appendChild(el);
    });
    const expected = [...formulas, 'q^2'].sort();
    const found = () => p.evaluate(() => [...document.querySelectorAll('.markdownx-math-inline annotation')].map((e) => e.textContent).sort());
    await p.waitForFunction((all) => {
      const now = [...document.querySelectorAll('.markdownx-math-inline annotation')].map((e) => e.textContent);
      return all.every((f) => now.includes(f));
    }, expected, { timeout: 20000 }).catch(() => {});
    await p.waitForTimeout(1000); // time for a formula that must not be there
    assert(JSON.stringify(await found()) === JSON.stringify(expected), `formulas: ${JSON.stringify(await found())}`);
    for (const [selector, least] of Object.entries(code)) {
      const n = await count(selector);
      assert(n >= least, `${selector}: ${LOGIN} found ${n} times, expected ${least}`);
    }
    if (path.startsWith('/commits')) {
      assert(await p.locator('pre.commit-message').first().textContent().then((s) => s.includes('Use $PATH_X/$USER')), 'the commit message lost its dollar signs');
    }
    if (path.startsWith('/pull')) {
      assert((await p.evaluate(() => document.body.innerText)).includes('Use $PATH_X/$USER'), 'the title lost its dollar signs');
    }
  }));
}

await check('a feature that is turned off stays off', () => withFreshPage(async (p) => {
  const set = (on) => http(SETTINGS, { method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ mathEnabled: on }) });
  try {
    await set(false);
    await p.goto(README_PAGE);
    await rendered(p);
    await p.waitForTimeout(1500);
    assert(await p.locator('.markdownx-math-block, .markdownx-math-inline').count() === 0, 'math was rendered although it is off');
  } finally {
    await set(true);
  }
}));

const cards = (p) => p.evaluate(() => [...document.querySelectorAll('.markdownx-mermaid-diagram')].map((w) => {
  const hosts = [...w.children].filter((c) => c.shadowRoot);
  return `${w.classList.contains('markdownx-dark') ? 'dark' : 'light'}/${getComputedStyle(w).backgroundColor}/${hosts.length}`;
}).join(' '));
const LIGHT_CARD = 'light/rgb(250, 251, 252)/1', DARK_CARD = 'dark/rgb(31, 31, 33)/1';

await check('Mermaid follows the page theme without a reload', () => withFreshPage(async (p) => {
  await p.goto(README_PAGE);
  await rendered(p);
  await p.waitForSelector('.markdownx-mermaid-diagram');
  console.log('      theme attribute of this Bitbucket:', await p.evaluate(() => document.documentElement.getAttribute('data-color-mode')));
  for (const [mode, card] of [['light', LIGHT_CARD], ['dark', DARK_CARD], ['light', LIGHT_CARD], ['dark', DARK_CARD]]) {
    await p.evaluate((m) => document.documentElement.setAttribute('data-color-mode', m), mode);
    let now;
    for (let i = 0; i < 40; i++) {
      now = await cards(p);
      if (now.split(/ (?=light|dark)/).every((c) => c === card)) break;
      await p.waitForTimeout(250);
    }
    assert(now && now.split(/ (?=light|dark)/).every((c) => c === card), `${mode}: ${now}`);
  }
  await p.screenshot({ path: `${OUT}/dark-page.png`, fullPage: true });
}));

await check('the Dark setting puts the diagram on a dark card on any page', () => withFreshPage(async (p) => {
  const set = (theme) => http(SETTINGS, { method: 'PUT', headers: json(ADMIN), body: JSON.stringify({ mermaidTheme: theme }) });
  try {
    await set('dark');
    await p.goto(README_PAGE);
    await rendered(p);
    await p.waitForSelector('.markdownx-mermaid-diagram');
    const now = await cards(p);
    assert(now.split(/ (?=light|dark)/).every((c) => c === DARK_CARD), now);
  } finally {
    await set('default');
  }
}));

await check('admin menu shows translated label (i18n registered)', async () => {
  await page.goto(BB + '/admin');
  const body = await page.content();
  await page.screenshot({ path: `${OUT}/admin-menu.png`, fullPage: true });
  assert(!body.includes('markdownx.admin.label'), 'raw i18n key rendered');
  assert(body.includes('Markdown Extra Settings'), 'admin link label not found');
});

await check('admin page UI: toggle and save', async () => {
  await page.goto(BB + '/plugins/servlet/markdownx/admin');
  await page.waitForSelector('#content', { state: 'visible', timeout: 30_000 });
  await page.selectOption('#mermaidTheme', 'neutral');
  await page.click('#save-btn');
  await page.waitForSelector('#status.success', { timeout: 15_000 });
  await page.screenshot({ path: `${OUT}/admin-page.png`, fullPage: true });
  await page.selectOption('#mermaidTheme', 'default');
  await page.fill('#plantumlSecondsPerUser', '5');
  await page.click('#save-btn');
  await page.waitForSelector('#status.error', { timeout: 15_000 });
  await page.fill('#plantumlSecondsPerUser', '599');
  await page.click('#save-btn');
  await page.waitForSelector('#status.success', { timeout: 15_000 });
  const saved = JSON.parse((await http(SETTINGS, { headers: json(ADMIN) })).text);
  assert(saved.plantumlSecondsPerUser === 599 && saved.mermaidTheme === 'default', JSON.stringify(saved));
});

await check('no MarkdownX errors in browser console', async () => {
  const ours = consoleErrors.filter((e) => /markdownx|mermaid|katex|plantuml/i.test(e));
  assert(ours.length === 0, JSON.stringify(ours).slice(0, 2000));
});

await browser.close();

const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
process.exit(failed.length ? 1 : 0);
