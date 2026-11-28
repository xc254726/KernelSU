package me.weishu.kernelsu

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.UserManager
import android.system.Os
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.ui.util.createRootShell
import me.weishu.kernelsu.ui.viewmodel.SuperUserViewModel
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale

lateinit var ksuApp: KernelSUApplication

class KernelSUApplication : Application(), ViewModelStoreOwner {

    companion object {
        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            runCatching {
                val applicationInfoClass = ApplicationInfo::class.java
                val method = applicationInfoClass.getDeclaredMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(appInfo, enable)
            }
        }
    }

    lateinit var okhttpClient: OkHttpClient
    private val appViewModelStore by lazy { ViewModelStore() }

    private fun isUserUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun onCreate() {
        super.onCreate()
        ksuApp = this

        if (!isUserUnlocked()) {
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val prefs = this.getSharedPreferences("settings", MODE_PRIVATE)
            val enable = prefs.getBoolean("enable_predictive_back", true)
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }

        val superUserViewModel = ViewModelProvider(this)[SuperUserViewModel::class.java]
        superUserViewModel.loadAppList()

        val webroot = File(dataDir, "webroot")
        if (!webroot.exists()) {
            webroot.mkdir()
        }

        // Provide working env for rust's temp_dir()
        Os.setenv("TMPDIR", cacheDir.absolutePath, true)

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "KernelSU/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()

        cleanupLegacyGuard()
    }

    /**
     * 「隐藏与找回」功能已下线，但留在 /data/adb 里的守护是独立于 App 的进程，
     * 不会随这个功能一起消失：它仍会在后台盯着某个应用 + 音量键，把 Chen 装回来再跳转。
     * 这里在启动时清理一次，清干净后写标记，之后不再尝试。
     */
    private fun cleanupLegacyGuard() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        if (prefs.getBoolean("legacy_guard_cleaned", false)) return

        Thread {
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            val script = """
                D=/data/adb/chen_guard
                if [ -d "${'$'}D" ]; then
                    [ -f "${'$'}D/guard.sh" ] && sh "${'$'}D/guard.sh" stop >/dev/null 2>&1
                    for p in "${'$'}D"/*.pid; do
                        [ -f "${'$'}p" ] && kill -9 "$(cat "${'$'}p" 2>/dev/null)" >/dev/null 2>&1
                    done
                    pkill -f "${'$'}D/guard.sh" >/dev/null 2>&1
                    sleep 1
                    pkill -9 -f "${'$'}D/guard.sh" >/dev/null 2>&1
                    rm -rf "${'$'}D"
                fi
                rm -f /data/adb/service.d/chen-guard.sh /data/adb/late-load.d/chen-guard.sh
                [ -d "${'$'}D" ] || echo CLEAN_OK
            """.trimIndent()
            val ok = runCatching {
                createRootShell().use { shell ->
                    shell.newJob().add(script).to(out, err).exec()
                }
            }.isSuccess && out.joinToString("\n").contains("CLEAN_OK")
            if (ok) prefs.edit().putBoolean("legacy_guard_cleaned", true).apply()
        }.start()
    }

    override val viewModelStore: ViewModelStore
        get() = appViewModelStore
}
