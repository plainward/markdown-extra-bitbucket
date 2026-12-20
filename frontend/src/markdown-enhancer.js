/**
 * MarkdownX - Main orchestrator.
 * Sets up MutationObserver and dispatches to individual enhancers.
 *
 * Active features (each can be toggled off by a system admin via the
 * MarkdownX Admin page in Bitbucket's Manage apps section):
 *   - Mermaid diagrams
 *   - PlantUML diagrams (server-side)
 *   - LaTeX/Math (KaTeX)
 *
 * Debug logging: localStorage.setItem('markdownx-debug', '1') and reload.
 */

import { DomObserver } from './utils/dom-observer.js';
import { enhanceMermaid, prefetchMermaid } from './mermaid-enhancer.js';
import { enhancePlantUml } from './plantuml-enhancer.js';
import { enhanceMath } from './katex-enhancer.js';

const _debug = typeof localStorage !== 'undefined' && localStorage.getItem('markdownx-debug') === '1';
const _t0 = performance.now();

function log(msg, ...args) {
  if (!_debug) return;
  console.log(`[MarkdownX +${(performance.now() - _t0).toFixed(1)}ms] ${msg}`, ...args);
}

log('Initializing');

function getContextPath() {
  return (typeof AJS !== 'undefined' && AJS.contextPath) ? AJS.contextPath() : '';
}

const DEFAULTS = {
  mermaidEnabled: true,
  plantumlEnabled: true,
  mathEnabled: true,
  mermaidTheme: 'default',
};

const SETTINGS_TIMEOUT_MS = 3000;

let settingsPromise = null;
function getSettings() {
  if (settingsPromise) return settingsPromise;
  const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
  const timer = controller ? setTimeout(() => controller.abort(), SETTINGS_TIMEOUT_MS) : null;
  settingsPromise = fetch(getContextPath() + '/rest/markdownx/1.0/settings', {
    credentials: 'same-origin',
    signal: controller ? controller.signal : undefined,
  })
    .then((r) => (r.ok ? r.json().then((s) => ({ ...DEFAULTS, ...s, known: true })) : DEFAULTS))
    .catch(() => DEFAULTS)
    .finally(() => { if (timer) clearTimeout(timer); });
  return settingsPromise;
}

const processQueue = [];
let processing = false;

async function processContainer(container) {
  const tag = container.tagName + (container.className ? '.' + container.className.split(' ')[0] : '');
  log(`processContainer called for <${tag}>, queue=${processQueue.length}, processing=${processing}`);

  if (!processQueue.includes(container)) processQueue.push(container);
  if (processing) return;
  processing = true;

  const settings = await getSettings();

  while (processQueue.length > 0) {
    const c = processQueue.shift();
    const cTag = c.tagName + (c.className ? '.' + c.className.split(' ')[0] : '');
    log(`processing <${cTag}>, dims=${c.offsetWidth}x${c.offsetHeight}`);
    // Side by side: math and PlantUML do not wait for the 1 MB of Mermaid, and a failure of one leaves the others alone.
    const results = await Promise.allSettled([
      settings.mermaidEnabled && enhanceMermaid(c, settings),
      settings.plantumlEnabled && enhancePlantUml(c),
      settings.mathEnabled && enhanceMath(c),
    ]);
    for (const r of results) {
      if (r.status === 'rejected') console.error('[MarkdownX] Error processing container:', r.reason);
    }
    if (results.some((r) => r.value === true)) processQueue.push(c);
  }

  processing = false;
  log('processContainer done');
}

// Start observing when DOM is ready
function init() {
  const observer = new DomObserver((container) => {
    processContainer(container);
  });

  observer.start();

  log('Observer started');

  whenIdle(async () => {
    const settings = await getSettings();
    // Settings could not be read: render what is on the page, but fetch nothing in advance.
    if (settings.known && settings.mermaidEnabled) prefetchMermaid();
  });
}

/** After the page has loaded and the browser has nothing better to do. */
function whenIdle(fn) {
  const idle = () => (window.requestIdleCallback ? window.requestIdleCallback(fn, { timeout: 5000 }) : setTimeout(fn, 2000));
  if (document.readyState === 'complete') idle();
  else window.addEventListener('load', idle, { once: true });
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', init);
} else {
  init();
}
