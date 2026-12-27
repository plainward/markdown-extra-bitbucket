/** Bitbucket marks its theme on <html>; "auto" follows the operating system. */
export function isDarkPage() {
  const mode = document.documentElement?.getAttribute('data-color-mode');
  if (mode === 'auto') return !!window.matchMedia?.('(prefers-color-scheme: dark)').matches;
  return mode === 'dark';
}

/**
 * True if the diagram sets colours that count on a light theme: a light fill without
 * a text colour, a coloured line, a coloured block. On a dark theme its labels could
 * disappear. A fill together with its text colour is readable on both.
 */
export function needsLightTheme(source) {
  return source.split(/[\n;]/).some((line) => {
    if (/^\s*(rect|box)\s+(#|rgba?\(|hsla?\(|[a-z]+\b)/i.test(line)) return true;
    if (/\$(bg|font|border|line|text)Color\b/i.test(line)) return true;
    const fill = /\bfill\s*:/i.test(line);
    const text = /(^|[^-\w])color\s*[:=]/i.test(line);
    if (fill || text) return !(fill && text);
    return /\bstroke\s*:/i.test(line);
  });
}

/** The theme to draw with. Only Default follows the page: the others are the administrator's choice. */
export function pickTheme(setting, source) {
  return setting === 'default' && isDarkPage() && !needsLightTheme(source) ? 'dark' : setting;
}

/** True if Mermaid drew light text, also when the diagram itself has chosen the theme. */
export function isDarkDiagram(config) {
  return /dark/.test(config?.theme || '') || config?.themeVariables?.darkMode === true;
}

/** Calls back when the user switches the theme of Bitbucket, or of the system if Bitbucket follows it. */
export function onPageThemeChange(callback) {
  new MutationObserver(callback).observe(document.documentElement, { attributes: true, attributeFilter: ['data-color-mode'] });
  window.matchMedia?.('(prefers-color-scheme: dark)').addEventListener?.('change', callback);
}
