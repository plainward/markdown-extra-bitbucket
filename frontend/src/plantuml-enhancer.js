/**
 * PlantUML diagram renderer.
 * Finds ```plantuml code blocks, sends source to server-side REST API,
 * and replaces with rendered SVG.
 */

import DOMPurify from 'dompurify';
import { takeBlocks } from './utils/pending.js';
import { addSourceToggle } from './utils/source-toggle.js';

function getContextPath() {
  return (typeof AJS !== 'undefined' && AJS.contextPath) ? AJS.contextPath() : '';
}
// The server gives up after 10 seconds.
const REQUEST_TIMEOUT_MS = 30000;
const processedBlocks = new WeakSet();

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

      if (!response.ok) {
        throw new Error(`Server returned ${response.status}`);
      }

      const result = await response.json();

      const wrapper = document.createElement('div');
      wrapper.className = 'markdownx-plantuml-diagram';
      wrapper.innerHTML = sanitizeSvg(result.svg);
      if (!wrapper.querySelector('svg')) throw new Error('the server returned no diagram');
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

function sanitizeSvg(svgString) {
  // PlantUML output embeds user-controlled text and [[links]], so treat it as
  // untrusted: DOMPurify drops scripts, event handlers and javascript: URLs.
  return DOMPurify.sanitize(svgString || '', {
    USE_PROFILES: { svg: true, svgFilters: true },
  });
}
