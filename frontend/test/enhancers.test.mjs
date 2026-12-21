import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Script } from 'node:vm';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

// Use the same modules as the browser. Each page gets fresh module state, a
// deterministic clock and only the DOM operations needed for the test.
const bundle = await build({
  stdin: {
    resolveDir: fileURLToPath(new URL('../src/', import.meta.url)),
    contents: `
      import './markdown-enhancer.js';
      export { enhanceMath } from './katex-enhancer.js';
      export { enhanceMermaid } from './mermaid-enhancer.js';
      export { takeBlocks } from './utils/pending.js';
    `,
  },
  define: { __MERMAID_HASH__: '"m"', __KATEX_HASH__: '"k"' },
  bundle: true, write: false, format: 'iife', globalName: 'plugin',
});
const script = new Script(bundle.outputFiles[0].text);
const flush = () => new Promise((resolve) => setImmediate(resolve));

function page() {
  const timers = new Map();
  const document = {
    readyState: 'loading',
    addEventListener(event, fn) { this[event] = fn; },
    querySelector: () => null, querySelectorAll: () => [],
    createElement: () => ({
      style: {}, remove() {}, setAttribute() {}, appendChild() {}, append() {},
      addEventListener(event, fn) { this[event] = fn; },
    }),
    createDocumentFragment: () => ({ appendChild() {} }),
    createTextNode: (textContent) => ({ textContent }),
    createTreeWalker: () => ({ nextNode: () => null }),
    head: { appendChild(el) { el.onload(); } },
    body: { tagName: 'BODY' },
    async fire(ms) {
      const timer = [...timers.keys()].find((key) => timers.get(key) === ms);
      assert.ok(timer, `missing ${ms}ms timer`);
      timers.delete(timer);
      timer();
      await flush();
    },
  };
  const env = {
    document, AbortController, MessageChannel, NodeFilter: { SHOW_TEXT: 4, FILTER_ACCEPT: 1 },
    MutationObserver: class { observe() {} },
    performance: { now: () => 0 },
    window: { addEventListener() {} },
    setTimeout(fn, ms) { timers.set(fn, ms); return fn; },
    clearTimeout(fn) { timers.delete(fn); },
  };
  document.defaultView = env.window;
  script.runInNewContext(env);
  return env;
}

const switches = { mermaidEnabled: false, plantumlEnabled: false, mathEnabled: true };
for (const answer of [{}, null, { mathEnabled: true }, { ...switches, plantumlEnabled: 'false' }, 'stuck']) {
  test(`settings: wait for valid switches after ${JSON.stringify(answer)}`, async () => {
    const env = page();
    const { document } = env;
    const scans = [];
    document.body.querySelectorAll = (query) => {
      scans.push(query.match(/language-(\w+)/)[1]);
      return [];
    };
    let calls = 0;
    env.fetch = async (_, { signal }) => {
      if (++calls === 1 && answer === 'stuck') {
        return new Promise((_, reject) => signal.addEventListener('abort', () => reject(new Error('aborted'))));
      }
      return { ok: true, json: async () => calls === 1 ? answer : switches };
    };
    document.DOMContentLoaded();
    await flush();
    assert.deepEqual(scans, []);
    if (answer === 'stuck') await document.fire(3000);
    await document.fire(1000);
    assert.equal(calls, 2);
    assert.deepEqual(scans, ['math']);
  });
}

function block() {
  const pre = {
    isConnected: true, style: { display: 'block' },
    after(el) { this.next = el; },
    replaceWith(el) { this.replacedBy = el; this.isConnected = false; },
    get textContent() { return this.childNodes.map((n) => n.textContent).join(''); },
  };
  const code = { parentElement: pre, get isConnected() { return !!this.parentElement?.isConnected; }, textContent: 'graph LR; A --> B' };
  pre.childNodes = [code];
  return { pre, code };
}

test('a moved, edited or replaced code block rejects stale output and can be retried', () => {
  const { plugin } = page();
  for (const change of ['move', 'edit', 'replace']) {
    const processed = new WeakSet();
    const { pre, code } = block();
    const [{ pending }] = plugin.takeBlocks([code], processed);
    if (change === 'move') pre.isConnected = false;
    if (change === 'edit') code.textContent += '; B --> C';
    if (change === 'replace') {
      pre.childNodes = [{ ...code }];
      code.parentElement = null;
    }
    pending.done({});
    assert.equal(pre.replacedBy, undefined, change);
    assert.equal(pre.style.display, 'block', change);
    assert.equal(pending.needsAnotherPass(), change !== 'move', change);
    pre.isConnected = true;
    assert.equal(plugin.takeBlocks(pre.childNodes, processed).length, 1, change);
  }
});

