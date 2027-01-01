# MarkdownX — Markdown Extra for Bitbucket

[![License: Apache 2.0](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Bitbucket Data Center](https://img.shields.io/badge/Bitbucket-Data%20Center%208.19%2B-0052cc.svg)](https://www.atlassian.com/software/bitbucket)

Enhanced Markdown rendering for Bitbucket Data Center: **Mermaid** diagrams, **PlantUML** diagrams, and **LaTeX math** (KaTeX) — right in READMEs and rendered Markdown files.

## Features

- **Mermaid diagrams** — 20+ diagram types (flowcharts, sequence, class, state, ER, Gantt, pie, git-graph, mindmap, timeline, C4, Sankey, XY, etc.). Rendered in the browser.
- **PlantUML diagrams** — 15+ UML and non-UML diagram types. Rendered server-side to SVG.
- **LaTeX math** — block (` ```math `) and inline (`$…$`, `$$…$$`) formulas via KaTeX.
- **Mermaid themes** — default / dark / forest / neutral, selectable in plugin admin. Default follows the light or dark theme of Bitbucket.

Tested in the repository README and in the rendered view of a Markdown file. On Bitbucket 10, pull request descriptions and diffs show the diagram source instead of the diagram.

## Requirements

- Bitbucket Data Center **8.19+** (tested on 8.19, 9.6 and 10.5)
- Java 11+ (runtime, provided by Bitbucket)

## Installation

Choose the MarkdownX JAR for your Bitbucket Data Center version.

| Bitbucket Data Center | GitHub release | Download |
| --- | --- | --- |
| 8.19–9.x | [1.0.16](https://github.com/plainward/markdown-extra-bitbucket/releases/tag/v1.0.16) | [markdown-extra-1.0.16.jar](https://github.com/plainward/markdown-extra-bitbucket/releases/download/v1.0.16/markdown-extra-1.0.16.jar) |
| 10.x | [1.0.17](https://github.com/plainward/markdown-extra-bitbucket/releases/tag/v1.0.17) | [markdown-extra-1.0.17-bb10.jar](https://github.com/plainward/markdown-extra-bitbucket/releases/download/v1.0.17/markdown-extra-1.0.17-bb10.jar) |

In Bitbucket, open **Administration → Manage apps → Upload app** and select the JAR.

> **Bitbucket 10.x** requires signed apps by default. The GitHub JARs are unsigned. If your instance requires a signature, use a signed build from Atlassian Marketplace.

## Usage

Just write regular Markdown:

````markdown
```mermaid
sequenceDiagram
    Alice->>Bob: Hi
    Bob-->>Alice: Hi!
```

```plantuml
@startuml
Alice -> Bob : Authentication Request
Bob --> Alice : Authentication Response
@enduml
```

```math
E = mc^2
```

Inline math: $a^2 + b^2 = c^2$.
````

Diagrams render automatically when the file is viewed in Bitbucket.

## Build

```bash
cd frontend && npm install && npm run build && cd ..

export JAVA_HOME=/path/to/jdk21
mvn package -DskipTests
```

`mvn package` also runs the unit tests (drop `-DskipTests`). The resulting JARs are written to `target/markdown-extra-<version>.jar` (Bitbucket 8.x/9.x) and `target/markdown-extra-<version>-bb10.jar` (Bitbucket 10.x).

## Local deploy

After building, upload the JAR to a running Bitbucket via the UPM REST API:

```bash
./deploy.sh [BITBUCKET_URL] [USERNAME] [PASSWORD]
# defaults: http://localhost:7990  admin  admin
```

Or start a clean Bitbucket 8.19 in Docker:

```bash
cd docker
docker compose up -d
./deploy-plugin.sh admin admin    # deploys target/*.jar to localhost:7990
```

For Bitbucket 10.x use `docker-compose.10x.yml` and `deploy-plugin-10x.sh` (runs on `localhost:7991`).

## Architecture

| Layer | Files |
|-------|-------|
| Plugin descriptor | `src/main/resources/atlassian-plugin.xml` |
| Spring scan config | `src/main/resources/META-INF/spring/plugin-context.xml` |
| REST (settings, PlantUML) | `src/main/java/com/plainward/bitbucket/markdownx/rest/` |
| Services (settings, PlantUML render) | `src/main/java/com/plainward/bitbucket/markdownx/service/` |
| Admin page (servlet, SYS_ADMIN only) | `src/main/java/com/plainward/bitbucket/markdownx/servlet/`, `src/main/resources/templates/admin.html` |
| Frontend orchestrator | `frontend/src/markdown-enhancer.js` |
| Mermaid (iframe + Shadow DOM) | `frontend/src/mermaid-enhancer.js` |
| PlantUML (REST → SVG) | `frontend/src/plantuml-enhancer.js` |
| LaTeX (KaTeX) | `frontend/src/katex-enhancer.js` |
| MutationObserver | `frontend/src/utils/dom-observer.js` |

How rendering works in Bitbucket

- **Mermaid renders inside a hidden `<iframe>`, then mounts into a Shadow DOM.** Bitbucket loads different CSS bundles per page context (`filebrowser` vs `fileContent`), and the page CSS corrupts Mermaid's `getBBox()` text measurements if it renders in an offscreen container on the host page. An iframe gives it a clean document.
- **Rendering is locked down against stored XSS.** Anyone who can push Markdown controls the diagram source, so Mermaid runs with `securityLevel: 'strict'`, KaTeX with `trust: false`, and both Mermaid and PlantUML SVG are passed through DOMPurify and shown in a shadow root. PlantUML runs in its `SANDBOX` security profile (no file or URL includes).
- **PlantUML never runs inside Bitbucket.** A diagram of a few dozen characters can use up any amount of memory, so each one is drawn by a Java process of its own: 256 MB of heap, 10 seconds, an empty environment, at most two at a time and one per user. When such a process runs out of memory or time, only that diagram fails. New diagrams of one user may take 60 seconds in five minutes on each node; the administrator can set 10 to 600.
- **PlantUML diagrams can be ready before you open a README.** After a push, merge or browser edit, MarkdownX renders up to 30 diagrams from up to 20 changed Markdown files in the background. Requests from readers take priority. Cluster nodes can reuse diagrams stored in `shared/markdownx/plantuml` across restarts. Diagrams that are missing from the cache render on demand.
- **PlantUML needs free memory on the server.** A diagram is drawn only if there is room for it even when Bitbucket grows to its full size (`-Xmx`) at the same moment, plus 1 GB. For a Bitbucket with a 3 GB heap that is about 5 GB of free memory right after Bitbucket starts, and 4 GB for a 2 GB heap. Otherwise the page shows the source and the reason, and the settings page shows the numbers. The check needs Linux. Where the free memory cannot be determined, PlantUML does not draw.
- **A reverse proxy must pass `Content-Length` on.** Requests that change something or draw a diagram are refused with 411 without it, because their size would be known only after reading them. Browsers always send it, and nginx and Apache pass it on by default.
- **On servers with fewer than four processors one diagram is drawn at a time.** If several people keep it busy with slow diagrams, others may be asked to try again.
- **Built JS is named `*-min.js` to bypass the AMPS YUI Compressor.** The compressor is ES3-only and silently destroys the ES6+ output from Vite; AMPS skips any filename with the `-min` suffix.

## Development

### Bundled docker compose

```bash
cd docker
docker compose up -d       # Bitbucket 8.19 on http://localhost:7990
# or
docker compose -f docker-compose.10x.yml up -d   # Bitbucket 10.x on :7991
```

Default credentials after first-run setup: `admin` / `admin` (configure during Bitbucket onboarding). Edit `docker/.env` to pick a different Bitbucket patch version.

### Debug logging in the browser

```js
localStorage.setItem('markdownx-debug', '1');  // enable, then reload
localStorage.removeItem('markdownx-debug');    // disable
```

### Test URLs (local Bitbucket on 8.x)

- File browser: `http://localhost:7990/projects/TEST/repos/test-markdown/browse?at=main`
- File view: `http://localhost:7990/projects/TEST/repos/test-markdown/browse/README.md?at=main`
- Admin: Bitbucket **Administration → Add-ons → MarkdownX Admin** (or open `http://localhost:7990/plugins/servlet/markdownx/admin` directly, or click **Configure** in Manage apps)

## Compatibility

| Bitbucket DC | Status |
|--------------|--------|
| 8.x (8.19+)  | Tested — default JAR |
| 9.x          | Tested on 9.6 — default JAR |
| 10.x         | Tested on 10.5 — `-bb10` JAR |

See [docker/COMPAT-TESTING.md](docker/COMPAT-TESTING.md) for the verification matrix.

## Contributing

Contributions welcome — see [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

Please report vulnerabilities privately — see [SECURITY.md](SECURITY.md).

## License

Apache License 2.0. See [LICENSE](LICENSE).

The app contains PlantUML (`plantuml-asl`, Apache-2.0), Mermaid (MIT), KaTeX (MIT) with its fonts (OFL-1.1) and DOMPurify (Apache-2.0 / MPL-2.0). These contain further software under licenses of their own. The full list with all texts is in every JAR: `META-INF/THIRD-PARTY-NOTICES.txt` and `META-INF/licenses`. The build writes it (`frontend/scripts/notices.js`) and stops if a bundled npm package has no license text.

The PlantUML file is the published one without its parts under the GPL and LGPL, those without a clear license and those of no use here; see [licenses/plantuml/README.txt](licenses/plantuml/README.txt).
