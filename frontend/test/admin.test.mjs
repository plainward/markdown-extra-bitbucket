import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { Script } from 'node:vm';

const script = new Script(readFileSync(new URL(
  '../../src/main/resources/static/markdownx-admin/admin.js', import.meta.url), 'utf8'));

async function openAdmin(settings) {
  const elements = {};
  const getElementById = (id) => elements[id] ??= {
    style: { display: ['content', 'error-load'].includes(id) ? 'none' : '' },
    addEventListener(event, handler) { this[event] = handler; },
  };
  ['loading', 'content', 'error-load'].forEach(getElementById);
  const toggles = ['mermaidEnabled', 'plantumlEnabled', 'mathEnabled'].map((key) => {
    const classes = new Set();
    return {
      dataset: { key }, addEventListener() {},
      classList: { add: (name) => classes.add(name), contains: (name) => classes.has(name) },
    };
  });
  const saves = [];
  script.runInNewContext({
    window: { location: { pathname: '/bb/plugins/servlet/markdownx/admin' } },
    document: { getElementById, querySelectorAll: (selector) => selector === '.toggle' ? toggles : [] },
    setTimeout() {},
    async fetch(path, options) {
      if (path.endsWith('/plantuml/status')) return { ok: false };
      if (options.method === 'PUT') saves.push(JSON.parse(options.body));
      return { ok: true, status: 200, json: async () => settings };
    },
  });
  await new Promise((resolve) => setImmediate(resolve));
  const save = getElementById('save-btn');
  if (getElementById('content').style.display === 'block' && !save.disabled) save.click();
  return { elements, saves };
}

test('admin: empty settings cannot be saved as all features off', async () => {
  const { elements, saves } = await openAdmin({});
  assert.deepEqual(saves, []);
  assert.equal(elements.content.style.display, 'none');
  assert.equal(elements['error-load'].style.display, 'block');
});

test('admin: null settings display an error instead of loading indefinitely', async () => {
  const { elements, saves } = await openAdmin(null);
  assert.deepEqual(saves, []);
  assert.equal(elements.loading.style.display, 'none');
  assert.equal(elements['error-load'].style.display, 'block');
});

test('admin: valid settings populate the form and survive a save', async () => {
  const settings = { mermaidEnabled: true, plantumlEnabled: false, mathEnabled: true, mermaidTheme: 'forest' };
  const { elements, saves } = await openAdmin(settings);
  assert.equal(elements.content.style.display, 'block');
  assert.equal(elements.loading.style.display, 'none');
  assert.deepEqual(saves, [settings]);
});
