/**
 * Mermaid diagram renderer.
 * Finds <pre><code class="language-mermaid"> blocks and renders them as SVG.
 *
 * Rendering happens inside a hidden <iframe> to isolate from page CSS.
 * Different Bitbucket pages load different CSS bundles that affect SVG text
 * measurements (getBBox), producing inconsistent diagram dimensions.
 *
 * Debug logging: localStorage.setItem('markdownx-debug', '1') and reload.
 */

import { createBreather } from './utils/breather.js';
import { loadLibrary, prefetchLibrary } from './utils/library.js';
import { takeBlocks } from './utils/pending.js';
import { withTimeout } from './utils/timeout.js';
import { addSourceToggle } from './utils/source-toggle.js';
import { createSvgHost } from './utils/svg-host.js';
import { isDarkDiagram, pickTheme } from './utils/dark-theme.js';

const FONTS_TIMEOUT_MS = 3000;
const RENDER_TIMEOUT_MS = 30000;
const RETRY_AFTER_MS = 30000;
const FRAME_TIMEOUT_MS = 10000;
const RENDER_TIMEOUT = 'the diagram took too long to render';

// Mermaid cleans labels itself in strict mode; this second pass protects the page if that ever fails.
const PURIFY = {
  USE_PROFILES: { svg: true, svgFilters: true, html: true },
  ADD_TAGS: ['foreignObject', 'style'],
  // Flowchart labels are HTML inside <foreignObject>; keep them.
  HTML_INTEGRATION_POINTS: { foreignobject: true },
  FORBID_TAGS: ['script'],
};

const processedBlocks = new WeakSet();
const _debug = typeof localStorage !== 'undefined' && localStorage.getItem('markdownx-debug') === '1';
const t0 = performance.now();

function log(msg, ...args) {
  if (!_debug) return;
  const elapsed = (performance.now() - t0).toFixed(1);
  console.log(`[Mermaid +${elapsed}ms] ${msg}`, ...args);
}

// --- Iframe-isolated Mermaid renderer ---

let renderIframe = null;
let renderIframeReady = null;

function initialize(iframeMermaid, theme) {
  const config = {
    startOnLoad: false,
    theme,
    // 'strict' disables click callbacks, javascript: links, event handlers
    // and scripts in labels. Images and https links stay, as in Markdown. The SVG ends up in the host page's Shadow DOM, which does not
    // sandbox scripts, so anything looser is stored XSS for repo writers.
    securityLevel: 'strict',
    // Settings a diagram may not change with %%{init}%% or front matter:
    // Mermaid's defaults plus the ones that carry raw CSS.
    secure: [
      'secure', 'securityLevel', 'startOnLoad', 'maxTextSize', 'suppressErrorRendering', 'maxEdges',
      'themeCSS', 'fontFamily', 'altFontFamily',
    ],
    fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif',
    flowchart: { useMaxWidth: false },
    sequence: { useMaxWidth: false },
  };
  log('iframe mermaid.initialize:', JSON.stringify(config));
  iframeMermaid.initialize(config);
}

/**
 * Inserts the frame and waits for its load event. Older Firefox (130 and ESR of
 * that time) first gives a new frame a temporary document and replaces it a moment
 * later, together with everything already added to it. Other browsers fire the
 * event during appendChild, so they do not wait.
 */
function insertFrame(iframe) {
  const loaded = new Promise((resolve) => {
    iframe.addEventListener('load', resolve, { once: true });
  });
  document.body.appendChild(iframe);
  return withTimeout(loaded, FRAME_TIMEOUT_MS, 'the rendering frame did not open');
}

