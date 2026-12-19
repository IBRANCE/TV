<p align="center">
  <img src="client/brand/logo.svg" width="96" height="96" alt="TV" />
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <a href="https://ibrance.github.io/TV/">Docs site</a>
  ·
  <a href="docs/00-目录索引.md">Dev Docs</a>
  ·
  <a href="https://github.com/IBRANCE/TV/releases">Downloads</a>
  ·
  <a href="https://github.com/IBRANCE/TV/issues">Issues</a>
</p>

<p align="center">
  <a href="https://github.com/IBRANCE/TV/releases/latest"><img src="https://img.shields.io/github/v/release/IBRANCE/TV?label=release" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--only-blue" alt="License" /></a>
  <img src="https://img.shields.io/badge/platform-Linux%20x86__64-lightgrey" alt="Platform" />
</p>

# TV

> **⚠️ AI end-to-end development notice**
> Code, documentation, tests and releases in this project are developed with AI end-to-end involvement and may contain changes that were not reviewed line by line by a human. Back up your data and verify in a test environment before upgrading production use.

A **Linux desktop media client**: a Tauri 2 shell, a bundled Vue frontend, and a set of local plugin processes. The backend loads third-party content sources, aggregates search, proxies playback and transcodes. The repository ships no site configs, spider jars or third-party tokens.

**Host and sources are separate**: the client provides the host capabilities — search, playback, library, danmaku, live TV and podcasts. You import your own site list and crawler pack, so switching sources never means switching clients. Favorites, progress, history and settings stay on your machine; there is no account system.

> **This project ships no content sources. You are responsible for the compliance of what you import.**

<p align="center">
  <img src="site/docs/public/screenshots/home.webp" alt="TV home: category bar and poster wall" width="270" />
  <img src="site/docs/public/screenshots/detail.webp" alt="TV detail page: sources, episodes and synopsis" width="270" />
  <img src="site/docs/public/screenshots/play.webp" alt="TV player: danmaku and episode controls" width="270" />
</p>

<p align="center"><sub>Screenshots are taken from the running app; posters and video frames remain the property of their respective rights holders and are shown only to illustrate the interface.</sub></p>

```
Tauri 2 shell (WebView, bundled Vue frontend)
   └─ local plugins (started with the app)
        ├─ apiserver (JVM host, 127.0.0.1:9979)
        ├─ drpy / pyrt (JS / Python source runtimes)
        ├─ danmu-api (danmaku aggregator, optional)
        ├─ node (drpy / danmaku dependency)
        └─ ffmpeg (transcoding, optional)
              └─ source pack (config.all.json + crawler pack, user-provided)
```

The version number is in [`client/package.json`](client/package.json).

---

## Features

| Area | Capability |
|---|---|
| Browse & search | Home recommendations, categories, detail pages, aggregated search, search history, favorites |
| Playback | HLS/DASH, parse-based playback, manual/auto line switching, resume, speed, intro/outro skip, subtitles, PiP, DLNA / in-app casting, on-the-fly remux |
| Danmaku | Multi-source fallback (iQiyi / Tencent / danmu_api / aggregator), block/density/opacity controls |
| Live | Site live lists + IPTV m3u/txt; HTTP-FLV passthrough with HLS transcode fallback; dead-channel skip |
| Podcasts | RSS / Atom subscriptions, episode lists, persistent player that keeps playing across pages, listening progress |
| Library & cache | WebDAV / SMB / local library, poster scraping; per-episode or whole-season offline cache, resumable |
| Sources | CatVod / Fongmi spider jars, drpy `.js`, `.py`, Apple CMS, multi-repo index, `/config.json`; site health and disable |
| Netdisk | Quark / UC login (paste cookie or scan QR); playback through a Java segment proxy |
| AI & automation | Built-in AI assistant (search / playback / diagnostics, 16 semantic tools); desktop MCP (18 `pc_*` + 13 `tv_*` tools) for scripts and external agents |
| Settings & data | Appearance / network / danmaku / playback / search / maintenance; local storage, export backup, WebDAV snapshot sync |
| Diagnostics | Site failure attribution, traces/metrics, logs, one-click diagnostic bundle |

Known limits:

