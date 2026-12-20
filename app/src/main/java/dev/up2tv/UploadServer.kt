package dev.up2tv

import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

fun formatSize(bytes: Long): String = when {
    bytes >= (1L shl 30) -> String.format(Locale.ROOT, "%.2f GiB", bytes / 1073741824.0)
    bytes >= (1L shl 20) -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

data class TransferState(
    val message: String = "等待上传文件",
    val received: Long = 0,
    val total: Long = 0,
    val busy: Boolean = false,
    val ready: Boolean = false,
    val savedDownload: Boolean? = null,
    val bytesPerSecond: Long = 0,
)

data class StoredPackage(val file: File, val name: String)

/** 一次接收会话：凭证、连接和临时文件均随会话结束失效。 */
class UploadServer(
    private val address: String,
    private val directory: File,
    private val assets: (String) -> ByteArray,
    private val validateApk: (File) -> String?,
    private val changed: (TransferState) -> Unit,
    private val saveDownload: (String, (OutputStream) -> Unit) -> Unit,
    private val freeBytes: (isApk: Boolean) -> Long = { directory.usableSpace },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    port: Int = 0,
) : NanoHTTPD(address, port) {
    companion object {
        const val RESERVE_BYTES = 32L * 1024 * 1024
        const val IDLE_TIMEOUT = 30_000

        fun listPackages(directory: File): List<StoredPackage> = directory.listFiles()
            ?.filter { it.isFile && it.extension.equals("apk", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { file ->
                val metadata = File(directory, "${file.name}.name")
                val name = runCatching { metadata.readText(Charsets.UTF_8) }
                    .getOrNull()?.takeIf { it.isNotBlank() } ?: file.name
                StoredPackage(file, name)
            }.orEmpty()
    }

    private val random = SecureRandom()
    val token: String = ByteArray(24).also(random::nextBytes)
        .joinToString("") { "%02x".format(it) }
    val pin: String = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000))
    val url: String get() = "http://$address:$listeningPort"
    @Volatile private var closed = false
    @Volatile private var receiving = false
    @Volatile var state = TransferState(ready = listPackages(directory).isNotEmpty())
        private set
    private var failedPins = 0
    private var lockedUntil = 0L

    init {
        require(directory.isDirectory)
        setAsyncRunner(object : DefaultAsyncRunner() {
            @Synchronized override fun exec(handler: ClientHandler) {
                if (running.size >= 8) handler.close() else super.exec(handler)
            }
        })
    }

    override fun serve(session: IHTTPSession): Response {
        if (closed) return reply(Response.Status.SERVICE_UNAVAILABLE, "接收已关闭，请在电视上重新开启。")
        val host = "$address:$listeningPort"
        val origin = session.headers["origin"]
        if (session.headers["host"] != host || (origin != null && origin != "http://$host")) {
            return reply(Response.Status.FORBIDDEN, "请使用电视显示的地址访问。")
        }
        if (session.method == Method.GET) {
            val asset = when (session.uri) {
                "/" -> "index.html" to "text/html; charset=utf-8"
                "/app.js" -> "app.js" to "application/javascript; charset=utf-8"
                "/style.css" -> "style.css" to "text/css; charset=utf-8"
                else -> return reply(Response.Status.NOT_FOUND, "页面不存在。")
            }
            return try {
                val bytes = assets(asset.first)
                secure(newFixedLengthResponse(Response.Status.OK, asset.second, bytes.inputStream(), bytes.size.toLong()))
            } catch (_: IOException) {
                reply(Response.Status.INTERNAL_ERROR, "页面加载失败，请重新开启接收。")
            }
        }
        if (session.method != Method.POST) {
            return reply(Response.Status.METHOD_NOT_ALLOWED, "不支持此操作。")
        }
        if (session.headers.containsKey("transfer-encoding")) {
            return reply(Response.Status.BAD_REQUEST, "请使用支持固定文件大小的浏览器上传。")
        }
        if (session.uri == "/pair") return pair(session)
        if (session.uri != "/upload" && session.uri != "/check") return reply(Response.Status.NOT_FOUND, "操作不存在。")
        if (!MessageDigest.isEqual(token.toByteArray(), session.headers["x-up2tv-token"].orEmpty().toByteArray())) {
            return reply(Response.Status.UNAUTHORIZED, "连接已失效，请重新扫码或输入电视上的连接码。")
        }
        return receive(session)
    }

    @Synchronized private fun pair(session: IHTTPSession): Response {
        if (clock() < lockedUntil) return reply(Response.Status.FORBIDDEN, "尝试过于频繁，请 60 秒后再试。")
        val supplied = session.headers["x-up2tv-pin"].orEmpty().toByteArray()
        if (!MessageDigest.isEqual(pin.toByteArray(), supplied)) {
            failedPins++
            if (failedPins >= 5) {
                lockedUntil = clock() + 60_000
                failedPins = 0
            }
            return reply(Response.Status.UNAUTHORIZED, "连接码不正确，请查看电视屏幕。")
        }
        failedPins = 0
        return reply(Response.Status.OK, token)
    }

    private fun receive(session: IHTTPSession): Response {
        val checking = session.uri == "/check"
        val length = session.headers[if (checking) "x-file-size" else "content-length"]?.toLongOrNull()
            ?: return reply(Response.Status.LENGTH_REQUIRED, "无法读取文件大小，请更换浏览器。")
        if (length <= 0) {
            return reply(Response.Status.PAYLOAD_TOO_LARGE, "请选择非空文件。")
        }
        val name = try {
            URLDecoder.decode(session.headers["x-file-name"].orEmpty(), "UTF-8")
        } catch (_: IllegalArgumentException) {
            return reply(Response.Status.BAD_REQUEST, "文件名无效。")
        }
        val isApk = name.endsWith(".apk", ignoreCase = true)
        // APK 用内部生成的文件名，只有公共目录需要校验实际落盘的文件名。
        val invalidDownload = !isApk && (name.isBlank() || name.startsWith(".") ||
            name.endsWith(".") || name != name.trim() || name.toByteArray().size > 255)
        if (invalidDownload || name.length > 255 ||
            name.any { it.code < 32 || it == '/' || it == '\\' } ||
            session.headers["content-type"] != "application/octet-stream"
        ) {
            return reply(Response.Status.BAD_REQUEST, "文件名或上传格式无效。")
        }
        synchronized(this) {
            if (closed) return reply(Response.Status.SERVICE_UNAVAILABLE, "接收已关闭。")
            if (receiving) {
                return reply(Response.Status.CONFLICT, "电视上已有上传任务，请等待当前上传完成。")
            }
            val available = (freeBytes(isApk) - RESERVE_BYTES).coerceAtLeast(0)
            if (length > available) {
                return reply(Response.Status.BAD_REQUEST, "电视空间不足，可上传 ${formatSize(available)}，文件大小 ${formatSize(length)}。")
            }
            if (checking) return reply(Response.Status.OK, "空间充足")
            receiving = true
            update(TransferState("正在接收 $name", total = length, busy = true))
        }
        var partial: File? = null
        var metadataTemp: File? = null
        try {
            fun transfer(output: OutputStream) {
                val buffer = ByteArray(512 * 1024)
                var written = 0L
                var lastCheck = clock()
                var checkedAt = 0L
                var lastUpdate = lastCheck
                var lastBytes = 0L
                while (written < length) {
                    val target = minOf(buffer.size.toLong(), length - written).toInt()
                    var count = 0
                    // 合并套接字短读，避免每次只收到几 KiB 就写盘。
                    while (count < target) {
                        if (closed) throw IOException("接收已关闭")
                        val read = session.inputStream.read(buffer, count, target - count)
                        if (read < 0) throw IOException("上传中断")
                        count += read
                        val now = clock()
                        val received = written + count
                        if (now - lastUpdate >= 500 || received == length) {
                            val speed = (received - lastBytes) * 1000 / (now - lastUpdate).coerceAtLeast(1)
                            update(TransferState("正在接收 $name", received, length, busy = true, bytesPerSecond = speed))
                            lastUpdate = now
                            lastBytes = received
                        }
                    }
                    if (closed) throw IOException("接收已关闭")
                    // 按字节和时间双重限制检查间隔，最后一块写入前再确认余量。
                    val now = clock()
                    if (written - checkedAt >= 4L * 1024 * 1024 || now - lastCheck >= 1000 || written + count == length) {
                        if (length - written > freeBytes(isApk) - RESERVE_BYTES) throw IOException("电视剩余空间不足")
                        checkedAt = written
                        lastCheck = now
                    }
                    output.write(buffer, 0, count)
                    written += count
                }
                if (closed) throw IOException("接收已关闭")
            }
            if (!isApk) {
                try {
                    saveDownload(name, ::transfer)
                } catch (_: SecurityException) {
                    throw IOException("请在电视上允许存储权限后重试。")
                } catch (_: RuntimeException) {
                    throw IOException("无法写入 Download/Up2TV，请检查电视存储。")
                }
                val message = "已保存到 Download/Up2TV/"
                update(TransferState(message, length, length, ready = packages().isNotEmpty(), savedDownload = true))
                return reply(Response.Status.OK, message)
            }
            partial = File.createTempFile("upload-", ".part", directory)
            partial.outputStream().use(::transfer)
            val description = validateApk(partial!!)
                ?: throw IOException("不是有效的 APK，或安装包格式不受此电视支持")
            val packageFile = File(directory, "${partial!!.name.removeSuffix(".part")}.apk")
            val metadata = File(directory, "${packageFile.name}.name")
            metadataTemp = File(directory, "${metadata.name}.part")
            metadataTemp!!.writeText(name, Charsets.UTF_8)
            synchronized(this) {
                if (closed) throw IOException("接收已关闭")
                if (!partial!!.renameTo(packageFile)) throw IOException("无法保存安装包，请清理空间后重试")
                if (!metadataTemp!!.renameTo(metadata)) {
                    packageFile.delete()
                    throw IOException("无法保存安装包，请清理空间后重试")
                }
                update(TransferState(description, length, length, ready = true, savedDownload = false))
            }
            return reply(Response.Status.OK, "上传完成，请在电视上确认安装。")
        } catch (_: SocketTimeoutException) {
            update(TransferState("上传超时，请保持网页在前台并重试。"))
            return reply(Response.Status.REQUEST_TIMEOUT, "上传超时，请保持网页在前台并重试。")
        } catch (error: IOException) {
            val message = error.message?.takeIf { it in listOf(
                "请在电视上允许存储权限后重试。", "无法写入 Download/Up2TV，请检查电视存储。",
                "接收已关闭", "上传中断", "电视剩余空间不足",
                "不是有效的 APK，或安装包格式不受此电视支持", "无法保存安装包，请清理空间后重试",
            ) } ?: "传输失败，请检查网络和电视空间后重试。"
            update(TransferState(message))
            return reply(Response.Status.BAD_REQUEST, message)
        } finally {
            partial?.delete()
            metadataTemp?.delete()
            receiving = false
        }
    }

    fun packages(): List<StoredPackage> = listPackages(directory)

    @Synchronized fun deletePackage(file: File): Boolean {
        if (receiving) return false
        val sameDirectory = runCatching { file.canonicalFile.parentFile == directory.canonicalFile }.getOrDefault(false)
        if (!sameDirectory || !file.isFile || !file.extension.equals("apk", ignoreCase = true)) return false
        if (!file.delete()) return false
        File(directory, "${file.name}.name").delete()
        val remaining = listPackages(directory)
        update(TransferState(if (remaining.isEmpty()) "等待上传文件" else "已保存 ${remaining.size} 个安装包", ready = remaining.isNotEmpty()))
        return true
    }

    private fun update(next: TransferState) {
        state = next
        changed(next)
    }

    override fun stop() {
        synchronized(this) { closed = true }
        // 2.3.1 的 stop 会关闭活动 socket，使阻塞中的上传读操作退出。
        super.stop()
    }

    private fun reply(status: Response.Status, text: String) =
        secure(newFixedLengthResponse(status, "text/plain; charset=utf-8", text))

    private fun secure(response: Response): Response = response.apply {
        closeConnection(true)
        addHeader("Cache-Control", "no-store")
        addHeader("Referrer-Policy", "no-referrer")
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("X-Frame-Options", "DENY")
        addHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'")
    }
}