function getOrCreateRenderIframe() {
  if (renderIframe && renderIframe.parentElement && renderIframe.contentWindow?.mermaid) {
    return Promise.resolve(renderIframe);
  }
  if (renderIframeReady) return renderIframeReady;

  log('creating render iframe');
  renderIframeReady = new Promise((resolve, reject) => {
    const iframe = document.createElement('iframe');
    iframe.style.cssText =
      'position:fixed;left:-9999px;top:0;width:1200px;height:800px;border:none;visibility:hidden';

    insertFrame(iframe).then(() => {
      const iframeDoc = iframe.contentDocument;
      if (!iframeDoc) throw new Error('the rendering frame was removed');

      // Base styles inside iframe — clean environment
      const style = iframeDoc.createElement('style');
      style.textContent =
        'body{margin:0;padding:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;font-size:16px}';
      iframeDoc.head.appendChild(style);

      // The about:blank iframe inherits the page's CSP, so it needs the nonce too.
      return loadLibrary(iframeDoc, 'mermaid-lib', 'mermaid.min.js', 'mermaid');
    }).then(() => {
      const iframeMermaid = iframe.contentWindow?.mermaid;
      if (!iframeMermaid) throw new Error('the rendering frame was removed');
      renderIframe = iframe;
      renderIframeReady = null;
      resolve(iframe);
    }).catch((e) => {
      // Do not ask the server again on every change of the page.
      setTimeout(() => { renderIframeReady = null; }, RETRY_AFTER_MS);
      iframe.remove();
      reject(e);
    });
  });

  return renderIframeReady;
}

/** Called when the page is idle. Does nothing if this page has already asked for Mermaid. */
export function prefetchMermaid() {
  if (renderIframe || renderIframeReady) return;
  if (navigator.connection && navigator.connection.saveData) return;
  prefetchLibrary('mermaid-lib', 'mermaid.min.js');
}

let renderCounter = 0;
let lastDraw = Promise.resolve();
// What is on the page, to draw it again when the page theme changes.
const drawn = new WeakMap();

/** One at a time: the theme is set for the whole frame, so two drawings must not overlap. */
function draw(source, theme) {
  const result = lastDraw.then(() => drawNow(source, theme));
  lastDraw = result.catch(() => {});
  return result;
}

async function drawNow(source, theme) {
  let iframe;
  try {
    // Mermaid uses getBBox() for text measurement, so wait for fonts, but not forever.
    const fonts = withTimeout(Promise.resolve(document.fonts && document.fonts.ready), FONTS_TIMEOUT_MS, 'fonts')
      .catch(() => {});
    // Asked for every diagram: the frame may have been removed in the meantime.
    [iframe] = await Promise.all([getOrCreateRenderIframe(), fonts]);
  } catch (err) {
    throw Object.assign(new Error((err && err.message) || String(err)), { title: 'Mermaid could not be loaded:' });
  }

  const iframeMermaid = iframe.contentWindow?.mermaid;
  const iframeDoc = iframe.contentDocument;
  if (!iframeMermaid || !iframeDoc) throw new Error('the rendering frame was removed');
  const id = `markdownx-mermaid-${++renderCounter}`;
  initialize(iframeMermaid, theme);

  // Render inside the iframe — completely isolated from page CSS
  const renderContainer = iframeDoc.createElement('div');
  iframeDoc.body.appendChild(renderContainer);

  let svg;
  let dark;
  try {
    ({ svg } = await withTimeout(iframeMermaid.render(id, source, renderContainer), RENDER_TIMEOUT_MS, RENDER_TIMEOUT));
    dark = isDarkDiagram(iframeMermaid.mermaidAPI?.getConfig());
  } catch (err) {
    // Mermaid renders one diagram at a time; a stuck one would block the next.
    if (err.message === RENDER_TIMEOUT) {
      iframe.remove();
      renderIframe = null;
      err.title = 'Mermaid error:';
    }
    throw err;
  } finally {
    renderContainer.remove();
  }
  log('render done, svg length =', svg.length);

  // Wide chart types should fill the container width
  const isWideChart = /^\s*(gantt|pie|journey|gitGraph)/i.test(source);
  const svgHost = createSvgHost(svg, PURIFY, isWideChart
    ? 'svg{width:100%;height:auto}'
    : 'svg{max-width:100%;height:auto}', { externalImages: true });  // allowed as in Markdown itself
  if (!svgHost) throw new Error('no diagram was produced');

  // Log SVG attributes for diagnostics
  if (_debug) {
    const svgEl = svgHost.shadowRoot.querySelector('svg');
    if (svgEl) {
      log('SVG attrs — width:', svgEl.getAttribute('width'),
          'height:', svgEl.getAttribute('height'),
          'viewBox:', svgEl.getAttribute('viewBox'));
    }
  }
  return { svgHost, dark };
}

