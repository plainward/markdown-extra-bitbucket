import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const bundle = await build({
  entryPoints: [fileURLToPath(new URL('../src/utils/dark-theme.js', import.meta.url))],
  bundle: true, write: false, format: 'esm',
});
const { isDarkDiagram, isDarkPage, needsLightTheme, pickTheme } =
  await import('data:text/javascript,' + encodeURIComponent(bundle.outputFiles[0].text));

const page = (mode, systemDark = false) => {
  globalThis.document = { documentElement: { getAttribute: (name) => name === 'data-color-mode' ? mode : null } };
  globalThis.window = { matchMedia: () => ({ matches: systemDark }) };
};

test('the page theme comes from Bitbucket, "auto" from the operating system', () => {
  for (const [mode, system, expected] of [
    ['dark', false, true], ['light', true, false], [null, true, false], ['auto', true, true], ['auto', false, false],
  ]) {
    page(mode, system);
    assert.equal(isDarkPage(), expected, `${mode} ${system}`);
  }
});

test('only the Default theme follows a dark page', () => {
  const source = 'graph LR\nA --> B';
  page('dark');
  assert.deepEqual(['default', 'forest', 'neutral', 'dark'].map((s) => pickTheme(s, source)), ['dark', 'forest', 'neutral', 'dark']);
  assert.equal(pickTheme('default', 'graph LR\nA --> B\nstyle A fill:#fff'), 'default');
  page('light');
  assert.deepEqual(['default', 'dark'].map((s) => pickTheme(s, source)), ['default', 'dark']);
});

test('diagrams whose own colours need a light theme are recognised', () => {
  for (const source of [
    'sequenceDiagram\nrect rgb(219, 234, 254)\nA->>B: x\nend', 'sequenceDiagram\nbox Aqua Group\nend',
    'graph LR\nstyle A fill:#fff', 'graph LR; A-->B; classDef x fill:#eee,stroke:#333', 'graph LR\nlinkStyle 0 stroke:#333',
    'graph LR\nclassDef x color:#000', 'C4Context\nUpdateElementStyle(a, $bgColor="white")',
  ]) assert.equal(needsLightTheme(source), true, source);
  for (const source of [
    'graph LR\nA --> B', 'graph LR\nclassDef x fill:#DBEAFE,stroke:#2563EB,color:#1E3A8A,stroke-width:2px',
    'graph LR\nstyle A stroke-width:4px', 'gantt\ntitle Plan', 'sequenceDiagram\nA->>B: rect',
  ]) assert.equal(needsLightTheme(source), false, source);
});

test('the card follows the theme the diagram was really drawn with', () => {
  assert.equal(isDarkDiagram({ theme: 'dark' }), true);
  assert.equal(isDarkDiagram({ theme: 'base', themeVariables: { darkMode: true } }), true);
  for (const config of [{ theme: 'forest', themeVariables: {} }, { theme: 'default' }, undefined]) assert.equal(isDarkDiagram(config), false);
});
