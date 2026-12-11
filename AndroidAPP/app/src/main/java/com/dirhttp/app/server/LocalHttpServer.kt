package com.dirhttp.app.server

import android.content.Context
import android.util.Log
import com.dirhttp.app.BuildConfig
import com.dirhttp.app.data.RootStore
import com.dirhttp.app.data.SharedRoot
import com.dirhttp.app.files.DirectoryCounter
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Small HTTP server that exposes only file counts for the selected directories. It never
 * exposes file names or file contents and never enters subdirectories.
 */
class LocalHttpServer(
    context: Context,
    private val preferredPort: Int = DEFAULT_PORT
) {

    private val appContext = context.applicationContext
    private val rootStore = RootStore(appContext)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val clientExecutor = Executors.newFixedThreadPool(8)
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null

    fun start(): Int {
        var lastError: Exception? = null
        for (port in preferredPort..(preferredPort + PORT_ATTEMPTS)) {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port))
                serverSocket = socket
                running = true
                Thread({ acceptLoop(socket) }, "DirHTTP-accept").apply {
                    isDaemon = true
                    start()
                }
                Log.i(TAG, "HTTP server listening on port $port")
                return port
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Port $port is unavailable", e)
            }
        }
        throw IOException(
            "无法绑定端口 $preferredPort-${preferredPort + PORT_ATTEMPTS}",
            lastError
        )
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                if (running) Log.w(TAG, "Accept failed", e)
                return
            } catch (e: IOException) {
                if (running) Log.w(TAG, "Accept failed", e)
                continue
            }

            clients.add(client)
            try {
                clientExecutor.execute {
                    try {
                        handleClient(client)
                    } finally {
                        clients.remove(client)
                        closeQuietly(client)
                    }
                }
            } catch (_: Exception) {
                clients.remove(client)
                closeQuietly(client)
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        clients.forEach { closeQuietly(it) }
        clients.clear()
        clientExecutor.shutdownNow()
        try {
            clientExecutor.awaitTermination(1500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        Log.i(TAG, "HTTP server stopped")
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = CLIENT_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())

        try {
            val requestLine = readLine(input) ?: return
            val parts = requestLine.trim().split(Regex("\\s+"))
            if (parts.size < 3) {
                respondText(output, 400, "GET", "请求格式无效")
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]
            consumeHeaders(input)

            if (method == "OPTIONS") {
                writeHead(
                    output,
                    204,
                    linkedMapOf(
                        "Allow" to "GET, HEAD, OPTIONS",
                        "Content-Length" to "0"
                    )
                )
                output.flush()
                return
            }
            if (method != "GET" && method != "HEAD") {
                respondText(
                    output,
                    405,
                    method,
                    "只支持 GET、HEAD 和 OPTIONS",
                    extraHeaders = mapOf("Allow" to "GET, HEAD, OPTIONS")
                )
                return
            }

            val rawPath = target.substringBefore('?')
            val segments = rawPath.split('/').filter { it.isNotEmpty() }
            dispatch(output, method, segments)
        } catch (e: Exception) {
            Log.w(TAG, "Request failed", e)
            try {
                respondText(output, 500, "GET", "服务器内部错误")
            } catch (_: Exception) {
            }
        } finally {
            try {
                output.flush()
            } catch (_: IOException) {
            }
        }
    }

    private fun dispatch(output: OutputStream, method: String, segments: List<String>) {
        when {
            segments.isEmpty() -> respondHtml(output, method, buildDashboard())

            segments.size == 1 && segments[0] == "api" ->
                respondJson(output, method, buildApiIndex())

            segments.size == 2 && segments[0] == "api" && segments[1] == "roots" ->
                respondJson(output, method, buildRootsJson())

            segments.size == 1 && segments[0] == "favicon.ico" ->
                respondEmpty(output, 204)

            segments.size == 3 && segments[0] == "api" && segments[1] == "roots" -> {
                val root = rootStore.findById(segments[2])
                if (root == null) {
                    respondNotFound(output, method, "目录不存在")
                } else {
                    respondJson(output, method, buildRootJson(root))
                }
            }

            else -> respondNotFound(output, method, "接口不存在")
        }
    }

    private fun buildApiIndex(): JSONObject =
        JSONObject()
            .put("service", "DirHTTP")
            .put("version", BuildConfig.VERSION_NAME)
            .put("description", "统计所选目录当前一层直接包含的文件数量")
            .put("scope", "仅统计直接文件；不进入子目录，不返回文件名")
            .put(
                "endpoints",
                JSONObject()
                    .put("GET /", "浏览器总览页")
                    .put("GET /api", "此接口说明")
                    .put("GET /api/roots", "列出所有共享目录及各自的文件数量")
                    .put("GET /api/roots/{rootId}", "获取单个目录的直接文件数量")
            )

    private fun buildRootsJson(): JSONObject {
        val rootsArray = JSONArray()
        val roots = rootStore.getAll()
        var totalFileCount = 0

        roots.forEach { root ->
            val count = DirectoryCounter.count(appContext, root)
            totalFileCount += count.count
            val item = JSONObject()
                .put("id", root.id)
                .put("name", root.displayName)
                .put("fileCount", count.count)
                .put("apiUrl", "/api/roots/${root.id}")
            count.error?.let { item.put("scanWarning", it) }
            rootsArray.put(item)
        }

        return JSONObject()
            .put("service", "DirHTTP")
            .put("version", BuildConfig.VERSION_NAME)
            .put("rootCount", roots.size)
            .put("totalFileCount", totalFileCount)
            .put("roots", rootsArray)
    }

    private fun buildRootJson(root: SharedRoot): JSONObject {
        val count = DirectoryCounter.count(appContext, root)
        val body = JSONObject()
            .put("service", "DirHTTP")
            .put("id", root.id)
            .put("name", root.displayName)
            .put("fileCount", count.count)
            .put("apiUrl", "/api/roots/${root.id}")
        count.error?.let { body.put("scanWarning", it) }
        return body
    }

    private fun buildDashboard(): String {
        val roots = rootStore.getAll()
        val rows = StringBuilder()
        roots.forEach { root ->
            val count = DirectoryCounter.count(appContext, root)
            val countLabel = if (count.error == null) {
                "${count.count} 个文件"
            } else {
                "${count.count} 个文件（${escapeHtml(count.error)}）"
            }
            rows.append(
                """
                <a class="root" href="/api/roots/${root.id}">
                  <span class="folder">DIR</span>
                  <span class="root-text">
                    <strong>${escapeHtml(root.displayName)}</strong>
                    <small>${escapeHtml(root.id)} · $countLabel</small>
                  </span>
                  <span class="arrow">→</span>
                </a>
                """.trimIndent()
            )
        }
        if (roots.isEmpty()) {
            rows.append("""<p class="empty">还没有共享目录。请在 App 中添加目录。</p>""")
        }

        return """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>目录 HTTP</title>
              <style>
                :root { color-scheme: light dark; --bg:#f3faf7; --card:#fff; --text:#10201c;
                  --muted:#5b6f68; --brand:#006b5d; --line:#d8e8e2; }
                @media (prefers-color-scheme: dark) {
                  :root { --bg:#0e1513; --card:#19221f; --text:#e2ece8; --muted:#a9b8b3;
                    --brand:#82d5c4; --line:#2f3d38; }
                }
                * { box-sizing: border-box; }
                body { margin:0; background:var(--bg); color:var(--text);
                  font-family:system-ui,-apple-system,"Segoe UI",sans-serif; }
                main { max-width:760px; margin:0 auto; padding:36px 20px 56px; }
                h1 { font-size:28px; margin:0 0 6px; letter-spacing:-.02em; }
                .sub { color:var(--muted); margin:0 0 26px; }
                .root { display:flex; align-items:center; gap:14px; background:var(--card);
                  color:inherit; text-decoration:none; border:1px solid var(--line);
                  border-radius:16px; padding:15px 16px; margin:10px 0; }
                .folder { color:var(--brand); font:700 11px/1 ui-monospace,monospace;
                  border:1px solid var(--line); border-radius:7px; padding:7px 6px; }
                .root-text { flex:1; min-width:0; }
                .root-text strong { display:block; font-size:15px; }
                .root-text small { color:var(--muted); font-size:12px; }
                .arrow { color:var(--brand); font-size:18px; }
                .empty { color:var(--muted); background:var(--card); border:1px dashed var(--line);
                  border-radius:16px; padding:20px; }
                .api { margin-top:28px; background:var(--card); border:1px solid var(--line);
                  border-radius:16px; padding:18px 20px; }
                .api h2 { font-size:15px; margin:0 0 12px; }
                code { color:var(--brand); font:12px/1.7 ui-monospace,SFMono-Regular,monospace; }
                .hint { color:var(--muted); font-size:12px; margin-top:18px; }
              </style>
            </head>
            <body>
              <main>
                <h1>目录 HTTP</h1>
                <p class="sub">目录文件计数接口 · v${BuildConfig.VERSION_NAME}</p>
                $rows
                <section class="api">
                  <h2>可用接口</h2>
                  <code>GET /api/roots</code><br>
                  <code>GET /api/roots/{rootId}</code>
                </section>
                <p class="hint">仅统计每个所选目录当前一层直接包含的文件数量，不进入子目录，不返回文件名。请仅在可信网络中使用。</p>
              </main>
            </body>
            </html>
        """.trimIndent()
    }

    private fun consumeHeaders(input: InputStream) {
        var totalChars = 0
        var count = 0
        while (true) {
            val line = readLine(input) ?: break
            totalChars += line.length
            if (totalChars > MAX_HEADER_BYTES || ++count > MAX_HEADERS) {
                throw IOException("HTTP headers too large")
            }
            if (line.isEmpty()) break
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var readAny = false
        while (true) {
            val byte = input.read()
            if (byte == -1) {
                if (!readAny) return null
                break
            }
            readAny = true
            if (byte == '\n'.code) break
            if (byte != '\r'.code) {
                if (buffer.size() >= MAX_LINE_BYTES) throw IOException("HTTP line too long")
                buffer.write(byte)
            }
        }
        return buffer.toString(Charsets.ISO_8859_1.name())
    }

    private fun respondJson(output: OutputStream, method: String, json: JSONObject) {
        respondText(
            output,
            200,
            method,
            json.toString(2),
            "application/json; charset=utf-8"
        )
    }

    private fun respondHtml(output: OutputStream, method: String, html: String) {
        respondText(output, 200, method, html, "text/html; charset=utf-8")
    }

    private fun respondNotFound(output: OutputStream, method: String, message: String) {
        val body = JSONObject().put("error", message)
        respondText(
            output,
            404,
            method,
            body.toString(),
            "application/json; charset=utf-8"
        )
    }

    private fun respondText(
        output: OutputStream,
        status: Int,
        method: String,
        text: String,
        contentType: String = "text/plain; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val body = text.toByteArray(Charsets.UTF_8)
        val headers = linkedMapOf(
            "Content-Type" to contentType,
            "Content-Length" to body.size.toString(),
            "Cache-Control" to "no-store"
        )
        headers.putAll(extraHeaders)
        writeHead(output, status, headers)
        if (method != "HEAD") output.write(body)
        output.flush()
    }

    private fun respondEmpty(output: OutputStream, status: Int) {
        writeHead(
            output,
            status,
            linkedMapOf(
                "Content-Length" to "0",
                "Cache-Control" to "no-store"
            )
        )
        output.flush()
    }

    private fun writeHead(output: OutputStream, status: Int, headers: Map<String, String>) {
        val builder = StringBuilder()
        builder.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        builder.append("Server: DirHTTP/").append(BuildConfig.VERSION_NAME).append("\r\n")
        builder.append("Connection: close\r\n")
        builder.append("Access-Control-Allow-Origin: *\r\n")
        builder.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        builder.append("Access-Control-Allow-Headers: *\r\n")
        builder.append("X-Content-Type-Options: nosniff\r\n")
        headers.forEach { (name, value) ->
            builder.append(name).append(": ").append(sanitizeHeader(value)).append("\r\n")
        }
        builder.append("\r\n")
        output.write(builder.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        else -> "Internal Server Error"
    }

    private fun sanitizeHeader(value: String): String =
        value.replace("\r", " ").replace("\n", " ").take(1024)

    private fun escapeHtml(value: String): String =
        value.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val TAG = "DirHttpServer"
        const val DEFAULT_PORT = 8080
        private const val PORT_ATTEMPTS = 20
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_HEADERS = 100
        private const val CLIENT_TIMEOUT_MS = 15_000
    }
}
