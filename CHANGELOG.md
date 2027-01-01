# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.17] — 2027-01-01

Bitbucket Data Center 10.x build of 1.0.16 (`markdown-extra-1.0.17-bb10.jar`). Both builds include the same PlantUML rendering and cache improvements.

## [1.0.16] — 2027-01-01

For Bitbucket Data Center 8.19–9.x (`markdown-extra-1.0.16.jar`).

### Added

- MarkdownX prepares PlantUML diagrams in the background after a push, merge or browser edit. Each push can prepare up to 30 diagrams from 20 changed Markdown files of up to 1 MiB each. Requests from readers take priority. Other diagrams render on demand.
- Cluster nodes can reuse rendered diagrams across restarts. The cache in `shared/markdownx/plantuml` holds about 256 MiB or 20,000 diagrams. Cleanup removes entries unused for 30 days. If the shared home is unavailable, MarkdownX can still render diagrams on demand.

### Changed

- Cached diagrams that use the current date, time, random values or a Gantt chart’s today marker expire after five minutes. MarkdownX renders them again on the next request.

## [1.0.15] — 2026-12-28

Same code as 1.0.14, built for Bitbucket 10 (`markdown-extra-1.0.15-bb10.jar`).

## [1.0.14] — 2026-12-28

For Bitbucket 8.19–9.x.

### Fixed

