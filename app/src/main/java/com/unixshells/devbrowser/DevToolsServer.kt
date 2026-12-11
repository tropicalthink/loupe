package com.unixshells.devbrowser

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * Local HTTP server that serves the Chrome DevTools frontend files
 * from the app's assets directory.
 *
 * If bundled assets aren't available, it redirects to the hosted
 * Chrome DevTools frontend on appspot.
 */
class DevToolsServer(
    private val context: Context,
    port: Int = 9224
) : NanoHTTPD("127.0.0.1", port) {

    /**
     * Path prefix that changes on every install. Assets under it are cached for a year,
     * so DevTools opens fast after the first time without ever serving stale files.
     */
    val versionPrefix: String by lazy {
        val t = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        } catch (e: Exception) { 0L }
        "/v$t"
    }

    // Constants are in the companion object at the bottom of the class

    private val hasBundledAssets: Boolean by lazy {
        try {
            val files = context.assets.list(DEVTOOLS_ASSETS_PATH)
            files != null && files.isNotEmpty()
        } catch (e: IOException) {
            false
        }
    }

    override fun serve(session: IHTTPSession): Response {
        var uri = session.uri
        val versioned = uri.startsWith("$versionPrefix/")
        if (versioned) uri = uri.removePrefix(versionPrefix)

        // Default entry point
        if (uri == "/" || uri.isEmpty()) {
            uri = "/devtools_app.html"
        }

        // If we have bundled assets, serve them
        if (hasBundledAssets) {
            val resp = serveBundled(uri, session)
            if (versioned && resp.status == Response.Status.OK && !uri.endsWith(".html")) {
                resp.addHeader("Cache-Control", "public, max-age=31536000, immutable")
            } else {
                resp.addHeader("Cache-Control", "no-cache")
            }
            return resp
        }

        // Otherwise redirect to hosted DevTools
        return serveHostedRedirect(uri, session)
    }

    private fun serveBundled(uri: String, @Suppress("UNUSED_PARAMETER") session: IHTTPSession): Response {
        val assetPath = "$DEVTOOLS_ASSETS_PATH${uri}"

        return try {
            val inputStream = context.assets.open(assetPath)
            val mimeType = getMimeType(uri)

            if (uri.endsWith(".html")) {
                val html = inputStream.bufferedReader().use { it.readText() }
                    .replaceFirst("<meta charset=\"utf-8\">", "<meta charset=\"utf-8\">$MOBILE_HEAD")
                    // Allow connecting to remote targets (Node --inspect, Chrome on another machine).
                    .replace("connect-src data:", "connect-src ws: wss: http: https: data:")
                newFixedLengthResponse(Response.Status.OK, mimeType, html)
            } else {
                newChunkedResponse(Response.Status.OK, mimeType, inputStream)
            }
        } catch (e: IOException) {
            // Try as directory index
            try {
                val inputStream = context.assets.open("$assetPath/index.html")
                newChunkedResponse(Response.Status.OK, "text/html", inputStream)
            } catch (e2: IOException) {
                newFixedLengthResponse(
                    Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found: $uri"
                )
            }
        }
    }

    companion object {
        private const val TAG = "DevToolsServer"
        private const val DEVTOOLS_ASSETS_PATH = "devtools_frontend"

        /** Lays DevTools out at phone width instead of a shrunken 980px desktop page. */
        private const val MOBILE_HEAD =
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, user-scalable=no\">" +
            "<link rel=\"stylesheet\" href=\"devbrowser_mobile.css\">" +
            "<script src=\"devbrowser_mobile.js\"></script>" +
            "<script type=\"module\" src=\"devbrowser_bridge.js\"></script>"
        private const val HOSTED_DEVTOOLS_BASE =
            "https://chrome-devtools-frontend.appspot.com/serve/file/@main"

        // Panel hiding script is served from assets/devtools_frontend/devbrowser_hide_panels.js
        // and injected via <script src> tag into devtools_app.html at serve time.
    }

    private fun serveHostedRedirect(uri: String, session: IHTTPSession): Response {
        // For the main HTML page, serve a shim that loads from CDN
        // but connects to our local WebSocket
        if (uri.endsWith(".html")) {
            val wsParam = session.parameters["ws"]?.firstOrNull() ?: ""
            val hostedUrl = "$HOSTED_DEVTOOLS_BASE${uri}" +
                if (wsParam.isNotEmpty()) "?ws=$wsParam" else ""

            val shimHtml = """
                <!DOCTYPE html>
                <html>
                <head>
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <style>
                        body {
                            background: #17191E;
                            color: #E8EAED;
                            font-family: -apple-system, sans-serif;
                            display: flex;
                            align-items: center;
                            justify-content: center;
                            height: 100vh;
                            margin: 0;
                            text-align: center;
                        }
                        .container { padding: 20px; }
                        h2 { color: #5AB0FF; font-size: 18px; }
                        p { color: #888; font-size: 14px; line-height: 1.6; }
                        a { color: #5AB0FF; }
                        .loading { font-size: 24px; margin-bottom: 16px; }
                    </style>
                </head>
                <body>
                    <div class="container">
                        <div class="loading">&#x1f527;</div>
                        <h2>DevTools Frontend Not Bundled</h2>
                        <p>
                            Run the fetch script to bundle DevTools locally:<br>
                            <code>./scripts/fetch-devtools-frontend.sh</code>
                        </p>
                        <p>
                            Or use the hosted version:<br>
                            <a href="$hostedUrl">Open Hosted DevTools</a>
                        </p>
                        <p style="margin-top: 20px; font-size: 12px; color: #555;">
                            The hosted version requires internet access and may<br>
                            have CORS limitations with the local WebSocket proxy.
                        </p>
                    </div>
                </body>
                </html>
            """.trimIndent()

            return newFixedLengthResponse(Response.Status.OK, "text/html", shimHtml)
        }

        // For other resources, proxy/redirect to hosted
        val redirect = newFixedLengthResponse(
            Response.Status.REDIRECT,
            MIME_PLAINTEXT,
            "Redirecting to hosted DevTools"
        )
        redirect.addHeader("Location", "$HOSTED_DEVTOOLS_BASE$uri")
        return redirect
    }

    private fun getMimeType(path: String): String {
        return when {
            path.endsWith(".html") -> "text/html"
            path.endsWith(".js") -> "application/javascript"
            path.endsWith(".mjs") -> "application/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".json") -> "application/json"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".woff") -> "font/woff"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".ttf") -> "font/ttf"
            path.endsWith(".wasm") -> "application/wasm"
            path.endsWith(".map") -> "application/json"
            else -> "application/octet-stream"
        }
    }
}
