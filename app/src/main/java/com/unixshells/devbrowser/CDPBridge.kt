package com.unixshells.devbrowser

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Bridges Chrome DevTools Protocol between the WebView's Unix domain socket
 * and local TCP ports that the DevTools frontend can connect to.
 *
 * Handles the origin check issue: WebView's CDP server rejects WebSocket
 * connections from origins it doesn't trust. We intercept the HTTP upgrade
 * request and remove the Origin header so the connection is accepted.
 */
class CDPBridge(
    private val httpPort: Int = 9222,
    private val wsPort: Int = 9223,
    /** Also listen here (the phone's Tailscale address) so other devices can debug it. */
    private val remoteAddress: InetAddress? = null
) {
    companion object {
        private const val TAG = "CDPBridge"
        private const val BUFFER_SIZE = 65536

        /** The phone's Tailscale (CGNAT 100.64.0.0/10) IPv4 address, if the VPN is up. */
        fun tailscaleAddress(): InetAddress? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { a ->
                    val b = a.address
                    b.size == 4 && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
                }
        } catch (e: Exception) {
            null
        }
    }

    private val servers = java.util.concurrent.CopyOnWriteArrayList<ServerSocket>()

    private var socketName: String? = null
    @Volatile private var running = false

    fun start(pid: Int) {
        socketName = "webview_devtools_remote_$pid"
        running = true
        Log.d(TAG, "Starting CDP bridge - HTTP:$httpPort WS:$wsPort socket:$socketName")

        val loopback = InetAddress.getByName("127.0.0.1")
        thread(name = "cdp-http", isDaemon = true) { runProxy(httpPort, loopback) }
        thread(name = "cdp-ws", isDaemon = true) { runProxy(wsPort, loopback) }
        remoteAddress?.let { addr ->
            thread(name = "cdp-remote", isDaemon = true) { runProxy(httpPort, addr) }
        }

        Log.d(TAG, "CDP bridge started")
    }

    fun stop() {
        running = false
        servers.forEach { try { it.close() } catch (_: Exception) {} }
        servers.clear()
        Log.d(TAG, "CDP bridge stopped")
    }

    private fun runProxy(port: Int, bindAddress: InetAddress) {
        try {
            val server = ServerSocket(port, 50, bindAddress)
            servers.add(server)
            server.reuseAddress = true
            Log.d(TAG, "Proxy listening on port $port")

            while (running) {
                val client: Socket
                try {
                    client = server.accept()
                } catch (e: IOException) {
                    if (running) Log.e(TAG, "Accept failed on port $port: ${e.message}")
                    break
                }
                thread(name = "cdp-conn-$port", isDaemon = true) {
                    handleConnection(client)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Proxy on port $port failed: ${e.message}")
        }
    }

    private fun handleConnection(client: Socket) {
        val name = socketName ?: return
        var localSocket: LocalSocket? = null

        try {
            localSocket = LocalSocket()
            localSocket.connect(
                LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT)
            )

            Log.d(TAG, "Connected to WebView socket, proxying...")

            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()
            val localIn = localSocket.inputStream
            val localOut = localSocket.outputStream

            // Read the first chunk from the client to check if it's a WebSocket
            // upgrade request. If so, strip the Origin header to bypass the
            // WebView's origin check.
            val firstChunk = ByteArray(BUFFER_SIZE)
            val firstRead = clientIn.read(firstChunk)
            if (firstRead <= 0) {
                client.close()
                localSocket.close()
                return
            }

            val firstData = String(firstChunk, 0, firstRead)

            val modifiedData = if (firstData.contains("Upgrade: websocket", ignoreCase = true)) {
                // Strip the Origin header
                val lines = firstData.split("\r\n").toMutableList()
                val filtered = lines.filter { line ->
                    !line.startsWith("Origin:", ignoreCase = true)
                }
                val result = filtered.joinToString("\r\n")
                Log.d(TAG, "Stripped Origin header from WebSocket upgrade")
                result
            } else {
                firstData
            }

            // Send the (possibly modified) first chunk to WebView
            localOut.write(modifiedData.toByteArray())
            localOut.flush()

            // Now pipe the rest bidirectionally
            val toLocal = thread(name = "cdp-to-local", isDaemon = true) {
                pipe(clientIn, localOut, "client->webview")
            }

            val toClient = thread(name = "cdp-to-client", isDaemon = true) {
                pipe(localIn, clientOut, "webview->client")
            }

            toLocal.join()
            toClient.join()

        } catch (e: Exception) {
            Log.e(TAG, "Connection error: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
            try { localSocket?.close() } catch (_: Exception) {}
        }
    }

    private fun pipe(input: InputStream, output: OutputStream, label: String) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: IOException) {
            // Connection closed
        }
        Log.d(TAG, "Pipe $label closed")
    }
}
