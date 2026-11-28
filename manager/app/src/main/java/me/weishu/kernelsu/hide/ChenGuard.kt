package me.weishu.kernelsu.hide

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Base64
import me.weishu.kernelsu.ui.util.createRootShell

/**
 * 「隐藏与找回」的落地实现。
 *
 * 思路：Chen 卸载之后，靠一个**不依赖任何 app** 的 root 守护（/data/adb/chen_guard）
 * 把 Chen 装回来。守护由 /data/adb/service.d 在开机时以 root 拉起，Chen 在不在都不影响它。
 *
 *   布置守护 : 把 guard.sh / 开机入口 / 自身 APK 副本落到 /data/adb/chen_guard，
 *              写配置（触发应用 + 触发方式），并立刻把守护起起来
 *   隐藏     : 让守护备份 Chen 的应用数据后 pm uninstall 自己（Chen 从系统里消失）
 *   找回     : 打开指定的应用（+ 按音量键）→ 守护 pm install + 恢复数据 + am start
 */
object ChenGuard {

    const val DIR = "/data/adb/chen_guard"

    /** PackageInstaller 卸载结果的回调 action（UninstallReceiver 认它）。 */
    const val ACTION_UNINSTALL_RESULT = "me.weishu.kernelsu.UNINSTALL_RESULT"
    private const val CONF = "$DIR/conf"
    private const val BOOT = "/data/adb/service.d/chen-guard.sh"
    private const val LATE = "/data/adb/late-load.d/chen-guard.sh"

    const val TRIGGER_UP = "volup"
    const val TRIGGER_DOWN = "voldown"
    const val TRIGGER_ANY = "any"
    const val TRIGGER_AUTO = "auto"

    private const val PREFS = "chen_hide"
    private const val KEY_TARGET = "guard_target"
    private const val KEY_TRIGGER = "guard_trigger"
    private const val KEY_HOLD = "guard_hold"
    private const val KEY_WAIT = "guard_wait"

    /** 长按判定时长（秒）：按住音量键这么久才算数。 */
    const val DEFAULT_HOLD = 3

    /** 「打开就触发」的等待时长（秒）：进入触发应用后等这么久再动手。 */
    const val DEFAULT_WAIT = 10

    data class Status(
        val running: Boolean = false,
        val installed: Boolean = true,
        val target: String = "",
        val trigger: String = TRIGGER_UP,
        val hold: Int = DEFAULT_HOLD,
        val waitSec: Int = DEFAULT_WAIT,
        val enabled: Boolean = true,
        val apkReady: Boolean = false,
        val backup: Boolean = false,
        val guardVer: String = "",
        val logTail: String = "",
        val triggerLog: String = "",
        val keyDiag: String = "",
        val lastResult: String = "",
        val output: String = "",
    )

    // ------------------------------------------------------------ 配置（本地记忆）

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun target(context: Context): String =
        prefs(context).getString(KEY_TARGET, "") ?: ""

    fun trigger(context: Context): String =
        prefs(context).getString(KEY_TRIGGER, TRIGGER_UP) ?: TRIGGER_UP

    fun hold(context: Context): Int =
        prefs(context).getInt(KEY_HOLD, DEFAULT_HOLD).coerceIn(1, 20)

    fun waitSec(context: Context): Int =
        prefs(context).getInt(KEY_WAIT, DEFAULT_WAIT).coerceIn(1, 120)

    fun setSelection(context: Context, target: String, trigger: String) {
        prefs(context).edit().putString(KEY_TARGET, target).putString(KEY_TRIGGER, trigger).apply()
    }

    fun setTiming(context: Context, hold: Int, waitSec: Int) {
        prefs(context).edit()
            .putInt(KEY_HOLD, hold.coerceIn(1, 20))
            .putInt(KEY_WAIT, waitSec.coerceIn(1, 120))
            .apply()
    }

    fun triggerLabel(context: Context, trigger: String): String = when (trigger) {
        TRIGGER_DOWN -> context.getString(me.weishu.kernelsu.R.string.hide_trigger_down)
        TRIGGER_ANY -> context.getString(me.weishu.kernelsu.R.string.hide_trigger_any)
        TRIGGER_AUTO -> context.getString(me.weishu.kernelsu.R.string.hide_trigger_auto)
        else -> context.getString(me.weishu.kernelsu.R.string.hide_trigger_up)
    }

    // ------------------------------------------------------------ root

