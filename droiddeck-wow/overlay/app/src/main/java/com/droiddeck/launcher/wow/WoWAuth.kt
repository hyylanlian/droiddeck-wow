package com.droiddeck.launcher.wow

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.droiddeck.launcher.wow.auth.BgsClient
import com.droiddeck.launcher.wow.auth.BgsException
import com.droiddeck.launcher.wow.auth.BrowserAuthUrl
import com.droiddeck.launcher.wow.auth.SessionBridge
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Opt-in browser sign-in. The Wine helper connects to a loopback socket, reports this device's identity, is
 * given a Battle.net sign-in URL for the player to complete in a WebView, and receives one fresh game credential
 * for this launch. Tokens never enter game files, arguments, preferences or logs.
 *
 * Ported from wow-forever's BattleNetBrowserLogin, driven by DroidDeck's own launch path instead of a container.
 */
object WoWAuth {
    private const val TAG = "WoWAuth"
    private const val TICKET_TIMEOUT_MS = 15 * 60_000L
    private const val WATCHDOG_MS = 10 * 60_000L

    sealed interface Ui {
        data object Idle : Ui
        class Waiting(val text: String) : Ui
        class Browser(val url: String) : Ui
        class Failed(val text: String) : Ui
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableUi = MutableStateFlow<Ui>(Ui.Idle)
    val ui: StateFlow<Ui> = mutableUi.asStateFlow()

    private val active = AtomicReference<Attempt?>(null)

    fun enabled(context: Context): Boolean = WoWPrefs.browserLogin(context)

    fun setEnabled(context: Context, enabled: Boolean) {
        WoWPrefs.setBrowserLogin(context, enabled)
        if (!enabled) signOut(context)
    }

    /** Drops the per-launch login file and turns browser sign-in off; accounts' cookies are left alone. */
    fun signOut(context: Context) {
        WoWPrefs.setBrowserLogin(context, false)
        cancel()
        active.set(null)
        mutableUi.value = Ui.Idle
    }

    fun cancel() {
        val attempt = active.getAndSet(null) ?: return
        attempt.cancelled = true
        runCatching { attempt.bridge.close() }
        attempt.job?.cancel()
        attempt.ticketBytes.getAndSet(null)?.fill(0)
        runCatching { attempt.loginFile.delete() }
        if (mutableUi.value !is Ui.Failed) mutableUi.value = Ui.Idle
    }

