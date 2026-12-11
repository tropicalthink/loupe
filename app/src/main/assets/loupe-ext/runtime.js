// Loupe extension runtime: the chrome.* API for content scripts and extension pages.
// Injected at document start into every frame. Talks to Loupe over a message channel
// (window.__loupeExt) that it hides from the page before any page script runs.
(function (CFG) {
  'use strict';
  const ch = globalThis.__loupeExt;
  if (!ch) return null;
  try { delete globalThis.__loupeExt; } catch (e) {}
  if (!ch.postMessage) return null;

  const isTop = (() => { try { return window.top === window; } catch (e) { return false; } })();
  const frameId = isTop ? 0 : 1 + Math.floor(Math.random() * 2e9);
  const pending = new Map();
  const ports = new Map();
  const sheets = new Map();
  const contexts = new Map();
  let seq = 0;

  const send = (m) => { m.k = CFG.token; m.f = frameId; ch.postMessage(JSON.stringify(m)); };
  const call = (x, method, args) => new Promise((resolve, reject) => {
    const id = ++seq;
    pending.set(id, { resolve, reject });
    send({ t: 'call', id, x, m: method, a: args, u: location.href });
  });

  class Ev {
    constructor() { this.l = []; }
    addListener(f) { if (typeof f === 'function' && !this.l.includes(f)) this.l.push(f); }
    removeListener(f) { this.l = this.l.filter(g => g !== f); }
    hasListener(f) { return this.l.includes(f); }
    hasListeners() { return this.l.length > 0; }
    dispatch(...a) { for (const f of this.l.slice()) { try { f(...a); } catch (e) { console.error(e); } } }
  }

  function withCb(chrome, p, cb) {
    if (!cb) return p;
    p.then(v => { try { cb(v); } catch (e) { console.error(e); } },
      e => {
        chrome.runtime.lastError = { message: String(e && e.message || e) };
        try { cb(); } catch (err) { console.error(err); }
        chrome.runtime.lastError = undefined;
      });
    return undefined;
  }

  function deliver(ev, message, sender, respond) {
    let done = false, async = false;
    const sendResponse = (r) => { if (done) return; done = true; respond(true, r); };
    for (const f of ev.l.slice()) {
      let ret;
      try { ret = f(message, sender, sendResponse); } catch (e) { console.error(e); continue; }
      if (ret === true) async = true;
      else if (ret && typeof ret.then === 'function') {
        async = true;
        ret.then(v => sendResponse(v), e => { if (!done) { done = true; respond(true, undefined, String(e && e.message || e)); } });
      }
    }
    if (!async && !done) { done = true; respond(false); }
  }

  function makePort(x, pid, name, sender) {
    const p = {
      name: name || '', sender,
      onMessage: new Ev(), onDisconnect: new Ev(),
      postMessage(m) {
        if (p._dead) throw new Error('Attempting to use a disconnected port object');
        send({ t: 'pmsg', x, pid, m });
      },
      disconnect() { if (p._dead) return; p._dead = true; ports.delete(pid); send({ t: 'pdis', x, pid }); },
    };
    ports.set(pid, p);
    return p;
  }

  async function iconToUrl(details) {
    let d = details.imageData;
    if (!d) return null;
    if (!(typeof ImageData !== 'undefined' && d instanceof ImageData)) {
      const k = Object.keys(d).sort((a, b) => b - a)[0];
      d = d[k];
    }
    const c = document.createElement('canvas');
    c.width = d.width; c.height = d.height;
    c.getContext('2d').putImageData(d, 0, 0);
    return c.toDataURL();
  }

  function makeChrome(x, kind) {
    const ext = CFG.exts[x];
    const evs = {};
    const ev = (n) => (evs[n] || (evs[n] = new Ev()));
    const c = {};
    const fn = (m, prep) => function (...a) {
      const cb = a.length && typeof a[a.length - 1] === 'function' ? a.pop() : null;
      if (prep) a = prep(a);
      return withCb(c, Promise.resolve(a).then(args => call(x, m, args)), cb);
    };
    const href = () => location.href;
    const getURL = (p) => ext.base + String(p == null ? '' : p).replace(/^\//, '');

    c.runtime = {
      id: x,
      lastError: undefined,
      getURL,
      getManifest: () => JSON.parse(JSON.stringify(ext.manifest)),
      sendMessage(...a) {
        const cb = a.length && typeof a[a.length - 1] === 'function' ? a.pop() : null;
        const message = (a.length >= 2 && (typeof a[0] === 'string' || a[0] == null)) ? a[1] : a[0];
        return withCb(c, call(x, 'runtime.sendMessage', [message === undefined ? null : message, href()]), cb);
      },
      connect(...a) {
        const info = a.find(v => v && typeof v === 'object') || {};
        const pid = 'p' + Math.random().toString(36).slice(2) + Date.now().toString(36);
        const port = makePort(x, pid, info.name, undefined);
        send({ t: 'pconn', x, pid, name: info.name || '', target: 'runtime', u: href() });
        return port;
      },
      onMessage: ev('runtime.onMessage'),
      onConnect: ev('runtime.onConnect'),
      onMessageExternal: ev('runtime.onMessageExternal'),
      onConnectExternal: ev('runtime.onConnectExternal'),
      OnInstalledReason: { INSTALL: 'install', UPDATE: 'update', CHROME_UPDATE: 'chrome_update', SHARED_MODULE_UPDATE: 'shared_module_update' },
      PlatformOs: { ANDROID: 'android', LINUX: 'linux', MAC: 'mac', WIN: 'win', CROS: 'cros' },
    };
    c.i18n = {
      getMessage(name, subs) {
        name = String(name || '').toLowerCase();
        if (name === '@@extension_id') return x;
        if (name === '@@ui_locale') return CFG.lang.replace('-', '_');
        if (name === '@@bidi_dir') return 'ltr';
        if (name === '@@bidi_reversed_dir') return 'rtl';
        if (name === '@@bidi_start_edge') return 'left';
        if (name === '@@bidi_end_edge') return 'right';
        const m = ext.messages[name];
        if (!m) return '';
        subs = subs == null ? [] : Array.isArray(subs) ? subs.map(String) : [String(subs)];
        let s = String(m.message || '');
        if (m.placeholders) {
          s = s.replace(/\$([A-Za-z0-9_@]+)\$/g, (all, nm) => {
            const ph = m.placeholders[nm.toLowerCase()];
            return ph ? String(ph.content || '').replace(/\$(\d)/g, (_, d) => subs[d - 1] ?? '') : all;
          });
        }
        return s.replace(/\$(\d)/g, (_, d) => subs[d - 1] ?? '').replace(/\$\$/g, '$');
      },
      getUILanguage: () => CFG.lang,
      getAcceptLanguages: fn('i18n.getAcceptLanguages'),
      detectLanguage: fn('i18n.detectLanguage'),
    };
    const area = (name) => {
      const a = {
        get: fn('storage.' + name + '.get', args => args.length ? args : [null]),
        set: fn('storage.' + name + '.set'),
        remove: fn('storage.' + name + '.remove'),
        clear: fn('storage.' + name + '.clear'),
        getKeys: fn('storage.' + name + '.getKeys'),
        getBytesInUse: fn('storage.' + name + '.getBytesInUse'),
        setAccessLevel: fn('storage.' + name + '.setAccessLevel'),
        onChanged: ev('storage.' + name + '.onChanged'),
      };
      if (name === 'local') a.QUOTA_BYTES = 10485760;
      if (name === 'session') a.QUOTA_BYTES = 10485760;
      if (name === 'sync') { a.QUOTA_BYTES = 102400; a.QUOTA_BYTES_PER_ITEM = 8192; a.MAX_ITEMS = 512; }
      return a;
    };
    c.storage = { local: area('local'), sync: area('sync'), session: area('session'), managed: area('managed'), onChanged: ev('storage.onChanged') };
    c.dom = { openOrClosedShadowRoot: (el) => (el && (el.openOrClosedShadowRoot || el.shadowRoot)) || null };
    c.extension = { getURL, inIncognitoContext: false };

    if (kind === 'content') return c;

    Object.assign(c.runtime, {
      getPlatformInfo: fn('runtime.getPlatformInfo'),
      reload: fn('runtime.reload'),
      openOptionsPage: fn('runtime.openOptionsPage'),
      setUninstallURL: fn('runtime.setUninstallURL'),
      requestUpdateCheck: fn('runtime.requestUpdateCheck'),
      getContexts: fn('runtime.getContexts'),
      getBackgroundPage: (cb) => withCb(c, Promise.resolve(null), cb),
      onInstalled: ev('runtime.onInstalled'),
      onStartup: ev('runtime.onStartup'),
      onSuspend: ev('runtime.onSuspend'),
      onUpdateAvailable: ev('runtime.onUpdateAvailable'),
      onRestartRequired: ev('runtime.onRestartRequired'),
    });
    Object.assign(c.extension, {
      getBackgroundPage: () => null, getViews: () => [],
      isAllowedIncognitoAccess: fn('extension.isAllowedIncognitoAccess'),
      isAllowedFileSchemeAccess: fn('extension.isAllowedFileSchemeAccess'),
    });

    const tabArgs = a => (typeof a[0] === 'number' || a[0] == null) ? [a[0] == null ? null : a[0], a[1] || {}] : [null, a[0] || {}];
    c.tabs = {
      TAB_ID_NONE: -1, TAB_INDEX_NONE: -1,
      query: fn('tabs.query', a => [a[0] || {}]),
      get: fn('tabs.get'),
      getCurrent: fn('tabs.getCurrent'),
      create: fn('tabs.create', a => [a[0] || {}]),
      update: fn('tabs.update', tabArgs),
      remove: fn('tabs.remove'),
      reload: fn('tabs.reload', tabArgs),
      duplicate: fn('tabs.duplicate'),
      sendMessage: fn('tabs.sendMessage', a => [a[0], a[1] === undefined ? null : a[1], a[2] || {}]),
      connect(tabId, info) {
        info = info || {};
        const pid = 'p' + Math.random().toString(36).slice(2) + Date.now().toString(36);
        const port = makePort(x, pid, info.name, undefined);
        send({ t: 'pconn', x, pid, name: info.name || '', target: 'tab', tab: tabId, frame: info.frameId, u: href() });
        return port;
      },
      executeScript: fn('tabs.executeScript', tabArgs),
      insertCSS: fn('tabs.insertCSS', tabArgs),
      removeCSS: fn('tabs.removeCSS', tabArgs),
      captureVisibleTab: fn('tabs.captureVisibleTab'),
      detectLanguage: fn('tabs.detectLanguage'),
      getZoom: fn('tabs.getZoom'), setZoom: fn('tabs.setZoom'),
      highlight: fn('tabs.highlight'), move: fn('tabs.move'), discard: fn('tabs.discard'),
    };
    ['onCreated', 'onUpdated', 'onActivated', 'onRemoved', 'onReplaced', 'onHighlighted', 'onMoved', 'onAttached', 'onDetached', 'onZoomChange']
      .forEach(n => { c.tabs[n] = ev('tabs.' + n); });
    c.windows = {
      WINDOW_ID_NONE: -1, WINDOW_ID_CURRENT: -2,
      get: fn('windows.get'), getCurrent: fn('windows.getCurrent'), getLastFocused: fn('windows.getLastFocused'),
      getAll: fn('windows.getAll'), create: fn('windows.create', a => [a[0] || {}]), update: fn('windows.update'), remove: fn('windows.remove'),
      onCreated: ev('windows.onCreated'), onRemoved: ev('windows.onRemoved'), onFocusChanged: ev('windows.onFocusChanged'), onBoundsChanged: ev('windows.onBoundsChanged'),
    };
    const funcToSrc = (a) => {
      const d = Object.assign({}, a[0] || {});
      if (typeof d.func === 'function') d.func = d.func.toString();
      if (typeof d.function === 'function') { d.func = d.function.toString(); delete d.function; }
      return [d];
    };
    c.scripting = {
      ExecutionWorld: { ISOLATED: 'ISOLATED', MAIN: 'MAIN' },
      StyleOrigin: { AUTHOR: 'AUTHOR', USER: 'USER' },
      registerContentScripts: fn('scripting.registerContentScripts'),
      unregisterContentScripts: fn('scripting.unregisterContentScripts', a => [a[0] || null]),
      getRegisteredContentScripts: fn('scripting.getRegisteredContentScripts', a => [a[0] || null]),
      updateContentScripts: fn('scripting.updateContentScripts'),
      executeScript: fn('scripting.executeScript', funcToSrc),
      insertCSS: fn('scripting.insertCSS'),
      removeCSS: fn('scripting.removeCSS'),
    };
    c.declarativeNetRequest = {
      DYNAMIC_RULESET_ID: '_dynamic', SESSION_RULESET_ID: '_session',
      GUARANTEED_MINIMUM_STATIC_RULES: 30000, MAX_NUMBER_OF_STATIC_RULESETS: 100, MAX_NUMBER_OF_ENABLED_STATIC_RULESETS: 50,
      MAX_NUMBER_OF_DYNAMIC_RULES: 30000, MAX_NUMBER_OF_UNSAFE_DYNAMIC_RULES: 5000, MAX_NUMBER_OF_SESSION_RULES: 5000,
      MAX_NUMBER_OF_UNSAFE_SESSION_RULES: 5000, MAX_NUMBER_OF_REGEX_RULES: 1000, MAX_GETMATCHEDRULES_CALLS_PER_INTERVAL: 20,
      GETMATCHEDRULES_QUOTA_INTERVAL: 10,
      ResourceType: { MAIN_FRAME: 'main_frame', SUB_FRAME: 'sub_frame', STYLESHEET: 'stylesheet', SCRIPT: 'script', IMAGE: 'image',
        FONT: 'font', OBJECT: 'object', XMLHTTPREQUEST: 'xmlhttprequest', PING: 'ping', CSP_REPORT: 'csp_report', MEDIA: 'media',
        WEBSOCKET: 'websocket', WEBTRANSPORT: 'webtransport', WEBBUNDLE: 'webbundle', OTHER: 'other' },
      RuleActionType: { BLOCK: 'block', REDIRECT: 'redirect', ALLOW: 'allow', UPGRADE_SCHEME: 'upgradeScheme', MODIFY_HEADERS: 'modifyHeaders', ALLOW_ALL_REQUESTS: 'allowAllRequests' },
      onRuleMatchedDebug: ev('declarativeNetRequest.onRuleMatchedDebug'),
    };
    ['getDynamicRules', 'updateDynamicRules', 'getSessionRules', 'updateSessionRules', 'getEnabledRulesets', 'updateEnabledRulesets',
      'updateStaticRules', 'getDisabledRuleIds', 'setExtensionActionOptions', 'isRegexSupported', 'getMatchedRules',
      'getAvailableStaticRuleCount', 'testMatchOutcome'].forEach(m => { c.declarativeNetRequest[m] = fn('declarativeNetRequest.' + m); });
    const action = {
      setIcon: fn('action.setIcon', async a => { const d = Object.assign({}, a[0] || {}); if (d.imageData) { d.dataUrl = await iconToUrl(d); delete d.imageData; } return [d]; }),
      onClicked: ev('action.onClicked'),
      onUserSettingsChanged: ev('action.onUserSettingsChanged'),
    };
    ['setBadgeText', 'getBadgeText', 'setBadgeBackgroundColor', 'getBadgeBackgroundColor', 'setBadgeTextColor', 'getBadgeTextColor',
      'setTitle', 'getTitle', 'setPopup', 'getPopup', 'enable', 'disable', 'isEnabled', 'openPopup', 'getUserSettings']
      .forEach(m => { action[m] = fn('action.' + m, a => [a[0] || {}]); });
    c.action = action;
    if (ext.manifest.manifest_version === 2) {
      c.browserAction = action;
      c.pageAction = Object.assign({}, action, { show: fn('action.enable', a => [{ tabId: a[0] }]), hide: fn('action.disable', a => [{ tabId: a[0] }]) });
    }
    c.permissions = {
      getAll: fn('permissions.getAll'), contains: fn('permissions.contains'), request: fn('permissions.request'), remove: fn('permissions.remove'),
      onAdded: ev('permissions.onAdded'), onRemoved: ev('permissions.onRemoved'),
    };
    c.alarms = {
      create: fn('alarms.create', a => typeof a[0] === 'string' ? [a[0], a[1] || {}] : ['', a[0] || {}]),
      get: fn('alarms.get', a => [a[0] || '']), getAll: fn('alarms.getAll'), clear: fn('alarms.clear', a => [a[0] || '']), clearAll: fn('alarms.clearAll'),
      onAlarm: ev('alarms.onAlarm'),
    };
    c.commands = { getAll: fn('commands.getAll'), onCommand: ev('commands.onCommand') };
    c.contextMenus = {
      create(props, cb) {
        const id = props && props.id != null ? props.id : 'm' + (++seq);
        call(x, 'contextMenus.create', [Object.assign({}, props, { id, onclick: undefined })]).then(() => cb && cb(), () => cb && cb());
        return id;
      },
      update: fn('contextMenus.update'), remove: fn('contextMenus.remove'), removeAll: fn('contextMenus.removeAll'),
      onClicked: ev('contextMenus.onClicked'), ContextType: {},
    };
    c.notifications = {
      create: fn('notifications.create', a => typeof a[0] === 'string' ? [a[0], a[1] || {}] : ['', a[0] || {}]),
      clear: fn('notifications.clear'), getAll: fn('notifications.getAll'), update: fn('notifications.update'),
      onClicked: ev('notifications.onClicked'), onClosed: ev('notifications.onClosed'), onButtonClicked: ev('notifications.onButtonClicked'),
    };
    c.webNavigation = { getFrame: fn('webNavigation.getFrame'), getAllFrames: fn('webNavigation.getAllFrames') };
    ['onBeforeNavigate', 'onCommitted', 'onDOMContentLoaded', 'onCompleted', 'onErrorOccurred', 'onHistoryStateUpdated', 'onReferenceFragmentUpdated', 'onCreatedNavigationTarget', 'onTabReplaced']
      .forEach(n => { c.webNavigation[n] = ev('webNavigation.' + n); });
    c.management = { getSelf: fn('management.getSelf'), getAll: fn('management.getAll'), onEnabled: new Ev(), onDisabled: new Ev(), onInstalled: new Ev(), onUninstalled: new Ev() };
    c.idle = { queryState: fn('idle.queryState'), setDetectionInterval: () => {}, onStateChanged: ev('idle.onStateChanged') };
    let offscreenFrame = null;
    c.offscreen = {
      Reason: { DOM_PARSER: 'DOM_PARSER', CLIPBOARD: 'CLIPBOARD', BLOBS: 'BLOBS', WORKERS: 'WORKERS', LOCAL_STORAGE: 'LOCAL_STORAGE', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK', DOM_SCRAPING: 'DOM_SCRAPING' },
      createDocument(params, cb) {
        const p = new Promise((resolve, reject) => {
          if (offscreenFrame) return reject(new Error('Only a single offscreen document may be created.'));
          offscreenFrame = document.createElement('iframe');
          offscreenFrame.style.display = 'none';
          offscreenFrame.onload = () => resolve();
          offscreenFrame.src = getURL(params.url);
          (document.body || document.documentElement).appendChild(offscreenFrame);
        });
        return withCb(c, p, cb);
      },
      closeDocument(cb) { if (offscreenFrame) { offscreenFrame.remove(); offscreenFrame = null; } return withCb(c, Promise.resolve(), cb); },
      hasDocument(cb) { return withCb(c, Promise.resolve(!!offscreenFrame), cb); },
    };
    c.sidePanel = { setOptions: fn('sidePanel.setOptions'), setPanelBehavior: fn('sidePanel.setPanelBehavior'), open: fn('sidePanel.open'), getOptions: fn('sidePanel.getOptions') };
    c.browsingData = { remove: fn('browsingData.remove'), removeCache: fn('browsingData.removeCache') };
    return c;
  }

  function chromeFor(x, kind) {
    let ctx = contexts.get(x);
    if (!ctx) { ctx = { kind, chrome: makeChrome(x, kind) }; contexts.set(x, ctx); }
    return ctx.chrome;
  }

  function evFor(x, name) {
    const ctx = contexts.get(x);
    if (!ctx) return null;
    let o = ctx.chrome;
    for (const p of name.split('.')) { if (!o) return null; o = o[p]; }
    return o instanceof Ev ? o : null;
  }

  ch.addEventListener('message', (e) => {
    let m;
    try { m = JSON.parse(e.data); } catch (err) { return; }
    switch (m.t) {
      case 'ret': {
        const p = pending.get(m.id);
        if (!p) return;
        pending.delete(m.id);
        if (m.e != null) p.reject(new Error(m.e)); else p.resolve(m.r);
        return;
      }
      case 'ev': {
        const ev = evFor(m.x, m.n);
        if (ev) ev.dispatch(...(m.a || []));
        return;
      }
      case 'msg': {
        const ev = evFor(m.x, 'runtime.onMessage');
        const respond = (handled, r, err) => send({ t: 'msgret', id: m.id, handled, r, e: err });
        if (!ev || !ev.hasListeners()) return respond(false);
        deliver(ev, m.message, m.sender, respond);
        return;
      }
      case 'pconn': {
        const ev = evFor(m.x, 'runtime.onConnect');
        if (!ev || !ev.hasListeners()) { send({ t: 'pdis', x: m.x, pid: m.pid }); return; }
        ev.dispatch(makePort(m.x, m.pid, m.name, m.sender));
        return;
      }
      case 'pmsg': { const p = ports.get(m.pid); if (p) p.onMessage.dispatch(m.m, p); return; }
      case 'pdis': {
        const p = ports.get(m.pid);
        if (!p) return;
        p._dead = true; ports.delete(m.pid);
        p.onDisconnect.dispatch(p);
        return;
      }
      case 'exec': {
        const done = (r, err) => send({ t: 'execret', id: m.id, r, e: err });
        let f = m.nonce ? window[m.nonce] : null;
        if (m.nonce) { try { delete window[m.nonce]; } catch (err) {} }
        try {
          if (!f && m.src != null) f = new Function('chrome', 'browser', m.src);
          if (!f) return done(undefined, 'Cannot access contents of the page.');
          const kind = contexts.get(m.x)?.kind === 'page' ? 'page' : 'content';
          const chrome = m.world === 'MAIN' ? undefined : chromeFor(m.x, kind);
          Promise.resolve(f.call(window, chrome, undefined)).then(v => done(v === undefined ? null : v), err => done(undefined, String(err && err.message || err)));
        } catch (err) { done(undefined, String(err && err.message || err)); }
        return;
      }
      case 'css': {
        try {
          const key = m.x + '|' + (m.key || m.css);
          if (m.op === 'insert') {
            const sheet = new CSSStyleSheet();
            sheet.replaceSync(m.css);
            sheets.set(key, sheet);
            document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
          } else {
            const sheet = sheets.get(key);
            if (sheet) { sheets.delete(key); document.adoptedStyleSheets = document.adoptedStyleSheets.filter(s => s !== sheet); }
          }
          send({ t: 'cssret', id: m.id });
        } catch (err) { send({ t: 'cssret', id: m.id, e: String(err) }); }
        return;
      }
    }
  });

  // Extension pages (background, popup, options, pages opened in tabs) get the full API.
  let page = null;
  for (const x in CFG.exts) {
    if (location.origin + '/' === CFG.exts[x].base) page = x;
  }
  if (page) {
    globalThis.chrome = chromeFor(page, 'page');
    contexts.get(page).kind = 'page';
  }
  send({ t: 'hello', u: location.href, top: isTop, page });
  if (page) {
    const ready = () => send({ t: 'ready', x: page });
    if (document.readyState === 'complete') ready(); else window.addEventListener('load', ready, { once: true });
  }

  // --- Content scripts ---
  const esc = (s) => s.replace(/[.+?^(){}$|[\]\\/]/g, '\\$&');
  const reCache = new Map();
  function patternRe(p) {
    if (reCache.has(p)) return reCache.get(p);
    let re = null;
    if (p === '<all_urls>' || p === '*') re = /^(?:https?|wss?|file|ftp|data|blob|filesystem):/;
    else {
      const m = /^(\*|https?|wss?|file|ftp|urn):\/\/([^/]*)(\/.*)?$/.exec(p);
      if (m) {
        const scheme = m[1] === '*' ? 'https?|wss?' : m[1];
        const host = m[2];
        const h = host === '*' ? '[^/]*' : host.startsWith('*.') ? '(?:[^/]*\\.)?' + esc(host.slice(2)) : esc(host);
        const path = (m[3] || '/').split('*').map(esc).join('.*');
        re = new RegExp('^(?:' + scheme + '):\\/\\/' + h + '(?::\\d+)?' + path + '$');
      }
    }
    reCache.set(p, re);
    return re;
  }
  const globRe = (g) => new RegExp('^' + g.split('').map(c => c === '*' ? '.*' : c === '?' ? '.' : esc(c)).join('') + '$');
  function docUrl(s) {
    const href = location.href;
    if (/^(about|data|blob|javascript):/.test(href)) {
      if (!(s.matchOriginAsFallback || s.match_origin_as_fallback || s.matchAboutBlank || s.match_about_blank)) return null;
      const o = location.origin !== 'null' ? location.origin : (location.ancestorOrigins && location.ancestorOrigins[0]);
      return o && o !== 'null' ? o + '/' : null;
    }
    return href;
  }
  function matches(s) {
    if (!isTop && !(s.allFrames || s.all_frames)) return false;
    const url = docUrl(s);
    if (!url) return false;
    const test = (list) => (list || []).some(p => { const re = patternRe(p); return re && re.test(url); });
    if (!test(s.matches)) return false;
    if (test(s.excludeMatches || s.exclude_matches)) return false;
    const inc = s.include_globs || s.includeGlobs, exc = s.exclude_globs || s.excludeGlobs;
    if (inc && inc.length && !inc.some(g => globRe(g).test(url))) return false;
    if (exc && exc.some(g => globRe(g).test(url))) return false;
    return true;
  }
  function when(runAt, f) {
    if (runAt === 'document_start') return f();
    const go = () => (runAt === 'document_end' ? f() : setTimeout(f, 0));
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', go, { once: true }); else go();
  }
  function addCss(text) {
    try {
      const sheet = new CSSStyleSheet();
      sheet.replaceSync(text);
      document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
    } catch (e) {}
  }

  return {
    content(x, scripts, bodies) {
      if (location.origin + '/' === CFG.exts[x].base) return;
      scripts.forEach((s, i) => {
        if (!matches(s)) return;
        (s.cssText || []).forEach(addCss);
        const body = bodies[i];
        if (!body) return;
        const world = s.world === 'MAIN' ? 'MAIN' : 'ISOLATED';
        const chrome = world === 'MAIN' ? undefined : chromeFor(x, 'content');
        when(s.runAt || s.run_at || 'document_idle', () => {
          try { body.call(window, chrome, undefined); } catch (e) { console.error('[' + CFG.exts[x].name + ']', e); }
        });
      });
    },
  };
});
