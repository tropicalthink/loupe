# Loupe

A developer browser for Android, by Unix Shells.

Loupe gives you real browser DevTools on your phone: native Elements, Console, Network,
Sources, Application, Performance, Memory, Security and Audit panels. Everything runs
on-device.
No laptop, no ADB, no root, no external machine required.

## What it does

**Browsing**
- Multiple tabs with page previews, search, reordering and close-all
- Omnibox over tabs, history, bookmarks, dev servers and commands
- History and bookmarks manager with JSON import/export
- Native downloads manager with live progress
- Print or export any page as PDF
- Friendly offline/error page with retry
- Fullscreen video, camera/microphone/geolocation permissions, HTTP auth, self-signed
  certificate proceed flow, file uploads
- Private window in an isolated process and WebView data directory, cleared on exit
- Desktop/mobile user agent, custom user agent, text zoom, find in page
- Built-in ad and tracker blocking from a downloaded hosts list, with a per-site off switch
- Offers to become the default browser on first run
- Restores tabs with their back/forward history
- Block images, block third-party cookies, clear cookies and storage on exit
- Configurable search engine, including a custom `%s` template

**Developer tools**
- Inspect elements, edit HTML/CSS, box model, highlight and element picker
- Console with object inspection, autocomplete and live expressions
- Network log with headers, bodies, timings, WebSocket frames, copy as cURL/fetch,
  replay and HAR-ish export
- Sources, pretty printing, source maps and breakpoint debugging
- Security panel: certificate, TLS parameters and every origin the page loads from
- Performance panel: live CPU, heap, DOM and layout counters, web vitals and load timings,
  and a JS CPU profiler that lists functions by self time
- Audit panel: reloads the page and scores performance, best practices, accessibility and
  SEO from real measurements on the device, listing what to fix (Loupe's own checks, not
  Lighthouse)
- Memory panel: heap usage, garbage collection, and heap snapshots grouped by class with
  growth between two snapshots and a detached DOM node count
- Application panel: localStorage, sessionStorage, cookies, IndexedDB, Cache Storage,
  service workers, clear origin data
- Device presets, dark mode, reduced motion, CPU and network throttling, cache disable,
  blocked URLs, extra headers, request redirect/override rules
- Remote debugging over Tailscale or `adb forward` for Chrome DevTools on another machine
- Auto-reload when local files change
- Termux integration: run shell commands from the omnibox with `$ command`
- Chrome extension host (MV3-ish) with a Web Store install flow

**Private window**
- Runs in a dedicated `:private` process and a separate WebView data directory
- Cookies, storage, cache, form data and auth are cleared on launch and exit
- `FLAG_SECURE`: no screenshots or recents previews
- No DevTools or extensions inside private mode by design; use "Open in normal browser"
  when you need to debug

## Architecture

- `MainActivity` hosts browser tabs and the native inspector panels.
- `TabManager` owns WebViews, sessions, permissions, popups and downloads.
- `inspector/` is a native DevTools client using the Chrome DevTools Protocol over a
  local WebSocket (`Cdp.kt`).
- A local proxy (`CDPBridge.kt`) exposes the WebViews over HTTP/WebSocket, so desktop
  Chrome can attach.
- `DevToolsServer.kt` serves the bundled Chromium DevTools frontend for the panels that
  are not native.
- `ext/` is the extension runtime: manifest handling, content scripts, background pages,
  storage, tabs, runtime messaging and declarativeNetRequest.
- `PrivateActivity` runs in `:private` with `WebView.setDataDirectorySuffix("private")`.

## Build

Requirements: JDK 17 and Android SDK (API 35). The DevTools frontend is prebuilt in
`app/src/main/assets/devtools_frontend/`; rebuild it with `./scripts/copy-devtools.sh`
if you change Chromium versions.

```sh
# If java is not on PATH, use Android Studio's bundled JBR:
export JAVA_HOME="$HOME/android-studio/jbr"
export PATH="$JAVA_HOME/bin:$PATH"

./gradlew :app:assembleDebug
# app/build/outputs/apk/debug/app-debug.apk

./gradlew :app:testDebugUnitTest
```

Inspector tests drive a real headless Chromium when one is installed and skip otherwise.
`PanelScreenshotTest` renders each native panel to `app/build/screens/` on the JVM.

## Keyboard shortcuts

| Shortcut | Action |
| --- | --- |
| `Ctrl+T` / `Ctrl+N` | New tab |
| `Ctrl+Shift+N` | New private window |
| `Ctrl+W` | Close tab |
| `Ctrl+Shift+T` | Reopen closed tab |
| `Ctrl+L` / `Ctrl+K` | Omnibox |
| `Ctrl+R` / `F5` | Reload |
| `Ctrl+Shift+R` | Hard reload |
| `Ctrl+F` | Find in page |
| `Ctrl+Shift+I` / `F12` | Toggle DevTools |
| `Ctrl+Shift+C` | Inspect element |
| `Ctrl+Shift+P` | Command palette |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Next/previous tab |
| `Ctrl+1` … `Ctrl+9` | Switch tab |
| `Ctrl+H` | History |
| `Ctrl+Shift+O` | Bookmarks |
| `Ctrl+J` | Downloads |
| `Ctrl+D` | Bookmark page |
| `Alt+Left` / `Alt+Right` | Back/forward |
| `Ctrl+±` / `Ctrl+0` | Text zoom |

## Limitations

- Private mode has no DevTools or extensions (separate process).
- WebView does not expose WebUSB, WebSerial or WebBluetooth.
- Some desktop-only DevTools panels depend on features the Android WebView protocol
  does not implement.

## License

MIT. See [NOTICE](NOTICE) for third-party licenses (Chromium DevTools, NanoHTTPD,
AndroidX).

## By

Unix Shells
