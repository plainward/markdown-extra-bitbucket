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

// Where Bitbucket shows Markdown it has rendered: files and READMEs, descriptions and comments.
// Everywhere else a dollar sign is just a dollar sign: file view, diffs, titles, commit messages.
const RENDERED_MARKDOWN = '.markup-content, .rendered-markup, .markup-rendered, .readme-content, .commit-message-rendered, [data-testid="RenderedContent"]';
// Code, also when it is shown inside Markdown, and what is already rendered. Bitbucket puts
// the lines of a diff, and in Bitbucket 10 of a file, into table cells (.diff-line), not into <pre>.
// The code of a suggested change is in table cells too (.suggestion-line), inside the comment.
const NOT_MATH = 'code, pre, script, style, textarea, .diff-line, .suggestion-line, .CodeMirror, .cm-editor, .markdownx-math-inline, .markdownx-math-block, .katex, .markdownx-mermaid-diagram, .markdownx-plantuml-diagram, .markdownx-pending';

/** The nearest one decides: a comment inside a diff is Markdown, a code line inside a comment is not. */
function mayHoldMath(textNode) {
  const place = textNode.parentElement && textNode.parentElement.closest(`${RENDERED_MARKDOWN}, ${NOT_MATH}`);
  return !!place && !place.matches(NOT_MATH);
}

/** The outermost rendered Markdown in the container, so that no text is searched twice. */
function markdownIn(container) {
  if (container.closest(RENDERED_MARKDOWN)) return [container];
  return [...container.querySelectorAll(RENDERED_MARKDOWN)].filter((el) => !el.parentElement.closest(RENDERED_MARKDOWN));
}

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

  // Process inline math: $...$ and $$...$$ (only in rendered Markdown, not in code)
  const textNodes = [];
  for (const root of markdownIn(container)) {
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
      acceptNode(node) {
        // The cheap check first: after rendering, KaTeX alone leaves tens of thousands of text nodes.
        return hasInlineMath(node.textContent) && mayHoldMath(node) ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP;
      },
    });
    let node;
    while ((node = walker.nextNode())) textNodes.push(node);
  }

  if (textNodes.length === 0) return changed;
  const katex = await loadKaTeX();

  for (const textNode of textNodes) {
    await breathe();
    // Bitbucket may have moved or edited the text while we waited, here and before replacing it.
    if (!textNode.isConnected || !mayHoldMath(textNode)) continue;
    const source = textNode.textContent;
    const parts = splitInlineMath(source);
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
    if (!textNode.isConnected || !mayHoldMath(textNode)) continue;
    if (textNode.textContent === source) textNode.replaceWith(frag);
    else changed = true;
  }
  return changed;
}