test('removing one math code node does not stop the rest of the pass', async () => {
  const { plugin, window } = page();
  const removed = block(), next = block();
  let options;
  window.katex = { render(_, el, config) { options = config; } };
  const rendering = plugin.enhanceMath({ querySelectorAll: () => [removed.code, next.code] });
  removed.code.parentElement = null;
  removed.pre.childNodes = [];
  await rendering;
  assert.equal(removed.pre.replacedBy, undefined);
  assert.equal(next.pre.replacedBy.className, 'markdownx-math-block');
  assert.equal(options.trust, false);
});

test('Mermaid waits for the final iframe document, reveals stuck source and retries in a fresh frame', async () => {
  const { plugin, document } = page();
  const frames = [];
  document.body.appendChild = (frame) => {
    frame.parentElement = document.body;
    frame.remove = () => { frame.parentElement = null; };
    frames.push(frame);
  };
  const first = block(), second = block();
  const rendering = plugin.enhanceMermaid({ querySelectorAll: () => [first.code, second.code] });
  await flush();
  const configs = [];
  let attempts = 0;
  async function finishNavigation(frame) {
    // Old Firefox replaces the temporary document just before firing load.
    frame.contentWindow = { mermaid: {
      initialize(config) { configs.push(config); },
      render() { attempts++; return new Promise(() => {}); },
    } };
    frame.contentDocument = {
      defaultView: frame.contentWindow, createElement: document.createElement,
      head: { appendChild(el) { el.onload?.(); } }, body: { appendChild() {} },
    };
    frame.load();
    await flush();
  }
  await finishNavigation(frames[0]);
  assert.equal(attempts, 1);
  assert.equal(configs[0].securityLevel, 'strict');
  for (const key of ['securityLevel', 'secure', 'themeCSS', 'fontFamily', 'altFontFamily']) {
    assert.ok(configs[0].secure.includes(key), key);
  }
  assert.equal(first.pre.style.display, 'none');
  await document.fire(15000);
  assert.equal(first.pre.style.display, 'block');
  await document.fire(30000);
  assert.equal(first.pre.next.className, 'markdownx-mermaid-error');
  assert.equal(frames[0].parentElement, null);
  assert.equal(frames.length, 2);
  await finishNavigation(frames[1]);
  assert.equal(attempts, 2);
  await document.fire(30000);
  assert.equal(await rendering, false);
  assert.equal(second.pre.style.display, 'block');
});

for (const count of [1, 2000]) {
  test(`KaTeX yields between formulas in ${count} text node(s)`, async () => {
    const env = page();
    const { document, plugin } = env;
    let renders = 0, replacements = 0, maxBatch = 0, batch = 0;
    const options = [];
    // Simulate 1 ms of work per formula. Measure calls between tasks, not wall time.
    env.performance.now = () => renders;
    env.MessageChannel = class extends MessageChannel {
      constructor() {
        super();
        this.port1.addEventListener('message', () => { batch = 0; });
      }
    };
    env.window.katex = {
      render(_, el, config) {
        options.push(config);
        renders++;
        maxBatch = Math.max(maxBatch, ++batch);
      },
    };
    const nodes = Array.from({ length: count }, () => ({
      isConnected: true, parentElement: { closest: () => null },
      textContent: '$x$ '.repeat(2000 / count),
      replaceWith() { replacements++; },
    }));
    document.createTreeWalker = (_, __, filter) => {
      const accepted = nodes.filter((n) => filter.acceptNode(n) === env.NodeFilter.FILTER_ACCEPT);
      return { nextNode: () => accepted.shift() };
    };
    await plugin.enhanceMath({ querySelectorAll: () => [] });
    assert.equal(renders, 2000);
    assert.equal(replacements, count);
    assert.ok(options.every((config) => config.trust === false));
    assert.ok(maxBatch <= 50, `${maxBatch} formulas without yielding`);
  });
}
