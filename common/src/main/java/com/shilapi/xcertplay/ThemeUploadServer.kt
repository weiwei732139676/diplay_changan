package com.shilapi.xcertplay

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Local HTTP page for uploading a theme zip from the phone (Safari, no app needed).
 *
 * Routes (all require the token shown on the head unit):
 *   GET  /?t=TOKEN            upload page
 *   GET  /list?t=TOKEN        {"themes":[{"name":..,"files":..}]}
 *   PUT  /upload?t=TOKEN&name=xx.zip   raw zip body -> extracted under the DiPlay theme folder
 *
 * The theme folder is the same one the dashboard theme picker reads
 * ([CustomThemeRepository.themesDir]), so an upload shows up in the existing theme list without any
 * storage permission or path setting.
 */
class ThemeUploadServer(
    private val token: String,
    private val themesDir: () -> File?,
    private val listener: Listener,
) {

    interface Listener {
        fun onLog(message: String)
        fun onInstalled(name: String, files: Int)
    }

    private val tag = "DiPlay-ThemeUpload"
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    /** Binds the first free port in [PREFERRED_PORT, PREFERRED_PORT+10]. */
    fun start(): Int {
        if (isRunning) return port
        var lastError: IOException? = null
        for (candidate in PREFERRED_PORT until PREFERRED_PORT + 11) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(candidate), 8)
                serverSocket = socket
                port = candidate
                isRunning = true
                acceptThread = Thread({ acceptLoop() }, "theme-upload-accept").apply {
                    isDaemon = true
                    start()
                }
                log("服务已启动，端口 $candidate，目录 ${themeDirOrNull()?.absolutePath ?: "unknown"}")
                return candidate
            } catch (error: IOException) {
                lastError = error
                runCatching { socket.close() }
            }
        }
        throw lastError ?: IOException("no free port")
    }

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        log("服务已停止")
    }

    private fun acceptLoop() {
        while (isRunning) {
            val client = try {
                serverSocket?.accept()
            } catch (error: IOException) {
                if (isRunning) log("accept 失败：${error.message}")
                null
            } ?: continue
            Thread({ handle(client) }, "theme-upload-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    // ------------------------------------------------------------------ request handling

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeText(output, 400, "text/plain; charset=utf-8", "bad request line")
                return
            }
            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]
            val headers = readHeaders(input)

            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
            }

            val path = target.substringBefore('?')
            val params = parseQuery(target.substringAfter('?', ""))
            if (!authorized(params)) {
                writeText(output, 403, "text/plain; charset=utf-8",
                    "令牌无效。请用中控屏幕上显示的完整地址（带 ?t=...）打开。")
                return
            }

            when {
                method == "GET" || method == "HEAD" -> when (path) {
                    "/", "/index.html" -> writeText(output, 200, "text/html; charset=utf-8", pageHtml())
                    "/list" -> writeText(output, 200, "application/json; charset=utf-8", listJson())
                    "/favicon.ico" -> writeText(output, 204, "text/plain", "")
                    else -> writeText(output, 404, "text/plain; charset=utf-8", "not found")
                }
                method == "PUT" && path == "/upload" -> handleUpload(input, output, headers, params)
                else -> writeText(output, 405, "text/plain; charset=utf-8", "method not allowed")
            }
        } catch (error: Throwable) {
            log("请求处理失败：${error.javaClass.simpleName} ${error.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        params: Map<String, String>,
    ) {
        val rawName = params["name"] ?: headers["x-filename"]
        val safe = safeName(rawName)
        if (safe.isEmpty()) {
            writeJson(output, 400, "{\"ok\":false,\"error\":\"缺少主题包文件名\"}")
            return
        }
        val length = headers["content-length"]?.toLongOrNull() ?: -1L
        if (length <= 0) {
            writeJson(output, 411, "{\"ok\":false,\"error\":\"缺少 Content-Length\"}")
            return
        }
        if (length > MAX_BODY_BYTES) {
            writeJson(output, 413, "{\"ok\":false,\"error\":\"主题包超过 ${MAX_BODY_BYTES / 1048576} MB\"}")
            return
        }
        val root = themesDir()
        if (root == null) {
            writeJson(output, 500, "{\"ok\":false,\"error\":\"主题目录不可用\"}")
            return
        }
        if (!root.isDirectory && !root.mkdirs()) {
            writeJson(output, 500, "{\"ok\":false,\"error\":\"无法创建主题目录\"}")
            return
        }
        val incoming = File(root, ".incoming").apply { if (!isDirectory) mkdirs() }
        val zipFile = File(incoming, "$safe-${System.currentTimeMillis()}.zip")
        try {
            FileOutputStream(zipFile).use { fileOut ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (copied < length) {
                    val want = minOf(buffer.size.toLong(), length - copied).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read <= 0) break
                    fileOut.write(buffer, 0, read)
                    copied += read
                }
                if (copied < length) {
                    writeJson(output, 400,
                        "{\"ok\":false,\"error\":\"上传中断（收到 $copied / $length 字节）\"}")
                    return
                }
            }
            log("收到主题包 $safe.zip，${zipFile.length() / 1024} KB，开始校验")
            val error = install(zipFile, root, safe)
            if (error != null) {
                writeJson(output, 400, "{\"ok\":false,\"error\":\"${escape(error)}\"}")
                return
            }
            val target = File(root, safe)
            val files = countFiles(target)
            log("已安装主题：${target.absolutePath}")
            writeJson(output, 200,
                "{\"ok\":true,\"theme\":\"${escape(safe)}\",\"files\":$files," +
                    "\"dir\":\"${escape(target.absolutePath)}\"}")
            listener.onInstalled(safe, files)
        } finally {
            if (zipFile.exists()) zipFile.delete()
        }
    }

    /** Validates and unpacks the zip into themesDir/&lt;safe&gt;. Returns a user-facing error or null. */
    private fun install(zipFile: File, root: File, safe: String): String? {
        val entries = ArrayList<Triple<String, ByteArray, Int>>()
        var total = 0L
        val zip = ZipInputStream(BufferedInputStream(FileInputStream(zipFile)), Charsets.UTF_8)
        try {
            while (true) {
                val entry: ZipEntry = zip.nextEntry ?: break
                val raw = entry.name.replace('\\', '/')
                if (raw.endsWith("/")) continue
                val normalized = normalize(raw) ?: return "主题包内存在非法路径：$raw"
                val ext = normalized.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in ALLOWED_EXT) return "主题包内含不允许的文件类型：$normalized"
                if (entries.size >= MAX_ENTRIES) return "主题包内文件过多（上限 $MAX_ENTRIES）"
                val data = readAll(zip, MAX_ENTRY_BYTES)
                    ?: return "主题包内有文件超过 ${MAX_ENTRY_BYTES / 1048576} MB：$normalized"
                total += data.size
                if (total > MAX_UNCOMPRESSED_BYTES) {
                    return "主题包解压后超过 ${MAX_UNCOMPRESSED_BYTES / 1048576} MB"
                }
                entries.add(Triple(normalized, data, data.size))
            }
        } finally {
            runCatching { zip.close() }
        }
        if (entries.isEmpty()) return "主题包是空的"

        // The theme maker can export either theme.json at the root or one wrapper folder around it.
        val prefix = commonPrefix(entries.map { it.first })
        if (prefix.isNotEmpty()) {
            val stripped = entries.mapNotNull { (path, data, _) ->
                if (!path.startsWith(prefix)) return@mapNotNull null
                Triple(path.substring(prefix.length), data, data.size)
            }
            if (stripped.size == entries.size) {
                entries.clear()
                entries.addAll(stripped)
            }
        }
        if (entries.none { it.first == "theme.json" }) {
            return "主题包里没有 theme.json（制作器导出的 zip 应包含它）"
        }

        val staging = File(root, ".staging-${System.nanoTime()}")
        if (!staging.mkdirs()) return "无法创建解压目录"
        try {
            for ((path, data, _) in entries) {
                val dest = File(staging, path)
                if (!dest.canonicalPath.startsWith(staging.canonicalPath + File.separator)) {
                    return "主题包内存在非法路径：$path"
                }
                dest.parentFile?.let { parent ->
                    if (!parent.isDirectory && !parent.mkdirs()) return "无法创建子目录：$path"
                }
                FileOutputStream(dest).use { output -> output.write(data) }
            }
            val target = File(root, safe)
            if (target.exists()) deleteTree(target)
            if (!staging.renameTo(target)) {
                if (!copyTree(staging, target)) return "无法写入目标目录"
            }
            return null
        } finally {
            if (staging.exists()) deleteTree(staging)
        }
    }

    private fun commonPrefix(paths: List<String>): String {
        var prefix: String? = null
        for (path in paths) {
            val slash = path.indexOf('/')
            if (slash <= 0) return ""
            val head = path.substring(0, slash + 1)
            if (prefix == null) prefix = head else if (prefix != head) return ""
        }
        return prefix ?: ""
    }

    // ------------------------------------------------------------------ helpers

    private fun themeDirOrNull(): File? = runCatching { themesDir() }.getOrNull()

    private fun authorized(params: Map<String, String>): Boolean {
        val given = params["t"] ?: return false
        if (given.length != token.length) return false
        var diff = 0
        for (index in token.indices) diff = diff or (token[index].code xor given[index].code)
        return diff == 0
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            runCatching {
                out[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
            }
        }
        return out
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var previous = -1
        while (true) {
            val current = input.read()
            if (current < 0) {
                return if (buffer.size() == 0) null else buffer.toString("UTF-8")
            }
            if (current == '\n'.code) {
                val text = buffer.toString("UTF-8")
                return if (previous == '\r'.code) text.dropLast(1) else text
            }
            buffer.write(current)
            previous = current
            if (buffer.size() > 16 * 1024) return null
        }
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }
        return headers
    }

    private fun writeText(output: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun writeJson(output: OutputStream, code: Int, body: String) =
        writeText(output, code, "application/json; charset=utf-8", body)

    private fun escape(value: String?): String {
        if (value == null) return ""
        val out = StringBuilder(value.length + 8)
        for (character in value) {
            when (character) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> out.append(character)
            }
        }
        return out.toString()
    }

    private fun listJson(): String {
        val root = themesDir() ?: return "{\"ok\":true,\"themes\":[]}"
        val children = root.listFiles()?.sortedBy { it.name } ?: emptyList()
        val themes = children.filter { it.isDirectory && !it.name.startsWith(".") }
            .joinToString(",") { child ->
                "{\"name\":\"${escape(child.name)}\",\"files\":${countFiles(child)}}"
            }
        return "{\"ok\":true,\"themes\":[$themes]}"
    }

    private fun pageHtml(): String {
        val dir = escape(themesDir()?.absolutePath ?: "")
        return PAGE.replace("%TOKEN%", token).replace("%DIR%", dir)
    }

    private fun log(message: String) {
        Log.i(tag, message)
        runCatching { listener.onLog(message) }
    }

    companion object {
        const val PREFERRED_PORT = 8090
        private const val MAX_BODY_BYTES = 64 * 1024 * 1024
        private const val MAX_UNCOMPRESSED_BYTES = 256L * 1024 * 1024
        private const val MAX_ENTRIES = 600
        private const val MAX_ENTRY_BYTES = 48 * 1024 * 1024
        private val ALLOWED_EXT = setOf("json", "png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "txt")

        /** IPv4 addresses of the interfaces the phone can reach; Wi-Fi/P2P/AP first. */
        fun localIpv4(): List<String> {
            val found = LinkedHashSet<String>()
            val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
            val list = java.util.Collections.list(interfaces).sortedBy { rank(it.name) }
            for (network in list) {
                if (runCatching { network.isLoopback }.getOrDefault(true)) continue
                if (!runCatching { network.isUp }.getOrDefault(false)) continue
                val name = network.name.orEmpty().lowercase(Locale.US)
                if (name.startsWith("rmnet") || name.startsWith("dummy") || name.startsWith("sit")) continue
                for (address in java.util.Collections.list(network.inetAddresses)) {
                    if (address !is Inet4Address || address.isLoopbackAddress) continue
                    val host = address.hostAddress ?: continue
                    if (host.startsWith("169.254.")) continue
                    found.add(host)
                }
            }
            return found.toList()
        }

        private fun rank(name: String?): Int {
            val lower = name.orEmpty().lowercase(Locale.US)
            return when {
                lower.startsWith("wlan") || lower.startsWith("ap") || lower.startsWith("p2p") -> 0
                lower.startsWith("eth") -> 1
                else -> 2
            }
        }

        /** Rejects absolute paths, "..", drive letters; returns a clean relative path or null. */
        private fun normalize(raw: String): String? {
            if (raw.isEmpty() || raw.startsWith("/")) return null
            if (raw.length > 1 && raw[1] == ':') return null
            val out = StringBuilder()
            for (segment in raw.split('/')) {
                if (segment.isEmpty() || segment == ".") continue
                if (segment == "..") return null
                if (segment.contains('\u0000')) return null
                if (out.isNotEmpty()) out.append('/')
                out.append(segment)
            }
            return if (out.isEmpty()) null else out.toString()
        }

        private fun safeName(raw: String?): String {
            if (raw == null) return ""
            var name = raw.replace('\\', '/').substringAfterLast('/')
            if (name.lowercase(Locale.US).endsWith(".zip")) name = name.dropLast(4)
            val out = StringBuilder()
            for (character in name) {
                if (out.length >= 40) break
                val ok = character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
                    character == '-' || character == '_' || character == '.' ||
                    character.code in 0x4e00..0x9fff
                out.append(if (ok) character else '_')
            }
            val result = out.toString()
            return if (result == "." || result == "..") "" else result
        }

        private fun readAll(input: InputStream, limit: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > limit) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        private fun countFiles(dir: File): Int {
            val children = dir.listFiles() ?: return 0
            return children.sumOf { if (it.isDirectory) countFiles(it) else 1 }
        }

        private fun deleteTree(file: File) {
            if (!file.exists()) return
            file.listFiles()?.forEach { deleteTree(it) }
            if (!file.delete()) Log.w("DiPlay-ThemeUpload", "delete failed: ${file.absolutePath}")
        }

        private fun copyTree(from: File, to: File): Boolean {
            if (from.isDirectory) {
                if (!to.isDirectory && !to.mkdirs()) return false
                return from.listFiles()?.all { copyTree(it, File(to, it.name)) } ?: true
            }
            return runCatching {
                FileInputStream(from).use { input ->
                    FileOutputStream(to).use { output -> input.copyTo(output) }
                }
                true
            }.getOrDefault(false)
        }

        private val PAGE = """
<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>
<meta name='viewport' content='width=device-width,initial-scale=1'>
<title>DiPlay 主题上传</title><style>
body{font-family:-apple-system,'PingFang SC',sans-serif;margin:0;padding:22px;background:#101418;color:#e6edf3}
h1{font-size:23px;margin:0 0 8px}p{color:#9fb0c0;line-height:1.6;margin:8px 0;font-size:15px}
.card{background:#1a2027;border-radius:16px;padding:18px;margin:16px 0}
input[type=file]{width:100%;padding:14px;background:#0d1116;border:1px dashed #3c4a57;border-radius:12px;color:#e6edf3;font-size:16px;box-sizing:border-box}
button{width:100%;padding:16px;margin-top:14px;font-size:17px;border:0;border-radius:12px;background:#2f81f7;color:#fff;font-weight:600}
button:disabled{background:#3c4a57}
.bar{height:8px;background:#0d1116;border-radius:4px;margin-top:14px;overflow:hidden}
.bar>i{display:block;height:100%;width:0;background:#3fb950;transition:width .2s}
#out{white-space:pre-wrap;word-break:break-all;font-size:14px;margin-top:12px;color:#8b949e}
ul{padding-left:18px;color:#9fb0c0}li{margin:4px 0}.ok{color:#3fb950}.err{color:#f85149}
</style></head><body><h1>DiPlay 主题上传</h1>
<p>选择制作器导出的 <b>.zip</b> 主题包，上传后车机会解压到仪表盘主题目录，可直接在「仪表盘」里选择。</p>
<p>解压到：<code style='word-break:break-all'>%DIR%</code></p>
<div class='card'><input id='f' type='file' accept='.zip,application/zip,application/x-zip-compressed'>
<button id='up'>上传到车机</button><div class='bar'><i id='p'></i></div><div id='out'></div></div>
<div class='card'><p>车机上已有的主题：</p><ul id='themes'><li>读取中…</li></ul></div>
<p>令牌 <code>%TOKEN%</code></p><script>
var TOKEN='%TOKEN%';
function refresh(){fetch('/list?t='+encodeURIComponent(TOKEN)).then(function(r){return r.json()})
.then(function(d){var ul=document.getElementById('themes');ul.innerHTML='';
var items=(d&&d.themes)?d.themes:[];if(!items.length){ul.innerHTML='<li>暂无</li>';return;}
for(var i=0;i<items.length;i++){var li=document.createElement('li');
li.textContent=items[i].name+'（'+items[i].files+' 个文件）';ul.appendChild(li);}})
.catch(function(){document.getElementById('themes').innerHTML='<li>读取失败</li>';});}
document.getElementById('up').onclick=function(){var f=document.getElementById('f').files[0];
var out=document.getElementById('out');var bar=document.getElementById('p');
if(!f){out.className='';out.textContent='请先选择 .zip 主题包';return;}
var btn=this;btn.disabled=true;bar.style.width='0%';out.className='';
out.textContent='上传中：'+f.name+'（'+(f.size/1048576).toFixed(1)+' MB）';
var xhr=new XMLHttpRequest();
xhr.open('PUT','/upload?t='+encodeURIComponent(TOKEN)+'&name='+encodeURIComponent(f.name));
xhr.upload.onprogress=function(e){if(e.lengthComputable){bar.style.width=Math.round(e.loaded*100/e.total)+'%';}};
xhr.onload=function(){btn.disabled=false;var d=null;try{d=JSON.parse(xhr.responseText)}catch(e){}
if(d&&d.ok){bar.style.width='100%';out.className='ok';
out.textContent='上传成功：'+d.theme+'（'+d.files+' 个文件）  目录：'+d.dir;refresh();}
else{out.className='err';out.textContent='失败：'+((d&&d.error)||('HTTP '+xhr.status));}};
xhr.onerror=function(){btn.disabled=false;out.className='err';
out.textContent='网络错误：请确认手机与车机在同一网络';};xhr.send(f);};refresh();
</script></body></html>
""".trimIndent()
    }
}
