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
import { onPageThemeChange } from './utils/dark-theme.js';
import { enhanceMermaid, prefetchMermaid, redrawMermaid } from './mermaid-enhancer.js';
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

const SWITCHES = ['mermaidEnabled', 'plantumlEnabled', 'mathEnabled'];
// An administrator may have turned something off, so without an answer nothing is rendered.
const UNKNOWN = { mermaidEnabled: false, plantumlEnabled: false, mathEnabled: false };
const SETTINGS_RETRY_MS = [1000, 4000];

const SETTINGS_TIMEOUT_MS = 3000;

async function readSettings() {
  const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
  const timer = controller ? setTimeout(() => controller.abort(), SETTINGS_TIMEOUT_MS) : null;
  try {
    const response = await fetch(getContextPath() + '/rest/markdownx/1.0/settings', {
      credentials: 'same-origin',
      signal: controller ? controller.signal : undefined,
    });
    const settings = response.ok ? await response.json() : null;
    // A proxy may answer with something else; only a real answer tells what is turned on.
    const complete = settings && SWITCHES.every((name) => typeof settings[name] === 'boolean');
    return complete ? { mermaidTheme: 'default', ...settings, known: true } : UNKNOWN;
  } catch {
    return UNKNOWN;
  } finally {
    if (timer) clearTimeout(timer);
  }
}

let settingsPromise = null;
function getSettings() {
  settingsPromise ??= (async () => {
    let settings = await readSettings();
    for (const delay of SETTINGS_RETRY_MS) {
      if (settings.known) break;
      await new Promise((resolve) => setTimeout(resolve, delay));
      settings = await readSettings();
    }
    // Asked again when the page changes the next time; until then the source stays as it is.
    if (!settings.known) settingsPromise = null;
    return settings;
  })();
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
  onPageThemeChange(() => redrawMermaid());

  log('Observer started');

  whenIdle(async () => {
    const settings = await getSettings();
    if (settings.mermaidEnabled) prefetchMermaid();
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