    /**
     * Prepares a browser sign-in for the launch of [folder]: writes the one-shot `wow-login.txt` the helper reads
     * and starts the loopback listener. Returns true when the login file was written; a failure here must never
     * stop the launch, the helper simply starts the client and asks for a password.
     */
    fun begin(context: Context, folder: File): Boolean {
        if (!enabled(context)) {
            runCatching { File(folder, WoWPaths.LOGIN).delete() }
            return false
        }
        cancel()
        val build = WoWClientDownloader.buildNumber(folder) ?: run {
            Log.w(TAG, "no installed build number; skipping browser sign-in")
            runCatching { File(folder, WoWPaths.LOGIN).delete() }
            return false
        }
        val region = WoWPrefs.region(context)
        val host = if (region.china) "cn.actual.battlenet.com.cn" else "${region.patchRegion}.actual.battle.net"
        val loginFile = File(folder, WoWPaths.LOGIN)
        val bridge = SessionBridge()
        try {
            loginFile.writeText(bridge.config, Charsets.US_ASCII)
            loginFile.setReadable(false, false)
            loginFile.setWritable(false, false)
            check(loginFile.setReadable(true, true) && loginFile.setWritable(true, true)) {
                "无法保护浏览器登录请求文件"
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not prepare the browser sign-in file", e)
            runCatching { bridge.close() }
            runCatching { loginFile.delete() }
            return false
        }
        val attempt = Attempt(context.applicationContext, folder, loginFile, bridge, host, build)
        active.set(attempt)
        mutableUi.value = Ui.Waiting("正在启动 Battle.net 浏览器登录…")
        attempt.watchdog = scope.launch {
            delay(WATCHDOG_MS)
            fail(attempt, "浏览器登录超时，请重试")
        }
        attempt.job = scope.launch { run(attempt) }
        Log.i(TAG, "browser sign-in: region=${region.patchRegion} build=$build")
        return true
    }

    private suspend fun run(attempt: Attempt) {
        try {
            attempt.bridge.accept().use { peer ->
                val device = peer.device().also { attempt.device.set(it) }
                validateDevice(device)
                val url = withClient(attempt) { client ->
                    client.connect()
                    client.webChallenge(device, attempt.build)
                }
                publish(attempt, Ui.Browser(url))
                startLoginActivity(attempt, url)
                val ticket = withTimeout(TICKET_TIMEOUT_MS) { attempt.ticket.await() }
                Log.i(TAG, "browser sign-in: ticket ${ticket.size} bytes")
                try {
                    publish(attempt, Ui.Waiting("正在完成 Battle.net 登录…"))
                    // A fresh connection avoids holding a BGS socket open while the player handles CAPTCHA or 2FA.
                    val login = withClient(attempt) { client ->
                        client.connect()
                        client.webChallenge(device, attempt.build)
                        client.verifyAndGenerateGameToken(ticket)
                    }
                    // A sole account is passed as the game account; with several the game asks, instead of guessing.
                    val account = login.accounts.singleOrNull()
                    try {
                        publish(attempt, Ui.Waiting("正在用 Battle.net 会话启动魔兽世界…"))
                        peer.launch(login.token, account)
                    } finally {
                        login.token.fill(0)
                    }
                } finally {
                    ticket.fill(0)
                    device.fill(0)
                }
                publish(attempt, Ui.Idle)
            }
        } catch (_: TimeoutCancellationException) {
            fail(attempt, "浏览器登录超时，请重试")
        } catch (_: CancellationException) {
            // A cancelled attempt does not turn into a password login.
        } catch (error: BgsException) {
            fail(attempt, error.message ?: "Battle.net 登录失败")
        } catch (error: Exception) {
            // Never surface provider payloads, redirect URLs, credentials or peer output.
            val detail = when (error) {
                is org.json.JSONException -> " ${error.message}"
                is IllegalArgumentException -> " ${error.message}"
                else -> "（${error.javaClass.simpleName}）"
            }
            fail(attempt, "无法用浏览器登录启动游戏$detail，可以重试")
        } finally {
            attempt.close()
            active.compareAndSet(attempt, null)
        }
    }

    private fun startLoginActivity(attempt: Attempt, url: String) {
        val intent = Intent(attempt.context, WoWLoginActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(WoWLoginActivity.EXTRA_CHALLENGE_URL, url)
        // Posting on the main thread is what an activity start from this background context is allowed to do.
        Handler(Looper.getMainLooper()).post {
            runCatching { attempt.context.startActivity(intent) }
                .onFailure { error ->
                    // No URL and no payload: only the failure class, then the helper falls back to a password login.
                    Log.w(TAG, "cannot open the Battle.net page (${error.javaClass.simpleName})")
                    fail(attempt, "无法打开 Battle.net 登录页，请重试")
                }
        }
    }

    private fun <T> withClient(attempt: Attempt, action: (BgsClient) -> T): T {
        // The ARM64 helper reports the real Windows-on-ARM context, the same platform as the ARM64 game client.
        val client = BgsClient(attempt.host, platform = "WinA")
        attempt.client.set(client)
        try {
            if (attempt.cancelled) throw CancellationException()
            return action(client)
        } finally {
            attempt.client.compareAndSet(client, null)
            client.close()
        }
    }

    private fun validateDevice(device: ByteArray) {
        val expected = setOf(
            "RGKY", "CPGE", "ULNG", "SLNG", "CNME", "UNME", "UTCO", "CARC", "CREV", "CLVL",
            "PMEM", "PSZE", "OVER", "CVRA", "CFTC", "CFTD", "CEFC", "CEFD", "CBRD", "CVEN", "ANME", "ADSC", "MAC",
        )
        val json = JSONObject(device.toString(Charsets.UTF_8))
        check(json.keys().asSequence().toSet() == expected) { "设备标识格式无效" }
        expected.forEach { check(json.getLong(it) in 0..0xffff_ffffL) { "设备标识格式无效" } }
    }

    private fun publish(attempt: Attempt, state: Ui) {
        synchronized(this) {
            if (active.get() === attempt && !attempt.cancelled) mutableUi.value = state
        }
    }

    /** Called by [WoWLoginActivity] when the main frame reaches Battle.net's loopback `ST=` redirect. */
    fun onTicket(url: String): Boolean {
        val ticket = BrowserAuthUrl.ticket(url) ?: return false
        val attempt = active.get()
        if (attempt == null || attempt.ticket.isCompleted) {
            ticket.fill(0)
            return false
        }
        attempt.ticketBytes.set(ticket)
        attempt.ticket.complete(ticket)
        return true
    }

    fun webError(message: String) {
        val attempt = active.get() ?: return
        fail(attempt, message)
    }

    private fun fail(attempt: Attempt, message: String) {
        synchronized(this) {
            if (active.get() !== attempt || attempt.cancelled) return
            Log.w(TAG, "browser sign-in failed: $message")
            mutableUi.value = Ui.Failed(message)
        }
        attempt.cancelled = true
        attempt.close()
        attempt.job?.cancel()
        runCatching { attempt.loginFile.delete() }
    }

    private class Attempt(
        val context: Context,
        val folder: File,
        val loginFile: File,
        val bridge: SessionBridge,
        val host: String,
        val build: Int,
    ) {
        val ticket = CompletableDeferred<ByteArray>()
        val client = AtomicReference<BgsClient?>()
        val ticketBytes = AtomicReference<ByteArray?>()
        val device = AtomicReference<ByteArray?>()
        @Volatile var cancelled = false
        var job: Job? = null
        var watchdog: Job? = null

        fun close() {
            runCatching { client.getAndSet(null)?.close() }
            runCatching { bridge.close() }
            watchdog?.cancel()
            ticketBytes.getAndSet(null)?.fill(0)
            device.getAndSet(null)?.fill(0)
            runCatching { loginFile.delete() }
        }
    }
}
