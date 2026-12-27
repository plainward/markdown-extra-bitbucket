import DOMPurify from 'dompurify';
import { cleanCss } from './clean-css.js';

/**
 * Cleans a rendered SVG and puts it into a shadow root, so that Bitbucket's CSS
 * does not change the diagram and the diagram's CSS does not reach the page.
 *
 * Anyone who can push Markdown writes the diagram, so the SVG is untrusted:
 * DOMPurify drops scripts, event handlers and javascript: URLs. The cleaned nodes
 * are inserted as they are, without turning them into text and parsing it again.
 * Inline `contain` keeps anything with a fixed position inside the diagram.
 */
export function createSvgHost(svg, purifyOptions, svgStyle, { externalImages = false } = {}) {
  const host = document.createElement('div');
  host.style.contain = 'paint';
  const shadow = host.attachShadow({ mode: 'open' });
  const style = document.createElement('style');
  style.textContent = `:host{display:block;text-align:center}${svgStyle}`;
  const diagram = DOMPurify.sanitize(svg || '', { ...purifyOptions, RETURN_DOM_FRAGMENT: true });
  for (const el of diagram.querySelectorAll('style')) el.textContent = cleanCss(el.textContent);
  for (const el of diagram.querySelectorAll('[style]')) el.setAttribute('style', cleanCss(el.getAttribute('style')));
  if (!externalImages) {
    // Opening a page must not tell another server about it.
    for (const image of diagram.querySelectorAll('image, feImage')) {
      const link = image.getAttribute('href') || image.getAttributeNS('http://www.w3.org/1999/xlink', 'href') || image.getAttribute('xlink:href') || '';
      if (!/^\s*data:image\//i.test(link)) image.remove();
    }
  }
  shadow.append(style, diagram);
  return shadow.querySelector('svg') ? host : null;
}