- Shell variables such as `"$ADMIN_USR:$ADMIN_PSW"` were shown as math in diffs, suggested changes, commits, titles and, on Bitbucket 10, in the file view. Inline `$…$` is now rendered only in Markdown: files, READMEs, descriptions and comments ([#2](https://github.com/plainward/markdown-extra-bitbucket/issues/2)).
- A text that Bitbucket moved or edited while KaTeX was loading could be replaced by its old formula.

## [1.0.13] — 2026-12-27

Same code as 1.0.12, built for Bitbucket 10 (`markdown-extra-1.0.13-bb10.jar`).

## [1.0.12] — 2026-12-27

For Bitbucket 8.19–9.x.

### Added

- The licenses of the app and of all software inside it are in the JAR: `META-INF/LICENSE.txt`, `META-INF/THIRD-PARTY-NOTICES.txt` and `META-INF/licenses`.

### Removed

- Parts of PlantUML under the GPL or LGPL, or without a clear license: ditaa diagrams, the theme `sunlust` and the libraries `adaml`, `classy`, `classy-c4`, `cloudogu`, `edgy`, `elastic`, `gcp`, `ibm`, `osa` and `osa2`. The PDF writer and the Windows build of Graphviz, which the app never used, are gone too.

## [1.0.11] — 2026-12-27

Same code as 1.0.10, built for Bitbucket 10 (`markdown-extra-1.0.11-bb10.jar`).

## [1.0.10] — 2026-12-27

For Bitbucket 8.19–9.x.

### Added

- On a dark Bitbucket page, Mermaid diagrams are drawn in dark colours on a dark card when the theme setting is Default. A diagram that sets colours of its own which would be hard to read there stays on the light card. Switching the theme redraws the diagrams without reloading the page.

### Security

- One user can ask for at most six PlantUML diagrams at the same time, also when the pictures are already in the cache. The next ones are answered with 503, and the page asks again.
- New PlantUML diagrams of one user may take 60 seconds in five minutes on each node, so nobody can keep the renderer busy with one slow diagram after another. The administrator can set 10 to 600 seconds on the settings page. Pictures already in the cache do not count.
- Requests without a signed-in user, other than reading the settings, are refused before their body is parsed.
- A Mermaid diagram could leave its card and cover the Bitbucket page: Mermaid passes some settings of packet and radar diagrams into its CSS unchecked. The CSS of every diagram is now cleaned, so it cannot style the card, import styles or load files.
- The title of a Mermaid error is shown as text, never as HTML.

### Fixed

- A diagram that used up its memory is tried again after five minutes, like one that took too long.
- With the Dark theme chosen in the settings, or in the diagram itself, the labels were almost invisible on the light card. The card is now dark too.

## [1.0.9] — 2026-12-21

Same code as 1.0.8. Atlassian Marketplace needs a unique version number per build, so the Bitbucket 10 JAR is released as 1.0.9 (`markdown-extra-1.0.9-bb10.jar`); Bitbucket 8.19–9.x stays on 1.0.8.

## [1.0.8] — 2026-12-21

### Security

- PlantUML runs in a Java process of its own instead of inside Bitbucket. Before, a diagram of a few dozen characters could use up the memory of the whole server. The process has 256 MB of heap and 10 seconds; at most two run at a time, one per user; the picture may have up to 5 MB.
- Before a diagram is drawn, the app checks that the server has enough free memory for it and for Bitbucket at its full size. If not, the page shows the source and says why, and the settings page shows the numbers. The same if the server's memory limits cannot be read.
- A diagram that took too long is tried again after five minutes.
- Requests to the app's REST API larger than 400 KB, without a `Content-Length`, or with a `Transfer-Encoding`, are refused before they are read.
- A diagram that PlantUML cannot turn into an SVG does not affect the diagrams of other users. `@@@format` is refused.
- If the app's settings cannot be read, nothing is rendered, so what an administrator has turned off stays off.
- The finished Mermaid SVG is cleaned with DOMPurify before it is shown. Diagrams can no longer set `themeCSS` and fonts.
- PlantUML diagrams are shown in a shadow root, so their styles cannot affect the page.
- Internal error messages are no longer sent to the browser.
- Docker files for local testing listen on 127.0.0.1 only.
- Updated bundled libraries with known vulnerabilities: Mermaid 11.12.3 → 11.17.2, DOMPurify 3.4.16 → 3.5.1, KaTeX 0.16.28 → 0.16.47, PlantUML 1.2024.8 → 1.2026.10 (GHSA-hrvf-g648-rf3m).
- Mermaid is now bundled from source, so it uses the same DOMPurify 3.5.1. The ready-made Mermaid file carries an older copy.
- Known and not fixed: a low-severity KaTeX advisory (GHSA-238p-pmpm-9mq7, fixed in 0.18.2). It needs an existing prototype pollution on the page. MarkdownX renders with `trust: false`.

### Changed

- The source code moved from GitHub to Bitbucket: https://bitbucket.org/plainward/markdown-extra
- Mermaid and KaTeX are cached by the browser. Before, every page view downloaded them again (Mermaid is about 1 MB).
- On repository, file, commit and pull request pages Mermaid is fetched into the browser cache in the background, so the first diagram opens faster. Skipped if Mermaid is turned off or the browser is set to save data.
- A placeholder is shown while a diagram is being rendered, instead of its raw source. If rendering takes longer than 15 seconds, the source is shown again.
- Within a Markdown document, Mermaid, PlantUML and math render side by side. Math and PlantUML do not wait for Mermaid.
- New logo. The vendor name is now SIA Plainward.

### Fixed

- A document with hundreds of diagrams or formulas, or a line with thousands of formulas, no longer freezes the page while it is being drawn.
- Turning PlantUML off now also stops the server-side renderer, not only the pages.
- Features that an administrator has turned off stay off for anonymous visitors of public repositories.
- Mermaid diagrams were not drawn in older Firefox versions (seen in Firefox 130).
- Settings page: the script moved out of the page into its own file. Bitbucket 10 reports inline scripts as a Content Security Policy violation and would stop the page from working once it starts blocking them.
- If Mermaid could not be loaded, PlantUML and math on the same page did not render either. Now they do, and the Mermaid source stays readable with an error under it.
- Dollar signs inside PlantUML diagrams and highlighted code are no longer treated as math.
- A paragraph that consists of a single inline formula is rendered.
- If Bitbucket moves or changes a diagram block while it is being rendered, the current content is shown.
- A server or library that does not answer no longer blocks the other diagrams on the page.
- If Bitbucket removes a math block while KaTeX is loading, the other formulas are still rendered.
- The same PlantUML diagram requested twice at once is drawn once.
- A picture is not kept if PlantUML did not receive the whole diagram.
- The memory check reads container limits more carefully: mount points with spaces, cache counters read a moment apart, and options that a Java program receives after its name.
- Settings page: if the settings cannot be read, it shows an error instead of a form with everything off.

## [1.0.7] — 2026-10-25

Same code as 1.0.6. Atlassian Marketplace needs a unique version number per build, so the Bitbucket 10 JAR is released as 1.0.7 (`markdown-extra-1.0.7-bb10.jar`); Bitbucket 8.19–9.x stays on 1.0.6.

## [1.0.6] — 2026-10-25

### Added

- **Copy** button next to **View source** on Mermaid and PlantUML diagrams and block math. Works on Bitbucket served over plain HTTP too.

## [1.0.5] — 2026-10-25

Same code as 1.0.4. Atlassian Marketplace needs a unique version number per build, so the Bitbucket 10 JAR is released as 1.0.5 (`markdown-extra-1.0.5-bb10.jar`); Bitbucket 8.19–9.x stays on 1.0.4.

## [1.0.4] — 2026-10-25

### Added

- PlantUML diagrams and block math (```math) get the same **View source** button as Mermaid diagrams: hover the block, click to show or hide the original source.

## [1.0.3] — 2026-10-21

Same code as 1.0.2. Atlassian Marketplace needs a unique version number per build, so the Bitbucket 10 JAR is released as 1.0.3 (`markdown-extra-1.0.3-bb10.jar`); Bitbucket 8.19–9.x stays on 1.0.2.

## [1.0.2] — 2026-10-21

### Security

- Mermaid now renders with `securityLevel: 'strict'` (was `'loose'`), which disables click callbacks, `javascript:` links and raw HTML labels. Previously any repository writer could embed script in a diagram.
- KaTeX block math now renders with `trust: false`. `\href{javascript:...}`, `\htmlData` and friends are shown as plain text instead of producing live links.
- PlantUML SVG is sanitized with DOMPurify instead of a hand-written attribute blocklist that missed most event handlers and `javascript:` links.
- The admin page is now served by a servlet that requires `SYS_ADMIN` (anonymous users are sent to login) instead of a public static download resource.
- PlantUML rendering has a 10 s timeout and a bounded worker pool; when the queue is full, `/plantuml/render` returns `503`.
- The PlantUML `SANDBOX` security profile is pinned inside the plugin without leaving `PLANTUML_SECURITY_PROFILE` set JVM-wide.

### Changed

- Bundled PlantUML switched to the Apache-2.0 licensed `plantuml-asl` artifact (was the GPL-3.0 `plantuml` artifact).
- Admin page moved to `/plugins/servlet/markdownx/admin`; the **Configure** button in Manage apps now opens it.

### Fixed

- Bitbucket 10 Content Security Policy: Mermaid and KaTeX were loaded from `/download/resources/` without the page nonce, which Bitbucket 10's `script-src` rejects (currently reported, blocked once enforced). Injected scripts now carry the page's CSP nonce, including inside the Mermaid render iframe.
- The i18n bundle was never registered, so the admin menu showed the raw key `markdownx.admin.label`.
- `POST /plantuml/render` with an empty body returned `500` instead of `400`.
- Removed the unconditional console log on every page load.
- PlantUML class, component and state diagrams showed "Cannot find Graphviz" on servers without Graphviz (the usual case). PlantUML now uses its built-in Smetana layout unless the diagram sets `!pragma layout` itself.
- Prices such as "$5 and $10" were rendered as inline math. Inline `$...$` now follows the Pandoc rule: no space after the opening `$`, no space before the closing `$`, no digit right after it.

### Known issues

- Mermaid, PlantUML and math are rendered on repository pages and in the file browser only. Pull request descriptions and diffs show the source.

### Build

- Live test workflow: Bitbucket 8.19.28, 9.6.3 and 10.2.1 in Docker, plugin installed through UPM, Playwright smoke test (rendering, XSS, permissions, i18n, CSP, log scan).

- Unit tests (JUnit 5 + Mockito) for the PlantUML service, settings service and admin servlet.
- GitHub Actions build workflow.
- Frontend install uses `npm ci`.

## [1.0.1] — 2026-05-10

### Added

- **Bitbucket Data Center 10.x support** via secondary `-bb10.jar` artifact with `javax.*` rewritten to `jakarta.*` (Apache Tomcat `jakartaee-migration` 1.0.8). Single source tree, both JARs produced by `mvn package`.
- Cross-version Docker test infrastructure: `docker-compose.8x.yml`, `docker-compose.9x.yml` (Bitbucket 8.19.28 and 9.6.3) plus matching UPM upload scripts.
- `docker/COMPAT-TESTING.md` documenting the verification matrix.

### Security

- `PlantUmlRestController.@POST /render` now requires authentication (`isAuthenticated()`) before invoking the PlantUML renderer. Closes an unauthenticated DoS vector.

### Compatibility

- Default JAR: Bitbucket Data Center 8.0 – 9.99
- `-bb10` JAR: Bitbucket Data Center 10.0 and above

[1.0.1]: https://bitbucket.org/plainward/markdown-extra/src/v1.0.1

## [1.0.0] — 2026-04-19

Initial open source release under Apache License 2.0.

### Features

- Mermaid diagram rendering (client-side, 20+ diagram types, 4 themes) inside file view, file browser, pull request descriptions and diffs, commits, and compare views.
- PlantUML diagram rendering (server-side to SVG).
- LaTeX math rendering via KaTeX — block (` ```math `) and inline (`$…$`, `$$…$$`).
- Plugin admin SPA reachable from Bitbucket **Administration → Add-ons → MarkdownX Admin**, with per-feature toggles (Mermaid / PlantUML / LaTeX math) and Mermaid theme selector.
- Bundled docker compose environments for Bitbucket Data Center 8.19 and 10.x with UPM auto-upload helper scripts.

### Compatibility

- Bitbucket Data Center 8.19+ (tested). Targets 9.x and 10.x.
- Java 11+ at runtime (provided by Bitbucket).

[1.0.0]: https://bitbucket.org/plainward/markdown-extra/src/v1.0.0
