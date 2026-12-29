package com.tapmyagent.android

import android.content.Intent
import com.tapmyagent.android.ui.screens.servers.ServerEditorViewModel
import com.tapmyagent.android.data.remote.fingerprint
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import androidx.lifecycle.Lifecycle
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.tapmyagent.android.domain.*
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

// An opaque activity in the same task exercises real onStop/onStart without opening any user app.
class CoverActivity : Activity()

class DeviceChecks : Instrumentation() {
    private lateinit var args: Bundle
    private var stage = "setup"
    private val report = Bundle()

    override fun onCreate(arguments: Bundle) {
        args = arguments
        start()
    }

    override fun onStart() {
        try {
            check(targetContext.packageName == "com.tapmyagent.android.deviceqa")
            lateinit var container: AppContainer
            runOnMainSync { container = (targetContext.applicationContext as TapMyAgentApplication).container }
            runBlocking { withTimeout(90_000) { exercise(container) } }
            report.putInt("pid", android.os.Process.myPid())
            report.putString("result", "PASS")
            finish(Activity.RESULT_OK, report)
        } catch (error: Throwable) {
            report.putString("failure", "$stage: ${crashSummary(error).take(380)}")
            finish(Activity.RESULT_CANCELED, report)
        }
    }

    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var offlineUntil = 0L

