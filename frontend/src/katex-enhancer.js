/**
 * LaTeX/Math renderer using KaTeX.
 * Finds ```math code blocks and $inline$ math expressions,
 * renders them using KaTeX.
 */

import { createBreather } from './utils/breather.js';
import { loadLibrary, loadStylesheet } from './utils/library.js';
import { hasInlineMath, splitInlineMath } from './utils/inline-math.mjs';
import { addSourceToggle } from './utils/source-toggle.js';

const RETRY_AFTER_MS = 30000;

let katexLoading = null;
const processedBlocks = new WeakSet();

function loadKaTeX() {
  if (!katexLoading) {
    // Without its styles KaTeX output is unreadable, so both are needed.
    katexLoading = Promise.all([
      loadLibrary(document, 'katex-lib', 'katex.min.js', 'katex'),
      loadStylesheet(document, 'katex-lib', 'katex.min.css'),
    ]).then(() => window.katex);
    // Try again later, but not on every change of the page.
    katexLoading.catch(() => setTimeout(() => { katexLoading = null; }, RETRY_AFTER_MS));
  }
  return katexLoading;
}

/** Resolves to true if a block has changed in the meantime and needs another pass. */
export async function enhanceMath(container) {
  // Process ```math code blocks
  const codeBlocks = container.querySelectorAll(
    'pre > code.language-math, pre > code[class*="language-math"], pre > code[data-language="math"]'
  );

  let changed = false;
  const breathe = createBreather();
  for (const codeEl of codeBlocks) {
    await breathe();
    const preEl = codeEl.parentElement;
    const source = codeEl.textContent.trim();
    // Bitbucket may have taken the block off the page while we waited.
    if (!preEl || !source || processedBlocks.has(preEl)) continue;
    processedBlocks.add(preEl);

    try {
      const katex = await loadKaTeX();
      if (codeEl.parentElement !== preEl || codeEl.textContent.trim() !== source) {
        processedBlocks.delete(preEl);
        changed = changed || preEl.isConnected;
        continue;
      }
      const wrapper = document.createElement('div');
      wrapper.className = 'markdownx-math-block';
      katex.render(source, wrapper, {
        displayMode: true,
        throwOnError: false,
        // trust must stay off: \href{javascript:...}, \htmlData and
        // \includegraphics are XSS vectors for anyone who can push Markdown.
        trust: false,
      });
      addSourceToggle(wrapper, source);
      preEl.replaceWith(wrapper);
    } catch (err) {
      const errorDiv = document.createElement('div');
      errorDiv.className = 'markdownx-math-error';
      errorDiv.textContent = 'Math rendering error: ' + err.message;
      preEl.after(errorDiv);
    }
  }

  // Process inline math: $...$ and $$...$$ (only in rendered text, not in code blocks)
  const walker = document.createTreeWalker(container, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      // The cheap check first: after rendering, KaTeX alone leaves tens of thousands of text nodes.
      if (!hasInlineMath(node.textContent)) return NodeFilter.FILTER_SKIP;
      // Skip text inside code/pre/script/style elements and already-rendered blocks
      const parent = node.parentElement;
      if (parent && parent.closest('code, pre, script, style, textarea, .markdownx-math-inline, .markdownx-math-block, .katex, .markdownx-mermaid-diagram, .markdownx-plantuml-diagram, .markdownx-pending')) {
        return NodeFilter.FILTER_REJECT;
      }
      return NodeFilter.FILTER_ACCEPT;
    },
  });

  const textNodes = [];
  let node;
  while ((node = walker.nextNode())) {
    textNodes.push(node);
  }

  if (textNodes.length === 0) return changed;
  const katex = await loadKaTeX();

  for (const textNode of textNodes) {
    await breathe();
    if (!textNode.isConnected) continue;
    const parts = splitInlineMath(textNode.textContent);
    if (!parts.some((part) => 'math' in part)) continue;

    const frag = document.createDocumentFragment();
    for (const part of parts) {
      if ('math' in part) {
        // One line may hold thousands of formulas: let the page answer between them.
        await breathe();
        // $$...$$ → display mode, $...$ → inline mode
        const isDisplay = part.display;
        const mathSource = part.math;
        const el = document.createElement(isDisplay ? 'div' : 'span');
        el.className = isDisplay ? 'markdownx-math-block' : 'markdownx-math-inline';
        try {
          katex.render(mathSource, el, {
            displayMode: isDisplay,
            throwOnError: false,
            trust: false,
          });
        } catch {
          el.textContent = isDisplay ? `$$${mathSource}$$` : `$${mathSource}$`;
        }
        frag.appendChild(el);
      } else {
        frag.appendChild(document.createTextNode(part.text));
      }
    }
    if (textNode.isConnected) textNode.replaceWith(frag);
  }
  return changed;
}
