package com.example.slimapp.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class LanPushServer(
    private val onPushUrl: (String) -> Unit,
    private val onPushContent: (String, String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var running = false

    fun startServer(preferredPort: Int = 8080): Int {
        serverSocket?.let {
            if (!it.isClosed) return it.localPort
        }
        var socket: ServerSocket? = null
        for (p in preferredPort..(preferredPort + 20)) {
            val attempt = runCatching { ServerSocket(p) }.getOrNull()
            if (attempt != null) {
                socket = attempt
                break
            }
        }
        val activeSocket = socket ?: ServerSocket(0)
        serverSocket = activeSocket
        running = true

        executor.execute {
            while (running && !activeSocket.isClosed) {
                val client = runCatching { activeSocket.accept() }.getOrNull() ?: break
                executor.execute { handleClient(client) }
            }
        }
        return activeSocket.localPort
    }

    fun stopServer() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var prev4 = 0
            while (true) {
                val b = input.read()
                if (b == -1) break
                headerBytes.write(b)
                prev4 = ((prev4 shl 8) or (b and 0xFF))
                if (prev4 == 0x0D0A0D0A) break
                if (headerBytes.size() > 32 * 1024) break
            }

            val headerText = headerBytes.toString("UTF-8")
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty()

            var contentLength = 0
            var contentType = ""
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                    if (k == "content-type") contentType = v
                }
            }

            val out = sock.getOutputStream()
            if (method == "GET") {
                val html = buildWebPage("")
                writeHtml(out, html)
                return
            }

            if (method == "POST" && path == "/push") {
                val bodyBytes = readExactBytes(input, contentLength.coerceIn(0, 5 * 1024 * 1024))
                val feedback = processPost(contentType, bodyBytes)
                writeHtml(out, buildWebPage(feedback))
                return
            }

            writeHtml(out, buildWebPage("不支持的请求"))
        }
    }

    private fun processPost(contentType: String, bodyBytes: ByteArray): String {
        if (contentType.startsWith("multipart/form-data", ignoreCase = true)) {
            val boundary = contentType.substringAfter("boundary=", "").trim().trim('"')
            if (boundary.isEmpty()) return "上传格式错误"
            val raw = bodyBytes.toString(Charsets.UTF_8)
            val sections = raw.split("--$boundary")
            for (sec in sections) {
                if (sec.contains("filename=") && sec.contains("\r\n\r\n")) {
                    val fileContent = sec.substringAfter("\r\n\r\n").substringBeforeLast("\r\n").trim()
                    if (fileContent.isNotEmpty()) {
                        onPushContent(fileContent, "局域网上传文件")
                        return "已成功推送文件到电视端并开始解析！"
                    }
                }
            }
            return "未检测到有效的文本内容"
        }

        val form = parseFormUrlEncoded(bodyBytes.toString(Charsets.UTF_8))
        val subUrl = form["url"].orEmpty().trim()
        val rawText = form["content"].orEmpty().trim()
        if (subUrl.isNotEmpty()) {
            onPushUrl(subUrl)
            return "已发送订阅链接至电视端，正在拉取..."
        }
        if (rawText.isNotEmpty()) {
            onPushContent(rawText, "局域网粘贴文本")
            return "已成功推送文本源至电视端！"
        }
        return "请填写订阅链接或文本后再提交"
    }

    private fun parseFormUrlEncoded(raw: String): Map<String, String> {
        val map = HashMap<String, String>()
        raw.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun writeHtml(out: java.io.OutputStream, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun buildWebPage(statusMsg: String): String {
        val alertBlock = if (statusMsg.isNotEmpty()) {
            """<div style="padding:12px;background:#1b5e20;color:#fff;border-radius:8px;margin-bottom:16px;">$statusMsg</div>"""
        } else ""
        return """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>电视直播源推送</title>
              <style>
                body{font-family:sans-serif;background:#111827;color:#f3f4f6;padding:20px;max-width:560px;margin:auto;}
                input,textarea,button{width:100%;box-sizing:border-box;margin-top:8px;margin-bottom:16px;padding:12px;border-radius:8px;border:1px solid #374151;background:#1f2937;color:#fff;font-size:15px;}
                button{background:#2563eb;border:none;font-weight:bold;cursor:pointer;}
                h3{margin-top:24px;margin-bottom:4px;font-size:16px;color:#93c5fd;}
              </style>
            </head>
            <body>
              <h2>电视直播源局域网推送</h2>
              $alertBlock
              <form method="post" action="/push">
                <h3>方式一：粘贴 GitHub / 远程订阅链接</h3>
                <input type="url" name="url" placeholder="https://example.com/live.txt">
                <h3>方式二：直接粘贴 DIYP 直播源文本</h3>
                <textarea name="content" rows="6" placeholder="央视频道,#genre#&#10;CCTV-1 综合,http://..."></textarea>
                <button type="submit">发送到电视端</button>
              </form>
              <form method="post" action="/push" enctype="multipart/form-data">
                <h3>方式三：上传本地 .txt 直播源文件</h3>
                <input type="file" name="file" accept=".txt,text/plain">
                <button type="submit">上传文件到电视端</button>
              </form>
            </body>
            </html>
        """.trimIndent()
    }
}
