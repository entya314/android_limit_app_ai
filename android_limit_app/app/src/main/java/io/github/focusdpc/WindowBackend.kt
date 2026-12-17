package io.github.focusdpc

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings

/** PC・スマホの各期限を端末保護ストレージに記録し、起動前にも復帰できるようにします。 */
internal abstract class WindowBackend(
    context: Context, name: String, expire: String, retryAction: String,
) : InstallMaintenanceController.Backend {
    private val app = context.applicationContext
    private val storage = app.createDeviceProtectedStorageContext()
    private val prefs = storage.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val dpm = requireNotNull(app.getSystemService(DevicePolicyManager::class.java))
    private val alarms = requireNotNull(app.getSystemService(AlarmManager::class.java))
    private val alarmIntent: PendingIntent = PendingIntent.getBroadcast(app, 0,
            Intent(app, InstallMaintenanceReceiver::class.java).setAction(expire),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private val retryIntent: PendingIntent = PendingIntent.getBroadcast(app, 1,
            Intent(app, InstallMaintenanceReceiver::class.java).setAction(retryAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    override fun isOwner() = dpm.isDeviceOwnerApp(app.packageName)
    override fun elapsedRealtime() = SystemClock.elapsedRealtime()
    override fun bootCount() = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
    override fun load(): InstallMaintenanceController.Lease? {
        if (!prefs.contains("pending")) {
            check(prefs.all.isEmpty()) { "Incomplete maintenance record" }
            return null
        }
        check(prefs.getBoolean("pending", false))
        return InstallMaintenanceController.Lease(
            prefs.getLong("started", -1), prefs.getLong("deadline", -1), prefs.getInt("boot", -1))
    }
    override fun save(lease: InstallMaintenanceController.Lease?) {
        val edit = prefs.edit().clear()
        if (lease != null) edit.putBoolean("pending", true).putLong("started", lease.started)
            .putLong("deadline", lease.deadline).putInt("boot", lease.boot)
        check(edit.commit()) { "Cannot persist maintenance deadline" }
    }
    override fun schedule(deadline: Long) {
        check(Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            "Exact alarm permission is required before opening maintenance"
        }
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, alarmIntent)
        alarms.cancel(retryIntent)
    }
    override fun cancel() {
        alarms.cancel(alarmIntent)
        alarms.cancel(retryIntent)
    }
    override fun retry() {
        // 保存にも失敗して記録が読めない場合でも、次回は状態確認ではなく禁止操作を実行します。
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 30_000L, retryIntent)
    }
}
