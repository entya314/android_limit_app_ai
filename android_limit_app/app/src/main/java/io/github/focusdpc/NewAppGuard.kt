package io.github.focusdpc

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log

/** 更新開始前に見えていた全パッケージを保持。既存アプリの置換通知では停止しません。 */
internal class NewAppGuard(
    private val app: Context,
    private val dpm: DevicePolicyManager,
    private val admin: ComponentName,
) {
    private val prefs = app.createDeviceProtectedStorageContext()
        .getSharedPreferences("phone_packages", Context.MODE_PRIVATE)
    val active get() = prefs.contains("before")
    val suspended get() = prefs.getStringSet("held", emptySet()).orEmpty().toSet()
    val failed get() = prefs.getStringSet("failed", emptySet()).orEmpty().toSet()

    @Suppress("DEPRECATION")
    private fun installed() = app.packageManager.getInstalledApplications(
        PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DIRECT_BOOT_AWARE or
            PackageManager.MATCH_DIRECT_BOOT_UNAWARE
    ).associateBy { it.packageName }.also { check(app.packageName in it && "android" in it) }

    // プロセス終了で動的Receiverが失われても、端末使用中に再照合します。
    // 休止中は起こさず、期限の復帰には別の正確なアラームを使います。
    private val alarms = requireNotNull(app.getSystemService(AlarmManager::class.java))
    private val scanIntent = PendingIntent.getBroadcast(app, 2,
        Intent(app, InstallMaintenanceReceiver::class.java).setAction(ACTION_SCAN),
        PendingIntent.FLAG_IMMUTABLE)

    private fun scheduleScan() {
        alarms.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 60_000L, scanIntent)
    }

    fun begin() {
        check(!active)
        val before = installed().keys.toSet()
        scheduleScan()
        check(prefs.edit().putStringSet("before", before).commit())
    }

    fun scan(finish: Boolean) {
        val before = prefs.getStringSet("before", null) ?: return
        val current = installed()
        val held = suspended.intersect(current.keys).toMutableSet()
        val failures = failed.intersect(current.keys).toMutableSet()
        for ((name, info) in current) {
            if (name == app.packageName || name in before ||
                info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) continue
            try {
                if (!dpm.isPackageSuspended(admin, name)) {
                    if (dpm.setPackagesSuspended(admin, arrayOf(name), true).isNotEmpty()) {
                        failures += name
                        continue
                    }
                    held += name
                }
                failures -= name
            } catch (e: Exception) {
                Log.w("FocusDPC.Guard", "Cannot suspend $name", e)
                failures += name
            }
        }
        val edit = prefs.edit().putStringSet("held", held).putStringSet("failed", failures)
        if (finish) edit.remove("before")
        check(edit.commit())
        if (finish) alarms.cancel(scanIntent) else scheduleScan()
    }

    fun restore(name: String): Boolean {
        if (name !in suspended) return false
        if (name in installed() && dpm.setPackagesSuspended(admin, arrayOf(name), false).isNotEmpty()) {
            return false
        }
        return prefs.edit().putStringSet("held", suspended - name).commit()
    }

    companion object {
        const val ACTION_SCAN = "io.github.focusdpc.SCAN_PACKAGES"
    }
}