let redrawing = false;
let redrawAgain = false;

/** Draws again the diagrams whose theme no longer fits the page. An open source stays open. */
export async function redrawMermaid() {
  redrawAgain = true;
  if (redrawing) return;
  redrawing = true;
  while (redrawAgain) {
    redrawAgain = false;
    for (const wrapper of document.querySelectorAll('.markdownx-mermaid-diagram')) {
      const old = drawn.get(wrapper);
      if (!old || !wrapper.isConnected) continue;
      const theme = pickTheme(old.themeSetting, old.source);
      if (theme === old.theme) continue;
      try {
        const { svgHost, dark } = await draw(old.source, theme);
        old.svgHost.replaceWith(svgHost);
        wrapper.classList.toggle('markdownx-dark', dark);
        drawn.set(wrapper, { ...old, theme, svgHost });
      } catch (err) {
        log('redraw failed, the old picture stays:', err.message);
      }
    }
  }
  redrawing = false;
}

/** Resolves to true if a block has changed while it was being rendered and needs another pass. */
export async function enhanceMermaid(container, settings) {
  const codeBlocks = container.querySelectorAll(
    'pre > code.language-mermaid, pre > code[class*="language-mermaid"], pre > code[data-language="mermaid"]'
  );

  if (codeBlocks.length === 0) return false;

  const containerInfo = container.tagName + (container.className ? '.' + container.className.split(' ')[0] : '');
  log(`enhanceMermaid: found ${codeBlocks.length} block(s) in <${containerInfo}>`);
  log('enhanceMermaid: document.readyState =', document.readyState);
  log('enhanceMermaid: container dimensions =', container.offsetWidth, 'x', container.offsetHeight);

  const blocks = takeBlocks(codeBlocks, processedBlocks);
  if (blocks.length === 0) return false;

  const themeSetting = (settings && settings.mermaidTheme) || 'default';
  const breathe = createBreather();
  for (const { source, pending } of blocks) {
    await breathe();
    if (!pending.isCurrent()) {
      pending.drop();
      continue;
    }
    log('enhanceMermaid: rendering diagram, source length =', source.length);

    try {
      const theme = pickTheme(themeSetting, source);
      const { svgHost, dark } = await draw(source, theme);
      const wrapper = document.createElement('div');
      wrapper.className = 'markdownx-mermaid-diagram';
      wrapper.appendChild(svgHost);
      wrapper.classList?.toggle('markdownx-dark', dark);
      addSourceToggle(wrapper, source);
      drawn.set(wrapper, { source, themeSetting, theme, svgHost });
      pending.done(wrapper);
    } catch (err) {
      pending.fail(errorBox(err.title || 'Mermaid syntax error:', err));
    }
  }
  redrawMermaid();  // the page theme may have changed in the meantime
  return blocks.some(({ pending }) => pending.needsAnotherPass());
}

function errorBox(title, err) {
  const div = document.createElement('div');
  div.className = 'markdownx-mermaid-error';
  // Both may repeat text of the diagram, so nothing here is parsed as HTML.
  const strong = document.createElement('strong');
  strong.textContent = title;
  const pre = document.createElement('pre');
  pre.textContent = (err && err.message) || String(err);
  div.append(strong, pre);
  return div;
}
