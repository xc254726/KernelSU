package me.weishu.kernelsu.webctrl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import me.weishu.kernelsu.GateActivity
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.util.createRootShell
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 局域网网页控制台：电脑浏览器打开 http://<手机IP>:8099/?k=<口令> 点一下，
 * 手机就用 root 跑一遍监听功能配置的那个脚本。
 *
 * 只做一件事——「运行脚本」。不做改脚本、不做开关监听，端口只在内网可达。
 *
 * 为什么要常驻前台服务：Android 会把后台进程随时回收，服务一停网页就打不开了。
 * 前台通知同时也是一道提示：只要它在，就说明手机正在对局域网开放一个能执行 root
 * 命令的端口。
 */
class WebCtrlService : Service() {

    companion object {
        const val PORT = 8099

        /** 监听功能用的脚本路径配置（与 AutoInput 模块共用同一份）。 */
        private const val SCRIPT_CONF = "/data/adb/auto_input/script_path.txt"

        private const val CHANNEL = "chen_webctrl"
        private const val NOTI_ID = 0x3A21
        private const val PREFS = "webctrl"
        private const val KEY_TOKEN = "token"
        private const val KEY_RELAY_BASE = "relay_base"
        private const val KEY_RELAY_KEY = "relay_key"

        @Volatile
        var running: Boolean = false
            private set

        /** 中转通道是否在正常工作（最近一次向 Worker 取任务是否成功）。 */
        @Volatile
        var relayOnline: Boolean = false
            private set

        /** 实际监听的端口：8099 被占时会顺延，最多试到 8108。 */
        @Volatile
        var activePort: Int = PORT
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, WebCtrlService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WebCtrlService::class.java))
        }

        /** 访问口令。第一次用时生成，之后固定，避免每次开启都换链。 */
        fun token(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val old = p.getString(KEY_TOKEN, null)
            if (!old.isNullOrBlank()) return old
            val rnd = Random()
            val t = buildString { repeat(8) { append("0123456789abcdef"[rnd.nextInt(16)]) } }
            p.edit().putString(KEY_TOKEN, t).apply()
            return t
        }

        fun resetToken(ctx: Context) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val rnd = Random()
            val t = buildString { repeat(8) { append("0123456789abcdef"[rnd.nextInt(16)]) } }
            p.edit().putString(KEY_TOKEN, t).apply()
        }

        /** 当前手机在局域网里的 IPv4，取不到就返回 127.0.0.1。 */
        fun localIpv4(): String {
            return runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { it.isSiteLocalAddress }
                    ?.hostAddress
            }.getOrNull() ?: "127.0.0.1"
        }

        fun url(ctx: Context): String = "http://${localIpv4()}:$activePort/?k=${token(ctx)}"

        // ------------------------------------------------ 外网中转（Worker）

        fun relayBase(ctx: Context): String =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RELAY_BASE, "").orEmpty()

        fun relayKey(ctx: Context): String =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RELAY_KEY, "").orEmpty()

        fun relayConfigured(ctx: Context): Boolean =
            relayBase(ctx).isNotBlank() && relayKey(ctx).isNotBlank()

        fun setRelay(ctx: Context, base: String, key: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_RELAY_BASE, base.trim().trimEnd('/'))
                .putString(KEY_RELAY_KEY, key.trim())
                .apply()
        }

        fun clearRelay(ctx: Context) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_RELAY_BASE).remove(KEY_RELAY_KEY).apply()
            relayOnline = false
        }

        /** 电脑该打开的地址（在 Worker 域名上）。 */
        fun relayUrl(ctx: Context): String {
            val b = relayBase(ctx).trimEnd('/')
            return if (b.isBlank()) "" else "$b/wc?k=${relayKey(ctx)}"
        }
    }

    private val stopped = AtomicBoolean(false)
    private var server: ServerSocket? = null

    /** 上一次运行的结果，给网页和 App 共用。 */
    @Volatile
    private var lastRun: String = ""
    @Volatile
    private var lastRunAt: String = ""

    /** 上次跑脚本的结果，局域网页面和外网中转共用一份。 */
    private class RunResult(
        val ok: Boolean,
        val msg: String,
        val path: String,
        val at: String,
        val output: String,
    ) {
        fun toJson(): String {
            fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "")
            return """{"ok":$ok,"msg":"${esc(msg)}","path":"${esc(path)}","at":"${esc(at)}","output":"${esc(output)}"}"""
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTI_ID, buildNotification())
        running = true
        lastRunAt = ""
        thread(name = "chen-webctrl", isDaemon = true) { serve() }
        // 配了中转就顺带把外网通道也跑起来；没配就只是空转两秒看一眼配置
        thread(name = "chen-webctrl-relay", isDaemon = true) { relayLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        stopped.set(true)
        running = false
        relayOnline = false
        activePort = PORT
        runCatching { server?.close() }
        server = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 服务循环

    private fun serve() {
        // 8099 被占就顺延，最多试 10 个
        val s = (PORT until PORT + 10).asSequence()
            .mapNotNull { p ->
                runCatching { ServerSocket(p) }.getOrNull()?.also { activePort = p }
            }
            .firstOrNull() ?: return
        server = s
        try {
            while (!stopped.get()) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handle(c) } }
            }
        } catch (_: Throwable) {
            // 端口被关闭或异常，服务本身仍在，App 上会显示为未监听
        } finally {
            runCatching { s.close() }
        }
    }

    private fun handle(sock: Socket) {
        sock.use {
            it.soTimeout = 15_000
            val head = readHead(BufferedInputStream(it.getInputStream())) ?: return
            val out = it.getOutputStream()
            val firstLine = head.lineSequence().firstOrNull().orEmpty()
            val method = firstLine.substringBefore(' ').uppercase(Locale.ROOT)
            val target = firstLine.split(' ').getOrNull(1).orEmpty()
            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))

            if (query["k"] != token(this)) {
                respond(out, 403, "text/plain; charset=utf-8", "口令不对（链接里的 k= 参数）")
                return
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(out, 200, "text/html; charset=utf-8", page())

                method == "GET" && path == "/status" ->
                    respond(out, 200, "application/json; charset=utf-8", statusJson())

                method == "POST" && path == "/run" ->
                    respond(out, 200, "application/json; charset=utf-8", runConfiguredScript().toJson())

                else -> respond(out, 404, "text/plain; charset=utf-8", "not found")
            }
        }
    }

    /** 只读到请求头结束，POST 不带 body，够用了。 */
    private fun readHead(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n") || sb.endsWith("\n\n")) break
        }
        return sb.toString().ifBlank { null }
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.isNotBlank() }.associate {
            val k = it.substringBefore('=')
            val v = it.substringAfter('=', "")
            k to java.net.URLDecoder.decode(v, "UTF-8")
        }

    private fun respond(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "OK"
        }
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    // ---------------------------------------------------------------- 干活

    private fun now(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    /**
     * 跑监听功能配置的那个脚本。
     *
     * 路径和执行合并在一条 root shell 里：App 进程自己读不了 /data/adb（700 root），
     * 分两次调用既慢又可能读到不一致的内容。
     */
    private fun runConfiguredScript(): RunResult {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val sh = """
            export PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:${'$'}PATH
            p=${'$'}(cat $SCRIPT_CONF 2>/dev/null | tr -d '\r\n')
            echo "PATH=${'$'}p"
            if [ -z "${'$'}p" ]; then exit 21; fi
            if [ ! -f "${'$'}p" ]; then exit 22; fi
            timeout 120 sh "${'$'}p" 2>&1
            echo "__DONE__"
        """.trimIndent()

        val startedAt = now()
        val ok = runCatching {
            createRootShell().use { shell ->
                shell.newJob().add(sh).to(out, err).exec()
            }
        }.isSuccess

        val raw = (out + err).joinToString("\n")
        val path = raw.lineSequence().firstOrNull { it.startsWith("PATH=") }
            ?.removePrefix("PATH=")?.trim().orEmpty()
        val finished = raw.contains("__DONE__") || (raw.isNotEmpty() && !raw.contains("PATH="))
        val body = raw.lineSequence()
            .filter { !it.startsWith("PATH=") && it != "__DONE__" }
            .joinToString("\n").trim()

        lastRunAt = now()
        val msg: String = when {
            !ok -> "调用 root 失败，检查 Chen 的 root 授权"
            path.isBlank() -> "还没配置脚本路径（监听页面里的「脚本路径」）"
            !finished -> "脚本不存在：$path"
            body.isEmpty() -> "已运行，脚本没有输出"
            else -> "已运行"
        }
        lastRun = if (body.isEmpty()) msg else body

        return RunResult(
            ok = ok && path.isNotBlank() && finished,
            msg = msg, path = path, at = startedAt, output = body,
        )
    }

    private fun statusJson(): String =
        RunResult(
            ok = true,
            msg = if (running) "running" else "stopped",
            path = "",
            at = lastRunAt,
            output = lastRun,
        ).toJson()

    // ---------------------------------------------------------------- 外网中转

    /**
     * 不在同一个网络时的通道：手机主动向 Worker 长轮询「有没有活」。
     *
     * 手机上不开放任何端口，全部是出站 HTTPS，所以 4G/5G、公司网络、别人家 WiFi 都能用，
     * 也不需要公网 IP 或端口映射。代价是多一跳中转，点击到执行大约 0.3~1 秒。
     */
    private fun relayLoop() {
        var cfgBase = ""
        var cfgKey = ""
        while (!stopped.get()) {
            // 配置可能在运行期间被改，每轮重新读一次
            val base = relayBase(this).trimEnd('/')
            val key = relayKey(this)
            if (base.isBlank() || key.isBlank()) {
                if (cfgBase.isNotEmpty()) relayOnline = false
                cfgBase = ""; cfgKey = ""
                nap(3000)
                continue
            }
            cfgBase = base; cfgKey = key

            val resp = runCatching {
                httpGet("$base/wc/take?k=${enc(key)}&wait=20&d=${enc(Build.MODEL)}", 45_000)
            }.getOrNull()

            if (resp.isNullOrBlank()) {
                // 网络断了 / Worker 报错 / 手机刚切网，退一步重来，不要空转烧电
                relayOnline = false
                nap(4000)
                continue
            }
            relayOnline = true

            val job = runCatching { JSONObject(resp).optJSONObject("job") }.getOrNull()
            if (job == null) continue
            val id = job.optString("id")
            if (id.isBlank()) continue

            // 手机离线时电脑点的按钮会一直躺在队列里，联网后不该突然执行一个几分钟前的指令
            val at = job.optLong("at")
            if (at > 0 && System.currentTimeMillis() - at > 300_000L) {
                val stale = JSONObject().put("id", id).put("ok", false)
                    .put("out", "任务已过期（手机离线超过 5 分钟），未执行").toString()
                runCatching { httpPost("$base/wc/result?k=${enc(key)}", stale, 20_000) }
                continue
            }

            val r = runConfiguredScript()
            val payload = runCatching {
                JSONObject()
                    .put("id", id)
                    .put("ok", r.ok)
                    .put("out", r.output.take(18_000))
                    .toString()
            }.getOrNull() ?: continue

            runCatching { httpPost("$base/wc/result?k=${enc(key)}", payload, 20_000) }
        }
    }

    private fun nap(ms: Long) = runCatching { Thread.sleep(ms) }.let { }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    private fun httpGet(urlStr: String, readTimeout: Int): String? {
        val c = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = readTimeout
            setRequestProperty("accept", "application/json")
            useCaches = false
        }
        return try {
            if (c.responseCode != 200) null
            else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun httpPost(urlStr: String, body: String, readTimeout: Int): String? {
        val c = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = readTimeout
            doOutput = true
            setRequestProperty("content-type", "application/json; charset=utf-8")
        }
        return try {
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) null
            else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { c.disconnect() }
        }
    }

    // ---------------------------------------------------------------- 页面 / 通知

    private fun page(): String = runCatching {
        assets.open("webctrl.html").use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrElse {
        """<!doctype html><meta charset="utf-8"><h3>页面资源缺失（assets/webctrl.html）</h3>"""
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.webctrl_title), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    private fun buildNotification(): Notification {
        val open = Intent(this, GateActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.webctrl_noti_title))
            .setContentText(getString(R.string.webctrl_noti_text))
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