    private fun run(script: String): String {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        runCatching {
            createRootShell().use { shell ->
                shell.newJob().add(script).to(out, err).exec()
            }
        }.onFailure { err.add(it.message ?: it.toString()) }
        return (out + err).joinToString("\n").trim()
    }

    private fun assetB64(context: Context, name: String): String =
        Base64.encodeToString(
            context.assets.open("hide/$name").use { it.readBytes() },
            Base64.NO_WRAP,
        )

    private fun writeAsset(context: Context, name: String, dest: String, mode: String): String =
        "printf %s '${assetB64(context, name)}' | base64 -d > '$dest' && chmod $mode '$dest'"

    // ------------------------------------------------------------ 查询状态

    fun status(context: Context): Status {
        val script = buildString {
            append("echo @@RUN\n")
            append("p=\$(cat $DIR/run/pid 2>/dev/null | tr -dc '0-9'); ")
            append("[ -n \"\$p\" ] && [ -d /proc/\$p ] && echo 1 || echo 0\n")
            append("echo @@INST\n")
            // 用「用户可见」判断，而不是 pm path：被 hide / disable-user 之后
            // pm path 照样有输出，但桌面和应用列表里早就没有了
            append("pm list packages -e --user 0 2>/dev/null | grep -qx 'package:${context.packageName}' && echo 1 || echo 0\n")
            append("echo @@APK\n")
            append("[ -f $DIR/chen.apk ] && echo 1 || echo 0\n")
            append("echo @@BAK\n")
            append("[ -d $DIR/data ] && echo 1 || echo 0\n")
            append("echo @@GVER\n")
            append("sed -n 's/^GUARD_VER=//p' $DIR/guard.sh 2>/dev/null | head -n 1 | tr -dc '0-9'\n")
            append("echo @@CONF\n")
            append("cat $CONF 2>/dev/null\n")
            append("echo @@RES\n")
            append("cat $DIR/uninstall.result 2>/dev/null\n")
            append("echo @@LOG\n")
            append("tail -n 4 $DIR/guard.log 2>/dev/null\n")
            // 触发过程的独立日志：进入触发应用 / 按键 / 判定 / 跳转结果
            append("echo @@TLOG\n")
            append("tail -n 8 $DIR/trigger.log 2>/dev/null\n")
            // 按键通道自检：节点数 / 声明音量键的设备数 / 最近几条原始按键事件。
            // 「按了没反应」时，这里能直接分辨是读不到按键，还是判定逻辑没过。
            append("echo @@KEY\n")
            append("echo \"KEYDEV=\$(ls /dev/input/event* 2>/dev/null | wc -l | tr -dc '0-9')\"\n")
            append("echo \"KEYCAP=\$(timeout 6 getevent -lp 2>/dev/null | grep -c KEY_VOLUMEUP)\"\n")
            append("tail -n 6 $DIR/key.log 2>/dev/null\n")
        }
        val raw = run(script)
        val sections = HashMap<String, StringBuilder>()
        var current = ""
        raw.lineSequence().forEach { line ->
            if (line.startsWith("@@")) {
                current = line.removePrefix("@@")
                sections.getOrPut(current) { StringBuilder() }
            } else {
                sections.getOrPut(current) { StringBuilder() }.append(line).append('\n')
            }
        }
        val conf = sections["CONF"]?.toString().orEmpty()
        fun confValue(key: String): String =
            conf.lineSequence().firstOrNull { it.startsWith("$key=") }
                ?.substringAfter('=')?.trim().orEmpty()

        return Status(
            running = sections["RUN"]?.toString()?.trim() == "1",
            installed = sections["INST"]?.toString()?.trim() != "0",
            apkReady = sections["APK"]?.toString()?.trim() == "1",
            backup = sections["BAK"]?.toString()?.trim() == "1",
            guardVer = sections["GVER"]?.toString()?.trim().orEmpty(),
            target = confValue("TARGET"),
            trigger = confValue("TRIGGER").ifEmpty { trigger(context) },
            hold = confValue("HOLD").toIntOrNull() ?: this.hold(context),
            waitSec = confValue("WAIT").toIntOrNull() ?: this.waitSec(context),
            enabled = confValue("ENABLED") != "0",
            logTail = sections["LOG"]?.toString()?.trim().orEmpty(),
            triggerLog = sections["TLOG"]?.toString()?.trim().orEmpty(),
            keyDiag = sections["KEY"]?.toString()?.trim().orEmpty(),
            lastResult = sections["RES"]?.toString()?.trim().orEmpty(),
            output = raw,
        )
    }

