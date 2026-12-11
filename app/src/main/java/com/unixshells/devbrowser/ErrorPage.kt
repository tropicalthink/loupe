package com.unixshells.devbrowser

import android.net.Uri
import android.text.TextUtils

/** A dark, developer-friendly page shown when a main-frame load fails. */
object ErrorPage {
    fun html(url: String, code: Int, description: CharSequence): String {
        val host = Uri.parse(url).host ?: url
        val local = UrlInput.isLocalHost(host)
        val hint = if (local)
            "<p class=\"hint\">This looks like a dev server. Make sure it is running and reachable from this device.</p>"
        else ""
        val safeUrl = TextUtils.htmlEncode(url).replace("\"", "&quot;")
        val safeHost = TextUtils.htmlEncode(host)
        val safeDescription = TextUtils.htmlEncode(description.toString())
        return """<!doctype html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>$safeHost</title>
<style>
  :root { color-scheme: dark; }
  body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
         background: #0e0f12; color: #e8eaed; font: 15px/1.55 system-ui, -apple-system, sans-serif; }
  main { max-width: 520px; padding: 28px 24px; }
  .icon { width: 44px; height: 44px; border-radius: 12px; background: #1f2228; color: #ffb547;
          display: flex; align-items: center; justify-content: center; font-size: 22px; margin-bottom: 18px; }
  h1 { font-size: 21px; margin: 0 0 6px; }
  .host { color: #5ab0ff; word-break: break-all; }
  .code { color: #6b7078; font: 12px/1.4 ui-monospace, monospace; margin: 10px 0 18px; }
  .desc { color: #9aa0a6; margin: 0 0 18px; }
  .hint { color: #9aa0a6; background: #17191e; border: 1px solid #2a2e36; border-radius: 10px;
          padding: 12px 14px; margin: 0 0 20px; font-size: 13px; }
  a.button { display: inline-block; background: #5ab0ff; color: #0e0f12; font-weight: 600;
             text-decoration: none; padding: 10px 18px; border-radius: 20px; }
  .url { color: #6b7078; font: 11px/1.5 ui-monospace, monospace; word-break: break-all; margin-top: 22px; }
</style></head>
<body><main>
  <div class="icon">!</div>
  <h1>Couldn't load <span class="host">$safeHost</span></h1>
  <div class="code">$safeDescription (error $code)</div>
  <p class="desc">The connection failed. Check your network, the address, or whether the server is reachable.</p>
  $hint
  <a class="button" href="$safeUrl">Retry</a>
  <div class="url">$safeUrl</div>
</main></body></html>"""
    }
}
