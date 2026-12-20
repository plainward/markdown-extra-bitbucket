/**
 * MutationObserver wrapper for detecting markdown content changes.
 * Bitbucket DC uses React and dynamically renders content,
 * so we need to observe DOM mutations to catch new markdown containers.
 */

const MARKDOWN_SELECTORS = [
  '.markup-content',            // BB 8.x rendered markdown container
  '.markup-rendered',           // Alternative markdown container
  '.readme-content',            // README display
  '.filebrowser-readme',        // README on filebrowser (browse) page
  '.diff-content-inner',        // PR diff view
  '.file-content',              // File source view
  '.commit-message-rendered',   // Commit messages
  '[data-testid="RenderedContent"]', // Newer BB versions
];

const DIAGRAM_CODE = 'pre > code[class*="language-"], pre > code[data-language]';

export class DomObserver {
  constructor(callback, options = {}) {
    this._callback = callback;
    this._debounceMs = options.debounceMs || 150;
    this._observer = null;
    this._timer = null;
    this._processedNodes = new WeakSet();
    this._t0 = performance.now();
    this._scanCount = 0;
    this._debug = typeof localStorage !== 'undefined' && localStorage.getItem('markdownx-debug') === '1';
  }

  _log(msg, ...args) {
    if (!this._debug) return;
    const elapsed = (performance.now() - this._t0).toFixed(1);
    console.log(`[DomObserver +${elapsed}ms] ${msg}`, ...args);
  }

  start() {
    this._log('start() called, readyState:', document.readyState);
    // Process any existing content immediately
    this._scanExisting();

    // Observe future mutations
    this._observer = new MutationObserver((mutations) => {
      let hasRelevant = false;
      for (const mutation of mutations) {
        // Text put into a code block that was already on the page
        const target = mutation.target.nodeType === Node.ELEMENT_NODE ? mutation.target : mutation.target.parentElement;
        if (target && target.closest(DIAGRAM_CODE)) {
          this._scheduleScan(0);
          return;
        }
        for (const node of mutation.addedNodes) {
          if (node.nodeType !== Node.ELEMENT_NODE) continue;
          if (node.matches(DIAGRAM_CODE) || node.querySelector(DIAGRAM_CODE)) {
            this._scheduleScan(0);  // before the source is painted, if possible
            return;
          }
          hasRelevant = true;
        }
      }
      if (hasRelevant) this._scheduleScan(this._debounceMs);
    });

    this._observer.observe(document.body, {
      childList: true,
      subtree: true,
      characterData: true,
    });
  }

  stop() {
    if (this._observer) {
      this._observer.disconnect();
      this._observer = null;
    }
    if (this._timer) {
      clearTimeout(this._timer);
      this._timer = null;
    }
  }

  // Further changes do not push a planned scan back, so a busy page cannot postpone it forever.
  _scheduleScan(delay) {
    const due = performance.now() + delay;
    if (this._timer) {
      if (this._due <= due) return;
      clearTimeout(this._timer);
    }
    this._due = due;
    this._timer = setTimeout(() => {
      this._timer = null;
      this._scanExisting();
    }, delay);
  }

  _scanExisting() {
    this._scanCount++;
    const selector = MARKDOWN_SELECTORS.join(', ');
    const containers = document.querySelectorAll(selector);
    this._log(`scan #${this._scanCount}: found ${containers.length} containers`);
    for (const container of containers) {
      const tag = container.tagName + '.' + (container.className || '').split(' ')[0];
      const isNew = !this._processedNodes.has(container);
      if (isNew) {
        this._log(`  NEW container: <${tag}>, dims=${container.offsetWidth}x${container.offsetHeight}, children=${container.childElementCount}`);
        this._processedNodes.add(container);
      }
      // Also covers content added later to a container seen before
      this._callback(container);
    }
    // Also scan the entire document for code blocks that might be outside known containers
    this._callback(document.body);
  }
}
