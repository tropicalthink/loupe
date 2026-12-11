// Bridge between the Developer Tools Browser app and this DevTools frontend.
// The app calls window.devbrowser.*; DevTools reports back through DevBrowserHost.
// Modules are imported from the same URLs DevTools itself uses, so these are the
// live instances, not copies.
const base = new URL('./', location.href).href;
const load = (path) => import(base + path);
const host = window.DevBrowserHost;

let readyPromise = null;

function ready() {
  readyPromise ??= (async () => {
    const UI = await load('ui/legacy/legacy.js');
    for (let i = 0; i < 300; i++) {
      const view = UI.InspectorView.InspectorView.maybeGetInspectorViewInstance();
      if (view && view.tabbedPane) {
        view.tabbedPane.addEventListener('TabSelected', (e) => host?.onPanel(String(e.data.tabId)));
        host?.onPanel(String(view.tabbedPane.selectedTabId || ''));
        return UI;
      }
      await new Promise((r) => setTimeout(r, 100));
    }
    throw new Error('DevTools did not finish starting');
  })();
  return readyPromise;
}

async function run(name, fn) {
  try {
    await fn(await ready());
  } catch (e) {
    console.error('[devbrowser] ' + name + ' failed', e);
    host?.onError(name + ': ' + (e && e.message || e));
  }
}

window.devbrowser = {
  showPanel(id) {
    return run('showPanel', (UI) => UI.ViewManager.ViewManager.instance().showView(id, true));
  },

  /** Starts the element picker: the next tap on the page selects that element. */
  pick() {
    return run('pick', (UI) => {
      const registry = UI.ActionRegistry.ActionRegistry.instance();
      if (registry.hasAction('elements.toggle-element-search')) {
        return registry.getAction('elements.toggle-element-search').execute();
      }
    });
  },

  /** Evaluates an expression in the inspected page and reveals the result (a DOM node) in Elements. */
  reveal(expression) {
    return run('reveal', async () => {
      const SDK = await load('core/sdk/sdk.js');
      const Common = await load('core/common/common.js');
      const target = SDK.TargetManager.TargetManager.instance().primaryPageTarget();
      if (!target) throw new Error('no page target');
      const runtime = target.model(SDK.RuntimeModel.RuntimeModel);
      const resp = await target.runtimeAgent().invoke_evaluate({
        expression, objectGroup: 'devbrowser', silent: true, returnByValue: false,
      });
      if (!resp.result || resp.result.subtype !== 'node') throw new Error('no element there');
      await Common.Revealer.reveal(runtime.createRemoteObject(resp.result));
    });
  },
};

ready().then(() => host?.onReady(), () => {});
