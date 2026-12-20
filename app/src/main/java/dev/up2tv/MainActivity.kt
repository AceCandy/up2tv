package dev.up2tv

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var version: Button
    private lateinit var installedVersion: String
    private var updateTask: Thread? = null
    private var availableUpdate: AppUpdate? = null
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var address: TextView
    private lateinit var pin: TextView
    private lateinit var qr: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var toggle: Button
    private lateinit var packageList: LinearLayout
    private lateinit var packageCount: TextView
    private lateinit var connectivity: ConnectivityManager
    private val directory get() = File(filesDir, "packages")
    private var server: UploadServer? = null
    private var listeningAddress: String? = null
    private var awaitingPermission = false
    private var pendingInstall: File? = null
    private lateinit var packagesTab: Button
    private lateinit var downloadsTab: Button
    private var showingDownloads = false
    private var renderedPackageBusy: Boolean? = null
    private var registered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = checkNetwork()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = checkNetwork()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        version = findViewById(R.id.version)
        installedVersion = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        version.compoundDrawablePadding = (6 * resources.displayMetrics.density).toInt()
        version.setOnClickListener {
            val update = availableUpdate
            if (update == null) checkForUpdate(manual = true) else offerUpdate(update)
        }
        File(cacheDir, "updates").listFiles()?.forEach { it.delete() }
        status = findViewById(R.id.status)
        detail = findViewById(R.id.detail)
        address = findViewById(R.id.address)
        pin = findViewById(R.id.pin)
        qr = findViewById(R.id.qr)
        progress = findViewById(R.id.progress)
        toggle = findViewById(R.id.toggle)
        packageList = findViewById(R.id.package_list)
        packageCount = findViewById(R.id.package_count)
        packagesTab = findViewById(R.id.packages_tab)
        downloadsTab = findViewById(R.id.downloads_tab)
        packagesTab.setOnClickListener { showFiles(false) }
        downloadsTab.setOnClickListener {
            if (needsStoragePermission()) requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            else showFiles(true)
        }
        connectivity = getSystemService(ConnectivityManager::class.java)
        if (!directory.isDirectory && !directory.mkdirs()) {
            status.text = "无法创建接收目录，请检查电视存储空间。"
            toggle.isEnabled = false
        }
        directory.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
        val savedPackages = UploadServer.listPackages(directory)
        if (savedPackages.isNotEmpty()) {
            status.text = "已保存 ${savedPackages.size} 个安装包"
            detail.text = "可继续上传，或选择安装 / 删除"
        }
        renderPackages()
        toggle.setOnClickListener {
            if (server == null) startReceiving() else confirmStop { stopReceiving() }
        }
        toggle.requestFocus()
        try {
            connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), networkCallback)
            registered = true
        } catch (_: RuntimeException) {
            // 部分固件不提供网络回调；开启接收时仍会检查实际地址。
        }
        if (toggle.isEnabled) startReceiving()
    }

    override fun onStart() {
        super.onStart()
        checkNetwork()
        checkForUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        if (showingDownloads) renderPackages(force = true)
        if (awaitingPermission) {
            awaitingPermission = false
            val file = pendingInstall
            pendingInstall = null
            if (file != null && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) launchInstaller(file)
            else status.text = "尚未允许安装。可在系统设置中授权 Up2TV 后重试。"
        }
    }

    // 播放器和安装器会触发 onStop，返回时仍复用同一个接收会话。
    override fun onDestroy() {
        updateTask?.interrupt()
        stopReceiving()
        if (registered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            registered = false
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() = confirmStop { finish() }

    private fun confirmStop(action: () -> Unit) {
        if (server?.state?.busy != true) {
            action()
            return
        }
        AlertDialog.Builder(this).setTitle("停止正在进行的上传？")
            .setMessage("未完成的文件会被清理，下次需要重新上传。")
            .setNegativeButton("继续上传", null)
            .setPositiveButton("停止") { _, _ -> action() }.show()
    }

    private fun localAddress(): String? {
        val network = connectivity.activeNetwork ?: return null
        return connectivity.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }

    private fun checkNetwork() = runOnUiThread {
        if (server != null && localAddress() != listeningAddress) {
            stopReceiving()
            status.text = "网络已变化，请检查连接后重新开启接收。"
        }
    }

    private fun startReceiving() {
        val ip = localAddress()
        if (ip == null) {
            address.text = "网络未连接"
            qr.contentDescription = "网络未连接，无法显示二维码"
            status.text = "未找到局域网 IPv4 地址。请连接 Wi-Fi 或网线后重试。"
            return
        }
        lateinit var active: UploadServer
        fun createServer(port: Int) = UploadServer(ip, directory, { assets.open(it).use { stream -> stream.readBytes() } },
            ::describeApk, { next ->
                runOnUiThread { if (server === active) render(next) }
            }, { name, write ->
                if (needsStoragePermission()) {
                    runOnUiThread { if (server === active) requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1) }
                    throw SecurityException()
                }
                saveDownload(name, write)
            }, ::freeBytes, port = port)
        active = createServer(9527)
        try {
            try {
                active.start(UploadServer.IDLE_TIMEOUT, true)
            } catch (_: BindException) {
                active.stop()
                active = createServer(0)
                active.start(UploadServer.IDLE_TIMEOUT, true)
            }
            server = active
            listeningAddress = ip
            val matrix = QRCodeWriter().encode("${active.url}/#${active.token}", BarcodeFormat.QR_CODE,
                640, 640, mapOf(EncodeHintType.MARGIN to 4))
            val pixels = IntArray(matrix.width * matrix.height) { index ->
                if (matrix[index % matrix.width, index / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
            }
            qr.setImageBitmap(Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888))
            qr.contentDescription = "扫描二维码打开上传网页"
            address.text = active.url
            pin.text = "连接码  ${active.pin}"
            toggle.text = "关闭接收"
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            render(active.state)
        } catch (_: IOException) {
            active.stop()
            server = null
            address.text = "接收未开启"
            status.text = "无法开启接收，请检查网络后重试。"
        }
    }

    private fun stopReceiving() {
        val active = server ?: return
        server = null
        active.stop()
        listeningAddress = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        qr.setImageResource(R.drawable.ic_launcher)
        qr.contentDescription = "接收已关闭"
        address.text = "接收已关闭，旧链接已失效"
        pin.text = ""
        toggle.text = "开启接收"
        progress.visibility = View.GONE
        if (active.state.busy) {
            status.text = "上传已停止，请重新开启接收后再试。"
            detail.text = ""
        } else status.text = "接收已关闭。"
        renderPackages()
    }

    private fun needsStoragePermission() = Build.VERSION.SDK_INT < 29 &&
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    // 与 MediaStore 的主存储卷保持一致，公共存储不可用时禁止上传。
    @Suppress("DEPRECATION")
    private fun freeBytes(isApk: Boolean): Long {
        if (isApk) return directory.usableSpace
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return 0
        return runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(0)
    }

    private fun render(state: TransferState) {
        status.text = state.message
        progress.visibility = if (state.total > 0) View.VISIBLE else View.GONE
        progress.progress = if (state.total > 0) (state.received * 100.0 / state.total).toInt() else 0
        state.savedDownload?.let { showingDownloads = it }
        renderPackages(state.busy, force = state.savedDownload != null)
        if (state.busy) {
            val progressText = "${formatSize(state.received)} / ${formatSize(state.total)}"
            detail.text = when {
                state.received == state.total -> "$progressText · 正在保存"
                state.bytesPerSecond <= 0 -> progressText
                else -> {
                    val seconds = (state.total - state.received + state.bytesPerSecond - 1) / state.bytesPerSecond
                    val eta = if (seconds >= 60) "${seconds / 60} 分 ${seconds % 60} 秒" else "$seconds 秒"
                    "$progressText · ${formatSize(state.bytesPerSecond)}/s · 约剩 $eta"
                }
            }
        }
    }

    private fun showFiles(downloads: Boolean) {
        showingDownloads = downloads
        renderPackages(force = true)
    }

    private fun renderPackages(busy: Boolean = server?.state?.busy == true, force: Boolean = false) {
        if (!force && renderedPackageBusy == busy) return
        renderedPackageBusy = busy
        packagesTab.isSelected = !showingDownloads
        downloadsTab.isSelected = showingDownloads
        if (!busy) {
            val location = if (showingDownloads) "Download/Up2TV/" else "应用私有目录"
            detail.text = "$location · 剩余 ${formatSize(freeBytes(!showingDownloads))}"
        }
        val focusedFile = currentFocus?.tag
        val focusedAction = currentFocus?.id
        packageList.removeAllViews()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        fun addRow(key: Any, title: String?, name: String, bytes: Long, modified: Long,
                   open: () -> Unit, delete: () -> Unit) {
            val row = layoutInflater.inflate(R.layout.package_row, packageList, false)
            row.findViewById<TextView>(R.id.package_title).text = title ?: "无法识别的 APK"
            row.findViewById<TextView>(R.id.package_name).apply {
                text = name
                visibility = if (showingDownloads) View.GONE else View.VISIBLE
            }
            row.findViewById<TextView>(R.id.package_details).text =
                "${formatSize(bytes)} · ${dateFormat.format(Date(modified))}"
            row.findViewById<Button>(R.id.install).apply {
                tag = key
                text = if (showingDownloads) "打开" else "安装"
                contentDescription = "$text $name"
                isEnabled = !busy && title != null
                setOnClickListener { open() }
            }
            row.findViewById<Button>(R.id.delete).apply {
                tag = key
                contentDescription = "删除 $name"
                isEnabled = !busy
                setOnClickListener { delete() }
            }
            packageList.addView(row)
        }
        var empty = if (showingDownloads) "还没有其他文件" else "还没有安装包"
        if (showingDownloads) {
            runCatching { listDownloads() }.onFailure { empty = "无法读取下载目录，请检查存储权限。" }
                .getOrDefault(emptyList()).forEach { item ->
                    addRow(item.uri, item.name, item.name, item.bytes, item.modified,
                        { openDownload(item) }, { confirmDelete(item) })
                }
        } else {
            UploadServer.listPackages(directory).forEach { stored ->
                val file = stored.file
                addRow(file, describeApk(file), stored.name, file.length(), file.lastModified(),
                    { requestInstall(file) }, { confirmDelete(file) })
            }
        }
        val count = packageList.childCount
        packageCount.text = "$count 个"
        if (count == 0) {
            packageList.addView(TextView(this).apply {
                text = empty
                textSize = 17f
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT)
                setTextColor(resources.getColor(R.color.secondary, theme))
            })
        }
        if (focusedFile != null) {
            val tab = if (showingDownloads) downloadsTab else packagesTab
            val action = packageList.findViewWithTag<Button>(focusedFile)?.let {
                (it.parent as View).findViewById<Button>(focusedAction ?: R.id.install)
            }
            if (action?.isEnabled == true) action.requestFocus() else tab.requestFocus()
        }
    }

    private fun openDownload(item: Download) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(item.uri, contentResolver.getType(item.uri) ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri(item.name, item.uri)
            })
        } catch (_: ActivityNotFoundException) {
            status.text = "电视上没有能打开此文件的应用。"
        } catch (_: SecurityException) {
            status.text = "无法访问文件，请检查存储权限。"
        }
    }

    private fun confirmDelete(item: Download) {
        AlertDialog.Builder(this).setTitle("删除文件？")
            .setMessage("将从 Download/Up2TV/ 删除「${item.name}」。")
            .setNegativeButton("保留", null)
            .setPositiveButton("删除") { _, _ ->
                val deleted = server?.state?.busy != true &&
                    runCatching { contentResolver.delete(item.uri, null, null) == 1 }.getOrDefault(false)
                status.text = if (deleted) "文件已删除。" else "暂时无法删除，请刷新后重试。"
                renderPackages(force = true)
            }.show()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this).setTitle("删除安装包？")
            .setMessage("只删除接收到的 APK，不会卸载已安装的应用。")
            .setNegativeButton("保留", null)
            .setPositiveButton("删除") { _, _ ->
                val success = server?.deletePackage(file) ?: deletePackage(file)
                status.text = if (success) "安装包已删除。" else "暂时无法删除，请等待上传结束后重试。"
                renderPackages(force = true)
            }.show()
    }

    private fun deletePackage(file: File): Boolean {
        if (!file.isFile || !file.delete()) return !file.exists()
        File(directory, "${file.name}.name").delete()
        return true
    }

    @Suppress("DEPRECATION")
    private fun describeApk(file: File): String? = try {
        val info = packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        info?.applicationInfo?.let {
            it.sourceDir = file.absolutePath
            it.publicSourceDir = file.absolutePath
            "${it.loadLabel(packageManager)}  ${info.versionName.orEmpty()}"
        }
    } catch (_: RuntimeException) {
        null
    }

    private fun showVersion(hasUpdate: Boolean) {
        version.text = "v$installedVersion"
        version.contentDescription = if (hasUpdate) "有新版本，查看更新" else "当前版本 $installedVersion，检查更新"
        version.setCompoundDrawablesWithIntrinsicBounds(0, 0, if (hasUpdate) R.drawable.update_dot else 0, 0)
    }

    private fun checkForUpdate(manual: Boolean) {
        if (updateTask != null) {
            if (manual) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences("updates", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        showVersion(prefs.getString("availableFor", null) == installedVersion)
        if (!manual && now - prefs.getLong("checked", 0) in 0 until 86_400_000L) return
        prefs.edit().putLong("checked", now).apply()
        if (manual) version.text = "检查中…"
        updateTask = thread {
            val result = runCatching { latestUpdate(installedVersion) }
            runOnUiThread {
                updateTask = null
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (result.isSuccess) {
                    availableUpdate = result.getOrNull()
                    prefs.edit().putString("availableFor", if (availableUpdate != null) installedVersion else null).apply()
                }
                showVersion(prefs.getString("availableFor", null) == installedVersion)
                if (!hasWindowFocus()) return@runOnUiThread
                val update = availableUpdate
                if (update != null && server?.state?.busy != true) offerUpdate(update)
                else if (manual) {
                    val message = when {
                        result.isFailure -> "检查失败，请确认电视能访问 GitHub。"
                        update != null -> "发现新版本，请在上传结束后更新。"
                        else -> "已是最新版本"
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun offerUpdate(update: AppUpdate) {
        if (updateTask != null) return
        if (server?.state?.busy == true) {
            Toast.makeText(this, "请在上传结束后更新。", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle("发现新版本 v${update.version}")
            .setMessage(update.notes.ifBlank { "下载并安装最新正式版？" })
            .setNegativeButton("稍后提醒", null)
            .setPositiveButton("立即更新") { _, _ -> installUpdate(update) }
            .show()
    }

    private fun installUpdate(update: AppUpdate) {
        version.text = "下载中…"
        updateTask = thread {
            val result = runCatching {
                downloadUpdate(update) { percent ->
                    runOnUiThread { version.text = "下载 $percent%" }
                }
            }
            runOnUiThread {
                updateTask = null
                val file = result.getOrNull()
                if (!isDestroyed) showVersion(true)
                if (isDestroyed || isFinishing || !hasWindowFocus()) {
                    file?.delete()
                    return@runOnUiThread
                }
                when {
                    file == null -> Toast.makeText(this, "下载或校验失败，请检查网络和剩余空间。", Toast.LENGTH_LONG).show()
                    server?.state?.busy == true -> {
                        file.delete()
                        Toast.makeText(this, "请在上传结束后更新。", Toast.LENGTH_LONG).show()
                    }
                    else -> requestInstall(file)
                }
            }
        }
    }

    private fun requestInstall(file: File) {
        if (!file.isFile) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this).setTitle("允许 Up2TV 安装应用")
                .setMessage("需要在系统设置中允许来自 Up2TV 的安装。开启后仍由你确认每次安装。")
                .setNegativeButton("取消", null)
                .setPositiveButton("前往设置") { _, _ ->
                    try {
                        pendingInstall = file
                        awaitingPermission = true
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (_: ActivityNotFoundException) {
                        awaitingPermission = false
                        status.text = "此电视没有标准授权页面。请在系统安全设置中允许第三方安装后重试。"
                    } catch (_: SecurityException) {
                        awaitingPermission = false
                        status.text = "系统禁止打开安装授权设置，请检查电视的安全策略。"
                    }
                }.show()
        } else launchInstaller(file)
    }

    private fun launchInstaller(file: File) {
        if (!file.isFile) return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("APK", uri)
            })
            status.text = "已打开系统安装界面。确认结果后，可删除安装包。"
        } catch (_: ActivityNotFoundException) {
            status.text = "系统未提供可用的 APK 安装器，无法通过此应用安装。"
        } catch (_: SecurityException) {
            status.text = "安装被系统拒绝，请检查安装权限或电视固件限制。"
        }
    }
}
