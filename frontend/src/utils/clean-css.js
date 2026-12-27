/**
 * Makes CSS written by a diagram harmless: it must neither style the card around the
 * diagram (:host), which could then cover the page, nor load anything.
 * Mermaid passes some settings into its CSS unchecked, and its own prefixes can be avoided
 * with unfinished strings, so the text is checked no matter where it stands. Without
 * backslashes none of these words can be written in another way.
 */
export function cleanCss(css) {
  return css
    .replace(/\\/g, '')
    .replace(/:+(host|slotted)/gi, ':not(*)')
    .replace(/@(import|font-face|namespace)/gi, '@removed')
    .replace(/url\((?!\s*["']?#)/gi, 'removed(')
    .replace(/(image-set|src|image)\(/gi, 'removed(');
}
