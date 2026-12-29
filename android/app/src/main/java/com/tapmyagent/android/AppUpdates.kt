package com.tapmyagent.android

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import java.util.Base64
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.net.ssl.HttpsURLConnection

private const val REPO = "onetreegrove/tapmyagent"
private const val DOWNLOAD = "https://github.com/$REPO/releases/download/v"

internal fun acceptsUpdate(current: Int, candidate: Int, rc: Boolean, preview: Boolean) =
    candidate > current && (!rc || preview)

internal fun validManifest(pem: String, bytes: ByteArray, signature: ByteArray): Boolean {
    val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pem)))
    val verifier = Signature.getInstance("SHA256withRSA")
    verifier.initVerify(key)
    verifier.update(bytes)
    return verifier.verify(signature)
}

internal fun updateCode(version: String): Long {
    val match = Regex("""v([0-9]{1,2})\.([0-9]{1,3})\.([0-9]{1,3})(?:-rc\.([1-9][0-9]?))?""")
        .matchEntire(version) ?: return -1
    val (major, minor, patch, rc) = match.destructured
    if (rc == "99") return -1
    return ((major.toLong() * 1000 + minor.toLong()) * 1000 + patch.toLong()) * 100 + (rc.toLongOrNull() ?: 99L)
}

class AppUpdates(private val host: MainActivity) {
    private var busy = false
    private val preview get() = "-rc." in BuildConfig.VERSION_NAME

    private fun toast(text: String) = Toast.makeText(host, text, Toast.LENGTH_LONG).show()

    private fun request(url: String, limit: Int, file: File? = null): ByteArray {
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.connectTimeout = 12000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", "TapMyAgent-Android")
        try {
            require(conn.responseCode == 200)
            return conn.inputStream.use { input ->
                val memory = java.io.ByteArrayOutputStream()
                (file?.outputStream() ?: memory).use { output ->
                    val buffer = ByteArray(32768)
                    var total = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= limit)
                        output.write(buffer, 0, n)
                    }
                }
                memory.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun latest(): JSONObject? {
        val list = JSONArray(request("https://api.github.com/repos/$REPO/releases?per_page=30", 4000000).decodeToString())
        val release = (0 until list.length()).map { list.getJSONObject(it) }.filter {
            !it.getBoolean("draft") && (preview || !it.getBoolean("prerelease")) &&
                updateCode(it.getString("tag_name")) > BuildConfig.VERSION_CODE &&
                (preview || "-rc." !in it.getString("tag_name")) &&
                it.getJSONArray("assets").let { files ->
                    (0 until files.length()).any { i -> files.getJSONObject(i).getString("name") == "update.json" }
                }
        }.maxByOrNull { updateCode(it.getString("tag_name")) } ?: return null
        val version = release.getString("tag_name").drop(1)
        val envelope = JSONObject(request("$DOWNLOAD$version/update.json", 65536).decodeToString())
        val bytes = Base64.getDecoder().decode(envelope.getString("payload"))
        val pem = host.resources.openRawResource(R.raw.update_public).bufferedReader().useLines { lines ->
            lines.filterNot { it.startsWith("---") }.joinToString("")
        }
        require(validManifest(pem, bytes, Base64.getDecoder().decode(envelope.getString("signature"))))
        val info = JSONObject(bytes.decodeToString())
        require(info.getString("version") == version && info.getLong("code") == updateCode("v$version"))
        return info.takeIf { acceptsUpdate(BuildConfig.VERSION_CODE, it.getInt("code"), "-rc." in version, preview) }
    }

    fun check(manual: Boolean) {
        if (BuildConfig.BUILD_TYPE != "release" || busy) return
        busy = true
        host.lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) { latest() }
                if (host.isFinishing || host.isDestroyed) return@launch
                if (info == null) {
                    if (manual) toast("当前通道没有新版本")
                } else {
                    AlertDialog.Builder(host).setTitle("发现新版本 " + info.getString("version"))
                        .setMessage(info.getString("notes"))
                        .setNegativeButton("稍后", null)
                        .setPositiveButton("下载安装") { _, _ -> install(info) }.show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (manual) toast("检查更新失败，请检查 GitHub 连接或更新签名")
            } finally { busy = false }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifiedFile(info: JSONObject): File {
        val version = info.getString("version")
        val file = File(host.cacheDir, "updates/update.apk")
        file.parentFile?.mkdirs()
        request("$DOWNLOAD$version/TapMyAgent-Android-$version.apk", 200000000, file)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == info.getString("android"))
        val pm = host.packageManager
        val apk = requireNotNull(pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES))
        require(apk.packageName == host.packageName && apk.versionCode == info.getInt("code") && apk.versionName == version)
        val installed = pm.getPackageInfo(host.packageName, PackageManager.GET_SIGNATURES)
        require(requireNotNull(apk.signatures).single() == requireNotNull(installed.signatures).single())
        return file
    }

    private fun install(info: JSONObject) {
        if (busy) return
        busy = true
        host.lifecycleScope.launch {
            try {
                if (!host.packageManager.canRequestPackageInstalls()) {
                    toast("请允许安装此来源的应用，再次检查更新即可安装")
                    host.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${host.packageName}".toUri()))
                    return@launch
                }
                toast("正在下载并验证安装包")
                val file = withContext(Dispatchers.IO) { verifiedFile(info) }
                val uri = FileProvider.getUriForFile(host, "${host.packageName}.fileprovider", file)
                host.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast("下载、校验或启动安装失败，已保留原版本")
            } finally { busy = false }
        }
    }
}