    // ------------------------------------------------------------ 布置守护

    fun arm(
        context: Context,
        target: String,
        trigger: String,
        holdSec: Int = this.hold(context),
        waitSec: Int = this.waitSec(context),
    ): String {
        if (target.isBlank()) return "请先选择触发应用"
        setSelection(context, target, trigger)
        setTiming(context, holdSec, waitSec)

        val pkg = context.packageName
        // 必须用真正的组件名，不能手写 "$pkg/.GateActivity"：
        // applicationId 是 com.chen，而 GateActivity 的类在 me.weishu.kernelsu 下，
        // "com.chen/.GateActivity" 会被解析成 com.chen.GateActivity（不存在），
        // am start 于是报 Failed transaction，界面看起来就是「触发了但不跳转」。
        val main = runCatching {
            android.content.ComponentName(context, me.weishu.kernelsu.GateActivity::class.java)
                .flattenToShortString()
        }.getOrElse {
            context.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
                ?: "$pkg/.GateActivity"
        }
        val sourceDir = context.applicationInfo.sourceDir
        val splits = context.applicationInfo.splitSourceDirs ?: emptyArray()

        val script = buildString {
            append("mkdir -p $DIR /data/adb/service.d /data/adb/late-load.d\n")
            append(writeAsset(context, "guard.sh", "$DIR/guard.sh", "755")).append('\n')
            append(writeAsset(context, "boot.sh", BOOT, "755")).append('\n')
            append(writeAsset(context, "boot.sh", LATE, "755")).append('\n')

            // 自身 APK 留一份，卸载后就靠它装回来（大小一致就不重复拷，省时间）
            append("if [ \"\$(stat -c %s '$sourceDir' 2>/dev/null)\" != \"\$(stat -c %s '$DIR/chen.apk' 2>/dev/null)\" ]; then\n")
            append("  cp -f '$sourceDir' '$DIR/chen.apk' && chmod 644 '$DIR/chen.apk'\n")
            append("fi\n")
            append("rm -f $DIR/split*.apk 2>/dev/null\n")
            splits.forEachIndexed { index, path ->
                append("cp -f '$path' '$DIR/split${index + 1}.apk' && chmod 644 '$DIR/split${index + 1}.apk'\n")
            }

            append(
                "printf '%s\\n' 'TARGET=$target' 'TRIGGER=$trigger' 'HOLD=${holdSec.coerceIn(1, 20)}'" +
                    " 'WAIT=${waitSec.coerceIn(1, 120)}' 'ENABLED=1' 'PKG=$pkg' 'MAIN=$main' > $CONF\n",
            )
            append("chmod 600 $CONF\n")
            append("rm -f $DIR/uninstall.req 2>/dev/null\n")
            // 必须 restart：只覆盖 guard.sh 的话，正在跑的还是旧代码，
            // 新逻辑（分级卸载 / 长按判定）根本没机会生效
            append("sh $DIR/guard.sh restart\n")
        }
        val out = run(script)
        val installed = run("[ -f $DIR/guard.sh ] && echo GUARD_OK; [ -f $DIR/chen.apk ] && echo APK_OK")
        return listOf(out, installed).filter { it.isNotBlank() }.joinToString("\n")
    }

    // ------------------------------------------------------------ 测试 / 卸载 / 停止

    fun testRestore(): String = run("sh $DIR/guard.sh once")

    /**
     * 准备一次真实的触发测试：把当前配置写进 /data/adb 并重启守护（restart 才会用上新脚本），
     * 然后清空触发日志 —— 之后每一条「进入应用 / 按下 / 判定 / 跳转」都会记进去。
     * 守护原本就在监听，这里不注入任何测试分支，测的就是真路径。
     */
    fun prepareTriggerTest(context: Context, target: String, trigger: String, holdSec: Int, waitSec: Int): String {
        setSelection(context, target, trigger)
        setTiming(context, holdSec, waitSec)
        arm(context, target, trigger, holdSec, waitSec)
        return run(": > $DIR/trigger.log 2>/dev/null; sh $DIR/guard.sh status 2>/dev/null | head -n 3")
    }

    /** 清空触发日志（开始新一轮测试前用）。 */
    fun clearTriggerLog(): String = run(": > $DIR/trigger.log 2>/dev/null; echo OK")

