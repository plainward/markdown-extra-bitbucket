import { createScript } from './csp.js';

/* global __MERMAID_HASH__, __KATEX_HASH__ */
// Content hashes of the bundled files, set by vite.config.js.
const HASH = { 'mermaid-lib': __MERMAID_HASH__, 'katex-lib': __KATEX_HASH__ };

function contextPath() {
  return (typeof AJS !== 'undefined' && AJS.contextPath) ? AJS.contextPath() : '';
}

/**
 * Two URLs of one bundled file. Bitbucket sends no caching headers for
 * /download/resources/, so every page view downloads the library again
 * (Mermaid is about 1 MB). The same path under /s/<anything>/_/ is cached for a
 * year, and the content hash makes the URL change together with the file.
 */
export function libraryUrls(module, file) {
  const path = `/download/resources/com.plainward.bitbucket.markdown-extra:${module}/${file}`;
  return [`${contextPath()}/s/${HASH[module]}/_${path}`, contextPath() + path];
}

// Long enough for 1 MB on a slow line. The source is readable long before that (pending.js).
const LOAD_TIMEOUT_MS = 60000;

function loadElement(el, doc, isReady, file) {
  return new Promise((resolve, reject) => {
    const finish = (ok) => {
      clearTimeout(timer);
      el.onload = el.onerror = null;
      if (ok) return resolve();
      el.remove();
      reject(new Error(`cannot load ${file}`));
    };
    const timer = setTimeout(() => finish(false), LOAD_TIMEOUT_MS);
    el.onload = () => finish(isReady());
    el.onerror = () => finish(false);
    doc.head.appendChild(el);
  });
}

/**
 * Loads a bundled script into `doc` and checks that it defined `globalName`.
 * Tries the uncached URL if the cached one fails.
 */
export function loadLibrary(doc, module, file, globalName) {
  const load = (url) => loadElement(createScript(doc, url), doc,
    () => typeof doc.defaultView?.[globalName]?.render === 'function', file);
  const [cached, plain] = libraryUrls(module, file);
  return load(cached).catch(() => load(plain));
}

/** Same for a stylesheet. */
export function loadStylesheet(doc, module, file) {
  const load = (url) => {
    const link = doc.createElement('link');
    link.rel = 'stylesheet';
    link.href = url;
    return loadElement(link, doc, () => true, file);
  };
  const [cached, plain] = libraryUrls(module, file);
  return load(cached).catch(() => load(plain));
}

/**
 * Fetches a library into the browser cache in the background, so that the first
 * diagram a person opens does not wait for it. Lowest priority, nothing is executed.
 */
export function prefetchLibrary(module, file) {
  const link = document.createElement('link');
  link.rel = 'prefetch';
  link.as = 'script';
  link.href = libraryUrls(module, file)[0];
  document.head.appendChild(link);
}
