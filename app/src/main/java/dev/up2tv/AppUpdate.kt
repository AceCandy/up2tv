package dev.up2tv

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/** 只接受本项目正式发布的三段版本号和对应的签名安装包。 */
internal data class AppUpdate(val version: String, val notes: String, val bytes: Long)

internal fun newerVersion(candidate: String, installed: String): Boolean {
    fun parts(value: String): List<Int> {
        require(value.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
        return value.split('.').map { it.toInt() }
    }
    val a = parts(candidate)
    val b = parts(installed)
    for (i in a.indices) if (a[i] != b[i]) return a[i] > b[i]
    return false
}

private fun <T> fetch(url: String, read: (InputStream) -> T): T {
    val connection = URL(url).openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 10000
        connection.readTimeout = 20000
        connection.setRequestProperty("User-Agent", "Up2TV")
        check(connection.responseCode == 200 && connection.url.protocol == "https")
        return connection.inputStream.use(read)
    } finally {
        connection.disconnect()
    }
}

internal fun latestUpdate(installed: String): AppUpdate? {
    val release = fetch("https://api.github.com/repos/AceCandy/up2tv/releases/latest") {
        JSONObject(it.bufferedReader().readText())
    }
    check(!release.getBoolean("draft") && !release.getBoolean("prerelease"))
    val tag = release.getString("tag_name")
    require(tag.startsWith("v"))
    val version = tag.drop(1)
    if (!newerVersion(version, installed)) return null
    val assets = release.getJSONArray("assets")
    val sizes = (0 until assets.length()).map { assets.getJSONObject(it) }
        .associate { it.getString("name") to it.getLong("size") }
    val name = "Up2TV-$tag.apk"
    val bytes = sizes.getValue(name)
    check(bytes > 0 && sizes.getValue("$name.sha256") > 0)
    return AppUpdate(version, release.optString("body").take(1600), bytes)
}

/** 边下载边检查大小和摘要，避免使用截断或被替换的附件。 */
internal fun copyVerified(input: InputStream, output: OutputStream, bytes: Long, expected: String,
                          progress: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var received = 0L
    var last = -1
    while (true) {
        check(!Thread.currentThread().isInterrupted)
        val count = input.read(buffer)
        if (count < 0) break
        received += count
        check(received <= bytes)
        digest.update(buffer, 0, count)
        output.write(buffer, 0, count)
        val percent = (received * 100 / bytes).toInt()
        if (percent != last) progress(percent)
        last = percent
    }
    check(received == bytes && digest.digest().joinToString("") { "%02x".format(it) } == expected)
}

@Suppress("DEPRECATION")
internal fun Context.downloadUpdate(update: AppUpdate, progress: (Int) -> Unit): File {
    val tag = "v${update.version}"
    val url = "https://github.com/AceCandy/up2tv/releases/download/$tag/Up2TV-$tag.apk"
    val hash = fetch("$url.sha256") { it.bufferedReader().readLine().substringBefore(' ') }
    require(hash.matches(Regex("[a-f0-9]{64}")))
    val folder = File(cacheDir, "updates")
    check(folder.isDirectory || folder.mkdirs())
    check(update.bytes <= folder.usableSpace - UploadServer.RESERVE_BYTES)
    val file = File.createTempFile("update-", ".apk", folder)
    try {
        fetch(url) { input ->
            file.outputStream().use { copyVerified(input, it, update.bytes, hash, progress) }
        }
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else info.signatures
        val installed = packageManager.getPackageInfo(packageName, flags)
        val apk = checkNotNull(packageManager.getPackageArchiveInfo(file.path, flags))
        check(apk.packageName == packageName && apk.versionName == update.version)
        check(PackageInfoCompat.getLongVersionCode(apk) > PackageInfoCompat.getLongVersionCode(installed))
        val current = signers(installed)
        check(!current.isNullOrEmpty() && current.contentEquals(signers(apk)))
        return file
    } catch (error: Exception) {
        file.delete()
        throw error
    }
}
