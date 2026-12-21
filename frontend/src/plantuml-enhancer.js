/**
 * PlantUML diagram renderer.
 * Finds ```plantuml code blocks, sends source to server-side REST API,
 * and replaces with rendered SVG.
 */

import { takeBlocks } from './utils/pending.js';
import { addSourceToggle } from './utils/source-toggle.js';
import { createSvgHost } from './utils/svg-host.js';

function getContextPath() {
  return (typeof AJS !== 'undefined' && AJS.contextPath) ? AJS.contextPath() : '';
}
// The server gives up after 10 seconds.
const REQUEST_TIMEOUT_MS = 30000;
// The server takes a few diagrams per user at a time. With several tabs open it may ask to wait.
const BUSY_RETRY_MS = [1000, 2000, 4000];
// PlantUML sets colours and sizes with attributes, so its SVG needs no <style>.
const PURIFY = {
  USE_PROFILES: { svg: true, svgFilters: true },
  FORBID_TAGS: ['style'],
};

const processedBlocks = new WeakSet();

async function render(source) {
  for (let attempt = 0; ; attempt++) {
    const response = await fetch(getContextPath() + '/rest/markdownx/1.0/plantuml/render', {
      method: 'POST',
      credentials: 'same-origin',
      signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
      headers: {
        'Content-Type': 'application/json',
        'Accept': 'application/json',
      },
      body: JSON.stringify({ source }),
    });
    if (response.ok) return (await response.json()).svg;
    if (response.status !== 503 || attempt >= BUSY_RETRY_MS.length) {
      // The server says in plain words why it did not draw the diagram.
      const reason = await response.json().then((r) => r.error, () => null);
      throw new Error(reason || `Server returned ${response.status}`);
    }
    await new Promise((resolve) => setTimeout(resolve, BUSY_RETRY_MS[attempt]));
  }
}

/** Resolves to true if a block has changed while it was being rendered and needs another pass. */
export async function enhancePlantUml(container) {
  const codeBlocks = container.querySelectorAll(
    'pre > code.language-plantuml, pre > code[class*="language-plantuml"], pre > code[data-language="plantuml"]'
  );

  if (codeBlocks.length === 0) return false;

  const blocks = takeBlocks(codeBlocks, processedBlocks);

  // One request at a time: the server has a small pool and answers 503 when its queue is full.
  for (const { source, pending } of blocks) {
    if (!pending.isCurrent()) {
      pending.drop();
      continue;
    }
    try {
      const svgHost = createSvgHost(await render(source), PURIFY, 'svg{max-width:100%;height:auto}');
      if (!svgHost) throw new Error('the server returned no diagram');

      const wrapper = document.createElement('div');
      wrapper.className = 'markdownx-plantuml-diagram';
      wrapper.appendChild(svgHost);
      addSourceToggle(wrapper, source);

      pending.done(wrapper);
    } catch (err) {
      const errorDiv = document.createElement('div');
      errorDiv.className = 'markdownx-plantuml-error';
      errorDiv.innerHTML = `<strong>PlantUML error:</strong> ${escapeHtml(err.message)}`;
      pending.fail(errorDiv);
    }
  }
  return blocks.some(({ pending }) => pending.needsAnotherPass());
}

function escapeHtml(str) {
  const div = document.createElement('div');
  div.textContent = str;
  return div.innerHTML;
}
