package io.github.focusdpc

import android.content.Context
import android.os.SystemClock
import android.os.Build
import android.provider.Settings
import java.time.Instant
import java.time.ZoneId

internal const val PHONE_WINDOW = 10 * 60_000L
internal const val COOLDOWN = 15 * 60_000L

internal enum class Access(val limit: Int) { INTERNET(5), UPDATE(1) }

internal data class Balance(val day: Long, val used: Int, val availableAt: Long) {
    fun today(date: Long) = if (date > day) copy(day = date, used = 0) else this

    fun spend(access: Access, now: Long): Balance? {
        if (now < availableAt || used >= access.limit) return null
        val next = if (access == Access.INTERNET) now + PHONE_WINDOW + COOLDOWN else 0L
        return copy(used = used + 1, availableAt = next)
    }

    fun afterUpdate(now: Long) = copy(availableAt = maxOf(availableAt, now + COOLDOWN))

    fun end(now: Long) = copy(availableAt = minOf(availableAt, now + COOLDOWN))
}

/** 同じ起動中は壁時計を再参照せず、タイムゾーンも初回のものを使います。 */
internal class DailyQuota(context: Context, private val access: Access) {
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("quota_${access.name}", Context.MODE_PRIVATE)
    private val contextResolver = context.contentResolver
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun now(): Long {
        check(boot >= 0)
        val elapsed = SystemClock.elapsedRealtime()
        if (prefs.getInt("boot", -1) != boot) {
            val last = prefs.getLong("last", 0)
            val network = if (Build.VERSION.SDK_INT >= 33) {
                runCatching { SystemClock.currentNetworkTimeClock().millis() }.getOrNull()
            } else null
            val automatic = Settings.Global.getInt(contextResolver, Settings.Global.AUTO_TIME, 0) == 1
            // 再起動時に手動で時計を進めても、新しい枠を与えません。
            val wall = maxOf(last, network ?: if (automatic || last == 0L) System.currentTimeMillis()
                else last + elapsed)
            val zone = prefs.getString("zone", ZoneId.systemDefault().id)
            check(prefs.edit().putLong("origin", wall - elapsed).putInt("boot", boot)
                .putString("zone", zone).commit())
        }
        return prefs.getLong("origin", 0) + elapsed
    }

    private fun read(time: Long): Balance {
        val zone = ZoneId.of(prefs.getString("zone", null))
        val day = Instant.ofEpochMilli(time).atZone(zone).toLocalDate().toEpochDay()
        return Balance(prefs.getLong("day", day), prefs.getInt("used", 0),
            prefs.getLong("next", 0)).today(day)
    }

    private fun save(balance: Balance, time: Long) {
        check(prefs.edit().putLong("day", balance.day).putInt("used", balance.used)
            .putLong("next", balance.availableAt).putLong("last", time).commit())
    }

    fun state(): Pair<Int, Long> {
        val time = now()
        val balance = read(time)
        return (access.limit - balance.used) to maxOf(0L, balance.availableAt - time)
    }

    fun start(open: () -> InstallMaintenanceController.Result): InstallMaintenanceController.Result {
        val time = now()
        val before = read(time)
        val after = before.spend(access, time) ?: return InstallMaintenanceController.Result(false, "LIMIT")
        // 解除直後にプロセスが停止しても上限を超えないよう、先に予約します。
        save(after, time)
        val result = open()
        if (result.code != "OPENED" && result.code != "RESTORE_FAILED") save(before, time)
        return result
    }

    fun afterUpdate() {
        val time = now()
        save(read(time).afterUpdate(time), time)
    }

    fun ended() {
        val time = now()
        save(read(time).end(time), time)
    }
}
