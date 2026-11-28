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

        @Volatile
        var running: Boolean = false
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
    }

    private val stopped = AtomicBoolean(false)
    private var server: ServerSocket? = null

    /** 上一次运行的结果，给网页和 App 共用。 */
    @Volatile
    private var lastRun: String = ""
    @Volatile
    private var lastRunAt: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTI_ID, buildNotification())
        running = true
        lastRunAt = ""
        thread(name = "chen-webctrl", isDaemon = true) { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        stopped.set(true)
        running = false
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
                    respond(out, 200, "application/json; charset=utf-8", runConfiguredScript())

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

    private fun json(ok: Boolean, msg: String, path: String, at: String, output: String): String {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "")
        return """{"ok":$ok,"msg":"${esc(msg)}","path":"${esc(path)}","at":"${esc(at)}","output":"${esc(output)}"}"""
    }

    private fun now(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    /**
     * 跑监听功能配置的那个脚本。
     *
     * 路径和执行合并在一条 root shell 里：App 进程自己读不了 /data/adb（700 root），
     * 分两次调用既慢又可能读到不一致的内容。
     */
    private fun runConfiguredScript(): String {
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

        return json(ok = ok && path.isNotBlank() && finished, msg = msg, path = path, at = startedAt, output = body)
    }

    private fun statusJson(): String =
        json(
            ok = true,
            msg = if (running) "running" else "stopped",
            path = "",
            at = lastRunAt,
            output = lastRun,
        )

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
