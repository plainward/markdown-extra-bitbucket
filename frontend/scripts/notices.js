/**
 * Writes the licenses of everything the app contains into META-INF: LICENSE.txt,
 * THIRD-PARTY-NOTICES.txt and licenses/. The list of npm packages comes from the bundle
 * itself. The build stops if a bundled package has no license text.
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '../..');
const MODULES = path.resolve(__dirname, '../node_modules');
const TEXTS = path.join(ROOT, 'licenses');
const META_INF = path.join(ROOT, 'src/main/resources/META-INF');
const LICENSE_FILE = /^(licen[sc]e|copying|notice|thirdpartynotices)([.-]|$)/i;
const NOT_A_TEXT = /\.(m?js|ts|json)$/i;

const read = (file) => fs.readFileSync(file, 'utf8');

function packageDir(file) {
  const match = path.resolve(file).match(/^(.*node_modules[\\/](?:@[^\\/]+[\\/])?[^\\/]+)/);
  return match && match[1];
}

/** Packages which others have built into their own files; only the source maps name them. */
function packagesInside(file) {
  if (!fs.existsSync(`${file}.map`)) return [];
  return JSON.parse(read(`${file}.map`)).sources
    .map((source) => source.match(/\.pnpm\/([^/]+)\/node_modules\/((?:@[^/]+\/)?[^/]+)\//)
      || source.match(/node_modules\/()((?:@[^/]+\/)?[^/]+)\//))
    .filter(Boolean)
    .map(([, folder, name]) => {
      const version = folder.replace(/_.*$/, '').match(/@([^@]+)$/);
      return { name, version: version ? version[1] : '' };
    });
}

/** Texts for packages without a license file, or built into others, are kept in licenses/npm. */
function storedText({ name, version }) {
  const prefix = `${name.replace('/', '_')}@${version}`;
  const file = fs.readdirSync(path.join(TEXTS, 'npm')).find((f) => (version ? f === `${prefix}.txt` : f.startsWith(prefix)));
  return file && read(path.join(TEXTS, 'npm', file));
}

function describe(dir) {
  const { name, version } = JSON.parse(read(path.join(dir, 'package.json')));
  const files = fs.readdirSync(dir).filter((f) => LICENSE_FILE.test(f) && !NOT_A_TEXT.test(f)).sort();
  const text = files.length ? files.map((f) => read(path.join(dir, f)).trim()).join('\n\n') : storedText({ name, version });
  return { name, version, text };
}

function writeNotices(bundledFiles) {
  const found = new Map();
  const add = (p) => found.set(`${p.name}@${p.version}`, p);
  for (const dir of new Set(bundledFiles.map(packageDir).filter(Boolean))) add(describe(dir));
  add(describe(path.join(MODULES, 'katex')));
  add(describe(path.join(MODULES, 'dompurify')));
  for (const file of bundledFiles) {
    for (const p of packagesInside(file)) {
      if (!found.has(`${p.name}@${p.version}`)) add({ ...p, text: storedText(p) });
    }
  }
  const packages = [...found.values()].sort((a, b) => (a.name + a.version < b.name + b.version ? -1 : 1));
  const without = packages.filter((p) => !p.text);
  if (without.length) {
    throw new Error(`No license text for ${without.map((p) => `${p.name}@${p.version}`).join(', ')}: add it to licenses/npm`);
  }

  // The same text is printed once, below the names of all packages it belongs to.
  const byText = new Map();
  for (const p of packages) {
    const text = p.text.replace(/\r/g, '').trim();
    byText.set(text, [...(byText.get(text) || []), `${p.name} ${p.version}`.trim()]);
  }
  const line = '='.repeat(80);
  const notices = [
    'THIRD-PARTY SOFTWARE IN MARKDOWN EXTRA FOR BITBUCKET DATA CENTER',
    '',
    'The app itself is licensed under the Apache License 2.0, see LICENSE.txt.',
    'It contains the software below, each part under its own license.',
    '',
    `${line}\nPLANTUML (plantuml/plantuml.jar)\nThe texts are in licenses/plantuml and licenses.\n${line}`,
    read(path.join(TEXTS, 'plantuml/README.txt')).trim(),
    '',
    `${line}\nKATEX FONTS (static/lib/katex/fonts)\n${line}`,
    'Copyright (c) 2009-2010, Design Science, Inc. (<www.mathjax.org>)',
    'Copyright (c) 2014-2018 Khan Academy (<www.khanacademy.org>)',
    'SIL Open Font License 1.1, see licenses/OFL-1.1.txt. The reserved font names are in the font files.',
    '',
    `${line}\nJAVASCRIPT (Mermaid with everything built into it, KaTeX, DOMPurify)\nDOMPurify is used under the Apache License 2.0.\n${line}`,
    ...[...byText].map(([text, names]) => `\n${names.join('\n')}\n${'-'.repeat(80)}\n${text}\n`),
  ].join('\n');

  fs.mkdirSync(META_INF, { recursive: true });
  fs.writeFileSync(path.join(META_INF, 'THIRD-PARTY-NOTICES.txt'), notices);
  fs.copyFileSync(path.join(ROOT, 'LICENSE'), path.join(META_INF, 'LICENSE.txt'));
  for (const folder of ['', 'plantuml']) {
    const target = path.join(META_INF, 'licenses', folder);
    fs.mkdirSync(target, { recursive: true });
    for (const file of fs.readdirSync(path.join(TEXTS, folder))) {
      if (file.endsWith('.txt')) fs.copyFileSync(path.join(TEXTS, folder, file), path.join(target, file));
    }
  }
  console.log(`  Licenses of ${packages.length} JavaScript packages, PlantUML and the fonts`);
  return packages;
}

module.exports = { writeNotices };