- **Platform**: only Linux x86_64 desktop is published; there are no Windows / macOS / TV packages.
- Many playback URLs are IP-bound and expire within minutes.
- Upstream sources fail often; line switching is manual.
- `type: 0` sources need browser-side sniffing; the desktop app only approximates them.
- Quality selection is only offered on the playback-failure screen.
- The Linux build does not bundle a JRE; **Java 21+** is required to run apiserver.
- Public builds do not include the Guard support pack. Encrypted Guard sources will report "source unavailable in the current build" and do not affect other sources.

---

## Install

Requirements: **Linux x86_64** and **Java 21+** (`java -version`).

1. Download the package for your system from [Releases](https://github.com/IBRANCE/TV/releases):
   - Debian / Ubuntu: `TV_<version>_amd64.deb`
   - Arch / Omarchy: `tv-<version>-1-x86_64.pkg.tar.zst`
2. Install and launch:

   ```bash
   # Debian / Ubuntu
   sudo apt install ./TV_<version>_amd64.deb

   # Arch / Omarchy
   sudo pacman -U ./tv-<version>-1-x86_64.pkg.tar.zst

   tv-player
   ```

3. The package contains only the shell. Open **Settings → Local plugins** and click "Fill official source" (published with each Release, not preconfigured), then download "影视后端" plus the runtimes you need. You can also add your own `packages.json`; without a server, use "Paste JSON" + "Import local package".
4. Open **Settings → Search & Sources** and import your own source pack: [Import a source pack](site/docs/guide/source-pack.md).

Upgrades: install the newer deb / pacman package over the old one; the data directory is preserved. The in-app updater has been removed; plugins are updated separately under "Local plugins".

---

## Data and backup

| Content | Location |
|---|---|
| Settings, favorites, history, library index, logs | `~/.local/share/com.tv.player/data/` |
| Local plugins | `~/.local/share/com.tv.player/plugins/` |
| Plugin source token (optional) | `~/.local/share/com.tv.player/plugin-token.txt` |

Uninstalling the app **does not** delete the data directory. Back it up before upgrading or migrating:

```bash
cp -a ~/.local/share/com.tv.player/data ~/tv-data-backup
```

For backup scope, restore steps, and how WebDAV "snapshot sync" differs from a full directory backup, see [Backup & restore](site/docs/guide/backup.md) (Chinese).

---

## Build from source

Requirements:

- Node 22+, pnpm 11 (`pnpm@11.9.0`)
- Rust stable
- JDK 21+ (`server/build-plugin-linux.sh` compiles with `--release 21`)
- Python 3 (the pyrt plugin and validation tools use the system `python3`; no interpreter is bundled)
- Tauri 2 Linux dependencies (Debian/Ubuntu: `libwebkit2gtk-4.1-dev`, `libayatana-appindicator3-dev`, `librsvg2-dev`, `patchelf`, `build-essential`)

```bash
cd client && pnpm install
bash client/apps/desktop/build-linux.sh          # web + apiserver plugin + deb
bash deploy/scripts/build-arch-pkg.sh            # Arch/Omarchy pacman package (Arch hosts only)
bash deploy/scripts/build-plugins-linux.sh       # optional: other plugins
```

Artifacts:

- Package: `client/apps/desktop/src-tauri/target/x86_64-unknown-linux-gnu/release/bundle/deb/*.deb`
- Arch package: `release/v<version>/tv-<version>-1-x86_64.pkg.tar.zst`
- Plugins: `server/build/plugins/<id>/`
- Plugin index: `bash server/build-release-linux.sh -o release/v<version>`

Version bumps go through `deploy/scripts/bump-version.sh`; run `bash deploy/scripts/verify.sh --fast` before building. See [Build & release](site/docs/dev/build-release.md).

---

## Plugins

The installer contains only the shell. Backend and runtimes are downloaded on demand into `~/.local/share/com.tv.player/plugins/`:

| Plugin | Role | Port |
|---|---|---|
| `apiserver` | JVM host: dispatch, search, playback, proxy, library, danmaku | 9979 (fallback 9980–9985) |
| `drpy` | Node runtime for `.js` / drpy sources | 9330 (fallback 9331–9334) |
| `pyrt` | Python source runtime (requires system `python3`); forwards `.js` to drpy | 19331 (fallback 19332–19335) |
| `danmu-api` | Danmaku aggregation, optional; **AGPL upstream is not shipped in public builds** — built-in direct sources are used when absent | 9321 (fallback 9322–9325) |
| `node` | Node runtime required by drpy / danmaku (tool) | none |
| `ffmpeg` | Library / playback transcoding | none |

The index is `packages.json` (`index.json` is a compatibility alias). Plugin versions are independent; `apiserver` follows the app version.

---

## Source packs

Source packs are prepared by you. The repository ships no site configs, spider jars or tokens. Supported: CatVod / TVBox / Fongmi spider jars, drpy `.js`, `.py`, Apple CMS, multi-repo index, `/config.json`.

- [Import a source pack](site/docs/guide/source-pack.md)
- [Source pack format](site/docs/ecosystem/source-format.md)
- Validation tools: [`deploy/source-pack/`](deploy/source-pack/README.md)

On the JVM side, dex-form spider jars are converted to classes by `Dex2Jvm` at import time and cached; site-level dex jars are also converted when mounted.

---

## Repository layout

```
TV/
├── client/
│   ├── apps/web/       Vue 3 + TypeScript + Vite + Tailwind v4
│   ├── apps/desktop/   Tauri 2 shell (deb)
│   └── brand/          icon source (SVG) + generation scripts
├── server/
│   ├── host/           JVM host (ApiServer.java + routes/ + core/ + sources/)
│   ├── drpy/           drpy Node runtime (packaged as a plugin)
│   ├── pyrt/           Python source runtime (packaged as a plugin)
│   └── plugin-manifests/  local plugin manifests
├── deploy/             build units, payload contracts, release and verification scripts
├── site/               docs site (VitePress); technical docs live in site/docs/
├── docs/               public documentation index (content lives in site/docs/)
├── smoke/              smoke and debugging scripts
└── data/               local runtime data (ignored)
```

`node_modules/`, `build/`, `data/`, `release/`, `tmp/` and other local artifacts are not committed.

---

## Documentation

- User guides: [Quick start](site/docs/guide/quick-start.md) · [Linux desktop](site/docs/guide/pc.md) · [Import a source pack](site/docs/guide/source-pack.md) (Chinese)
- Docs site: <https://ibrance.github.io/TV/>
- Technical docs index: [docs/00-目录索引.md](docs/00-目录索引.md) (content lives in `site/docs/`)
- Build, packaging and release: [deploy/README.md](deploy/README.md)

---

## FAQ

**Why is the app empty after installation?**
The package contains only the shell. Download "影视后端" under **Settings → Local plugins**, then import a source pack under **Settings → Search & Sources**.

**Why can't I find or play anything?**
Check, in order: Java 21+, the `apiserver` plugin is running, and a source pack is imported with its sites enabled. `/api/health` returning `ok` only means the host and site table are ready; a single failing upstream does not affect it.

**Does it run on Windows / macOS / TV boxes?**
No. Only the Linux x86_64 desktop build is published.

**Does the repository include sources or videos?**
No. Source packs, spider jars, site configs and tokens are all provided by the user.

**How do I upgrade?**
Install the newer deb / pacman package over the old one; the data directory is preserved. Plugins update separately under "Local plugins". The in-app updater has been removed.

---

## Contributing

- Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening an issue or PR (Chinese).
- Report security issues privately as described in [SECURITY.md](SECURITY.md); do not open a public issue.
- Follow [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
- The docs site source lives in `site/`; edit documentation there only.

---

## References

These projects are referenced for protocols, contracts and interaction ideas only; they are not runtime dependencies:

| Project | What we referenced |
|---|---|
| [Fongmi/TV](https://github.com/Fongmi/TV) | `/config.json` fields, `spider;md5` semantics |
| [Fongmi/CatVodSpider](https://github.com/Fongmi/CatVodSpider) | spider jar class structure and dynamic loading |
| [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api) | danmaku aggregation protocol |
| [LibreSpark/LibreTV](https://github.com/LibreSpark/LibreTV) | line selection and season-aware filtering |
| [MoonTechLab/LunaTV](https://github.com/MoonTechLab/LunaTV) | user-state storage abstraction |

> These projects are used as read-only references only; this repository contains none of their source.

---

## License

[GNU General Public License v3.0](LICENSE) (GPL-3.0-only):

- Free to use, modify, distribute, including commercially.
- Redistributions must provide the corresponding source, retain notices, and use the same license.
- The "TV" name and logo are not licensed under the GPL; modified versions must use a different name and icon.
- This project ships no content sources; users are responsible for compliance.