    // The host supplies one tunnel per TLS connection via adb forward.
    private fun relay(port: Int) {
        val address = InetAddress.getByName("127.0.0.1")
        val incoming = ServerSocket(port, 8, address)
        val tunnel = ServerSocket(args.getString("tunnel")!!.toInt(), 8, address)
        thread(isDaemon = true) {
            while (true) {
                val client = incoming.accept()
                if (SystemClock.elapsedRealtime() < offlineUntil) {
                    client.close()
                    continue
                }
                val upstream = tunnel.accept()
                sockets.add(client)
                upstream.getOutputStream().write(1)
                fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
                    try {
                        val input = from.getInputStream()
                        val output = to.getOutputStream()
                        val buffer = ByteArray(65536)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            Thread.sleep(50)
                            output.write(buffer, 0, read)
                        }
                    } catch (_: java.io.IOException) {
                        // The outage and process restart both close active streams.
                    } finally {
                        sockets.remove(client)
                        client.close()
                        upstream.close()
                    }
                }
                pump(client, upstream)
                pump(upstream, client)
            }
        }
    }

    private suspend fun exercise(container: AppContainer) {
        val repo = container.repository
        val port = args.getString("port")!!.toInt()
        relay(port)
        val firstRun = args.getString("phase") == "pair"
        if (firstRun) {
            stage = "pair"
            val url = "wss://127.0.0.1:$port"
            val code = args.getString("code")!!
            val expected = targetContext.resources.openRawResource(R.raw.qa_gateway).use {
                (CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate).fingerprint()
            }
            stage = "wrong pin"
            check(runCatching { repo.testPairing(url, code, null, "wrong") }.isFailure)
            stage = "certificate prompt"
            val editor = ServerEditorViewModel(repo, null)
            withContext(Dispatchers.Main) {
                editor.updateName("QA")
                editor.updateEndpoint(url)
                editor.updateCode(code)
                editor.save()
            }
            val state = withTimeout(15000) { editor.state.first { it.pendingCertificate != null || it.errorMessage != null } }
            check(state.pendingCertificate == expected) { "Missing confirmation: ${state.errorMessage}" }
            stage = "confirm certificate"
            withContext(Dispatchers.Main) { editor.confirmCertificate() }
            withTimeout(15000) { editor.savedEvents.first() }
            report.putString("pin", "verified")
        }
        stage = "restore"
        val id = withTimeout(15000) { repo.activeServerId.first { it != null }!! }
        repo.connect(id)
        stage = "catalog"
        val page = repo.activityPage(id, refresh = true)
        check(page.data.size == 50)
        val more = repo.activityPage(id, cursor = checkNotNull(page.nextCursor), snapshotId = page.snapshotId)
        check(more.data.size == 50 && more.data.none { next -> page.data.any { it.id == next.id } })
        val draft = ConversationDraft.Thread(id, "t0", "QA", "offline 草稿", "", TurnOptions(),
            emptyList(), 1L, "qa-revision")
        if (firstRun) {
            stage = "history"
            val state = repo.openConversation(id, "t0")
            check(state.value.history.turns.isNotEmpty())
            while (state.value.history.olderTurnsCursor != null) {
                check(repo.loadOlderConversationTurns(id, "t0"))
            }
            val turns = state.value.history.turns
            check(turns.size == 1000 && turns.distinctBy { it.id }.size == turns.size)
            report.putInt("historyTurns", turns.size)
            repo.releaseConversation(id, "t0")
            stage = "save"
            container.draftRepository.save(draft)
            stage = "outage"
            val retries = repo.recoveryCount(id)
            check(sockets.isNotEmpty())
            val start = SystemClock.elapsedRealtime()
            offlineUntil = start + 4300
            sockets.toList().forEach { it.close() }
            withTimeout(15000) { repo.connectionStatuses.first { it[id] !is ConnectionStatus.Connected } }
            stage = "recovery"
            withTimeout(42000) {
                repo.connectionStatuses.first { statuses ->
                    val status = statuses[id]
                    report.putLong("retries", repo.recoveryCount(id) - retries)
                    if (status is ConnectionStatus.Failed) {
                        report.putBoolean("retryable", status.retryable)
                        check(status.retryable)
                    }
                    status is ConnectionStatus.Connected
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            check(elapsed >= 4300)
            report.putLong("reconnectMs", elapsed)
            report.putLong("retries", repo.recoveryCount(id) - retries)
            check(repo.recoveryCount(id) > retries)
            check(repo.activityPage(id, refresh = true).data.size == 50)
        }
        if (!firstRun && args.getString("lifecycle") == "yes") {
            stage = "foreground"
            val intent = Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = startActivitySync(intent) as MainActivity
            suspend fun awaitState(state: Lifecycle.State) = withTimeout(12_000) {
                while (withContext(Dispatchers.Main) { activity.lifecycle.currentState } != state) delay(100)
            }
            try {
                awaitState(Lifecycle.State.RESUMED)
                stage = "background"
                val monitor = addMonitor(CoverActivity::class.java.name, null, false)
                runOnMainSync { activity.startActivity(Intent(activity, CoverActivity::class.java)) }
                val cover = checkNotNull(waitForMonitorWithTimeout(monitor, 8000))
                check(cover.taskId == activity.taskId)
                try {
                    awaitState(Lifecycle.State.CREATED)
                    stage = "retry limit"
                    val baseline = repo.recoveryCount(id)
                    offlineUntil = Long.MAX_VALUE
                    sockets.toList().forEach { it.close() }
                    withTimeout(48_000) {
                        while (repo.recoveryCount(id) - baseline < 5) delay(200)
                    }
                    delay(1500)
                    check(repo.recoveryCount(id) - baseline == 5L)
                    check(repo.connectionStatuses.value[id].canRecover())
                    report.putLong("backgroundRetries", repo.recoveryCount(id) - baseline)
                    offlineUntil = 0
                } finally {
                    runOnMainSync { cover.finish() }
                }
                stage = "resume"
                awaitState(Lifecycle.State.RESUMED)
                withTimeout(15_000) { repo.connectionStatuses.first { it[id] is ConnectionStatus.Connected } }
                check(repo.activeServerId.value == id)
                check(repo.activityPage(id, refresh = true).data.size == 50)
                report.putString("lifecycle", "resumed")
            } finally {
                runOnMainSync { activity.finishAndRemoveTask() }
            }
        }
        stage = "draft"
        check(container.draftRepository.load(draft.key)?.message == draft.message)
    }
}
