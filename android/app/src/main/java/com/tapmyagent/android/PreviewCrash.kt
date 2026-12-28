package com.tapmyagent.android

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.os.Build
import java.io.File

// Keep just one local preview report. Never collect messages, arguments or file paths.
internal fun crashSummary(error: Throwable): String = buildString {
    generateSequence(error) { it.cause }.take(4).forEach { cause ->
        appendLine(cause.javaClass.name)
        val frames = cause.stackTrace
        (frames.take(4) + frames.filter { it.className.startsWith("com.tapmyagent.android.") }.take(5))
            .distinct().forEach {
                appendLine(it.className.removePrefix("com.tapmyagent.android.") + "." + it.methodName + "#" + it.lineNumber)
            }
    }
}.take(4096)

internal object PreviewCrash {
    private const val FILE = "preview-exit.txt"

    fun install(app: Application) {
        if (BuildConfig.BUILD_TYPE != "preview") return
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val file = File(app.noBackupFilesDir, FILE)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching {
                    file.writeText(BuildConfig.VERSION_NAME + " · API " + Build.VERSION.SDK_INT + "\n" + crashSummary(error))
                }
            } finally {
                previous.uncaughtException(thread, error)
            }
        }
    }

    fun showIfPresent(activity: Activity) {
        if (BuildConfig.BUILD_TYPE != "preview") return
        val file = File(activity.noBackupFilesDir, FILE)
        if (!file.isFile) return
        val report = runCatching { file.readText() }.getOrNull() ?: return
        AlertDialog.Builder(activity)
            .setTitle("上次闪退 · 仅保存在本机")
            .setMessage(report)
            .setPositiveButton("关闭并清除") { _, _ -> file.delete() }
            .setNegativeButton("稍后查看", null)
            .show()
    }
}
