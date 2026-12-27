import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const bundle = await build({
  entryPoints: [fileURLToPath(new URL('../src/utils/clean-css.js', import.meta.url))],
  bundle: true, write: false, format: 'esm',
});
const { cleanCss } = await import('data:text/javascript,' + encodeURIComponent(bundle.outputFiles[0].text));

test('css of a diagram: nothing styles the card or loads a file', () => {
  for (const css of [
    'a{x:"\n;}:host{position:fixed}', ':HOST(.a){x:y}', ':ho\\73t{x:y}', ':\\68 ost{x:y}', '::slotted(a){x:y}',
    '@import "http://a.invalid/x";', '@\\69mport url(//a.invalid);', '@FONT-FACE{src:url("http://a.invalid")}',
    'a{fill:url(http://a.invalid)}', 'a{fill:URL( "//a.invalid")}', 'a{fill:u\\72l(//a.invalid)}',
    'a{background:-webkit-image-set("//a.invalid" 1x)}',
  ]) {
    assert.doesNotMatch(cleanCss(css), /:+host|slotted|@import|@font-face|url\(|image-set\(|\\/i, css);
  }
});

test('css of a diagram: what Mermaid itself writes stays the same', () => {
  const css = '#a .node rect{fill:#ECECFF;stroke:hsl(1, 2%, 3%);}#a .m{marker-end:url(#end);filter:drop-shadow(1px 1px 2px red);}'
    + '#a .x{filter:url("#shadow");font-family:"trebuchet ms",verdana;}@keyframes dash{to{stroke-dashoffset:0;}}';
  assert.equal(cleanCss(css), css);
});