    /**
     * 只备份应用数据（不卸载），做完会让 Chen 变成「首次安装」的干净状态，
     * 所以必须在真的卸载之前跑，而且要在 App 进程还活着的时候跑
     * —— 守护那边的 do_uninstall 一旦 force-stop，这个 shell 也跟着没了。
     */
    fun backupData(context: Context): String {
        val pkg = context.packageName
        return run(
            buildString {
                append("rm -rf $DIR/data 2>/dev/null; mkdir -p $DIR/data 2>/dev/null\n")
                append("cp -a /data/data/$pkg/. $DIR/data/ 2>&1\n")
                append("echo @@SZ\n")
                append("du -sk $DIR/data 2>/dev/null | awk '{print \$1}'\n")
            },
        )
    }

    /**
     * 让**系统**把自己卸掉。
     *
     * 为什么不用 pm uninstall：这台机器（realme / Android 15）上 root 身份调
     * PackageManagerService 的 deletePackage 会被内部拦掉，回的是
     * 「Failed transaction (2147483646)」，六条降级命令全废。
     * PackageInstaller.uninstall() 是以本应用身份发起的「用户卸载请求」，
     * 由系统卸载器执行，走的是完全不同的路径，不受 root/域策略影响，必成。
     *
     * 代价只有一个：系统会弹一次「要卸载此应用吗」，点确定即可。
     */
    fun systemUninstall(activity: android.app.Activity): Boolean {
        val pkg = activity.packageName
        val pi = activity.packageManager.packageInstaller

        // 首选：PackageInstaller 直接弹确认框，不跳设置、不换界面
        runCatching {
            val intent = Intent(activity, UninstallReceiver::class.java).setAction(ACTION_UNINSTALL_RESULT)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val sender = PendingIntent.getBroadcast(activity, 0, intent, flags)
            pi.uninstall(pkg, sender.intentSender)
            return true
        }

        // 退路：系统卸载界面（个别 ROM 屏蔽了上面的 API）
        return runCatching {
            activity.startActivity(
                Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
    }

    /** 让守护备份数据后把 Chen 卸载掉（守护自己是 init 侧进程，不受影响）。 */
    fun requestUninstall(): String =
        run("rm -f $DIR/uninstall.result 2>/dev/null; touch $DIR/uninstall.req && echo OK")

    /**
     * 阻塞等守护写下卸载结果，最多 [seconds] 秒。
     * 用一条 shell 在设备侧 sleep 轮询，比在 App 里每秒新建一次 root shell 便宜得多。
     */
    fun waitResult(seconds: Int = 25): String = run(
        buildString {
            append("i=0; while [ \"\$i\" -lt $seconds ]; do ")
            append("[ -f $DIR/uninstall.result ] && break; ")
            append("sleep 1; i=\$((i + 1)); done; ")
            append("cat $DIR/uninstall.result 2>/dev/null")
        },
    )

    /** 读守护刚写下的卸载结果（RESULT / MODE / WHY / DIAG）。 */
    fun readResult(): String = run("cat $DIR/uninstall.result 2>/dev/null")

    fun disarm(): String = run(
        buildString {
            append("sh $DIR/guard.sh stop\n")
            append("rm -f $BOOT $LATE 2>/dev/null\n")
            append("sed -i 's/^ENABLED=.*/ENABLED=0/' $CONF 2>/dev/null\n")
            append("echo DISARMED")
        },
    )

    /** 只隐藏桌面图标（不卸载）。 */
    fun setIconHidden(context: Context, hidden: Boolean): Boolean =
        HidePrefs.setIconHidden(context, hidden)

    // ------------------------------------------------------------ 应用列表

    data class AppEntry(val pkg: String, val label: String)

    fun launchableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolvers = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())

        return resolvers
            .mapNotNull { it.activityInfo?.applicationInfo }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .map { info ->
                AppEntry(
                    pkg = info.packageName,
                    label = runCatching { info.loadLabel(pm).toString() }
                        .getOrDefault(info.packageName),
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    fun labelOf(context: Context, pkg: String): String {
        if (pkg.isBlank()) return ""
        return runCatching {
            val info: ApplicationInfo = context.packageManager.getApplicationInfo(pkg, 0)
            info.loadLabel(context.packageManager).toString()
        }.getOrDefault(pkg)
    }
}
