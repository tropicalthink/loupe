# Loupe

A developer browser for Android. Loupe is a daily browser with its own DevTools built in:
Elements, Console, Network, Sources, Application, Performance, Memory, Security and Audit,
all native and laid out for touch. No laptop, no ADB and no root.

<p>
  <img src="docs/screenshots/elements.png" width="24%" alt="Elements panel">
  <img src="docs/screenshots/network.png" width="24%" alt="Network panel">
  <img src="docs/screenshots/performance.png" width="24%" alt="Performance panel">
  <img src="docs/screenshots/audit.png" width="24%" alt="Audit panel">
</p>

Version 0.4.0, Android 14 and later. The app uses the system WebView.

## Features

### Browser

- Tabs with previews, search and reordering; they come back after a restart with their
  back/forward history
- Omnibox over tabs, history, bookmarks, dev servers and commands
- Ad and tracker blocking, with a per-site off switch
- History, bookmarks (JSON import/export) and downloads managers
- Private window in its own process and data directory, cleared on exit, no screenshots
- Desktop/mobile and custom user agents, text zoom, find in page, print to PDF
- Site permissions, HTTP auth, file uploads, fullscreen video, a proceed flow for
  self-signed certificates
- Block images and third-party cookies, clear data on exit, configurable search engine
- Can be set as the default browser

### DevTools

| Panel | What it does |
| --- | --- |
| Elements | DOM tree, HTML and CSS editing, box model, element picker (or long-press the page) |
| Console | Object inspection, autocomplete, live expressions |
| Network | Headers, bodies, timings, WebSocket frames, copy as cURL/fetch, replay, export |
| Sources | Pretty printing, source maps, breakpoints and stepping |
| Application | localStorage, sessionStorage, cookies, IndexedDB, Cache Storage, service workers |
| Performance | Live CPU, heap, DOM and layout counters, web vitals and load timings, JS CPU profiler |
| Memory | Heap usage, garbage collection, heap snapshots by class with growth between two snapshots |
| Security | Certificate, TLS parameters and every origin the page loads from |
| Audit | Reloads the page and scores performance, best practices, accessibility and SEO |

Also: device presets, dark mode and reduced-motion emulation, CPU and network throttling,
cache disable, blocked URLs, extra headers, and request redirect/override rules.

### For development on a phone

- Inspect a remote target (`node --inspect`, Chrome on another machine) in the same panels
- Let desktop Chrome debug this phone's tabs over Tailscale or `adb forward`
- Auto-reload when local files change
- Termux integration: run shell commands from the omnibox with `$ command`
- Chrome extension host (a subset of Manifest V3) with a Web Store install flow

## Build

Requirements: JDK 17 and the Android SDK (API 35).

```sh
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest
```

If `java` is not on your PATH, point `JAVA_HOME` at Android Studio's JBR first.

The inspector tests drive a real headless Chromium at `/usr/bin/chromium` and skip when it
is not installed. `PanelScreenshotTest` renders every panel to `app/build/screens/` on the
JVM, so no emulator is needed to see a UI change.

Release builds are signed from a `key.properties` file in the project root (git-ignored)
and fall back to the debug key without one.

## How it works

- `MainActivity` hosts the tabs and the DevTools pane; `TabManager` owns the WebViews.
- `CDPBridge.kt` proxies the WebView's DevTools socket to a local port. The same port is
  what desktop Chrome attaches to.
- `inspector/` is the DevTools client: one Chrome DevTools Protocol WebSocket per tab
  (`Cdp.kt`, `InspectorSession`), a model per domain, and a panel per model in
  `inspector/ui/`.
- `AdBlock.kt` downloads a hosts list on first run, refreshes it weekly, and blocks
  matching third-party requests.
- `ext/` is the extension runtime: manifests, content scripts, background pages, storage,
  tabs, runtime messaging and declarativeNetRequest.
- `PrivateActivity` runs in the `:private` process with its own WebView data directory.

## Keyboard shortcuts

| Shortcut | Action |
| --- | --- |
| `Ctrl+T` / `Ctrl+N` | New tab |
| `Ctrl+Shift+N` | New private window |
| `Ctrl+W` | Close tab |
| `Ctrl+Shift+T` | Reopen closed tab |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Next/previous tab |
| `Ctrl+1` … `Ctrl+9` | Switch tab |
| `Ctrl+L` / `Ctrl+K` | Omnibox |
| `Ctrl+Shift+P` | Command palette |
| `Ctrl+R` / `F5` | Reload |
| `Ctrl+Shift+R` | Hard reload |
| `Alt+Left` / `Alt+Right` | Back/forward |
| `Ctrl+F` | Find in page |
| `Ctrl+±` / `Ctrl+0` | Text zoom |
| `Ctrl+Shift+I` / `F12` | Toggle DevTools |
| `Ctrl+Shift+C` | Inspect element |
| `Ctrl+D` | Bookmark page |
| `Ctrl+H` | History |
| `Ctrl+Shift+O` | Bookmarks |
| `Ctrl+J` | Downloads |

## Limitations

- The private window has no DevTools or extensions.
- The system WebView has no WebUSB, WebSerial or WebBluetooth.
- The panels are Loupe's own, so there is no flame chart, heap retainer tree or Lighthouse,
  and Audit scores are not comparable with Lighthouse's. For those, attach desktop Chrome.
- The ad-block list needs one download before it blocks anything.

## Credits and license

Loupe is a fork of [Developer Tools Browser](https://github.com/unixshells/developer-tools)
by Unix Shells. MIT licensed; see [LICENSE](LICENSE) and [NOTICE](NOTICE).
