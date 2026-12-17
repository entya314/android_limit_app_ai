package io.github.focusdpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import java.util.concurrent.Executors

data class PhoneState(
    val internetLeft: Int,
    val updatesLeft: Int,
    val cooldownUntil: Long,
    val internetUntil: Long,
    val updateUntil: Long,
    val pcUntil: Long,
    val suspended: Set<String>,
    val failures: Set<String>,
    val dnsPending: Boolean,
    val updatePending: Boolean,
)

internal class PhoneAccess(private val app: FocusDpcApplication) {
    private val installs get() = app.installMaintenance
    private val dpm = requireNotNull(app.getSystemService(DevicePolicyManager::class.java))
    private val users = requireNotNull(app.getSystemService(UserManager::class.java))
    private val admin = ComponentName(app, MyDeviceAdminReceiver::class.java)
    private val internet = DailyQuota(app, Access.INTERNET)
    private val updates = DailyQuota(app, Access.UPDATE)
    private val worker = Executors.newSingleThreadExecutor()
    private val target = app.createDeviceProtectedStorageContext()
        .getSharedPreferences("dns_target", Context.MODE_PRIVATE)

    private val dns = object : WindowBackend(app, "dns_window", EXPIRE, RETRY) {
        override fun isBlocked() =
            dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME &&
                dpm.getGlobalPrivateDnsHost(admin).equals(target.getString("host", null), ignoreCase = true)

        override fun setBlocked(blocked: Boolean) {
            val code = if (blocked) {
                val host = requireNotNull(target.getString("host", null))
                check(PolicyConfig.isUsableHostname(host))
                dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host)
            } else {
                dpm.setGlobalPrivateDnsModeOpportunistic(admin)
            }
            check(code == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR)
            if (!blocked) check(dpm.getGlobalPrivateDnsMode(admin) ==
                DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC)
        }
    }
    private val network = InstallMaintenanceController(dns, PHONE_WINDOW)

    @Synchronized
    fun change(access: Access, close: Boolean): PolicyActionResult {
        val result = when {
            !dns.isOwner() -> return PolicyActionResult(app.getString(R.string.not_device_owner))
            close && access == Access.UPDATE -> installs.closePhone()
            close -> finishDns()
            dns.load() != null || installs.status().code != "BLOCKED" ->
                return PolicyActionResult(app.getString(R.string.window_busy))
            access == Access.UPDATE -> installs.openPhone(updates)
            else -> {
                val host = PolicyConfig.NEXTDNS_HOSTNAME
                if (!PolicyConfig.isUsableHostname(host) ||
                    !users.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS) ||
                    !dpm.getGlobalPrivateDnsHost(admin).equals(host, ignoreCase = true)) {
                    return PolicyActionResult(app.getString(R.string.window_dns_required))
                }
                // 更新で定数が変わっても、解除した時点のホストに復帰します。
                check(target.edit().putString("host", host).commit())
                internet.start { network.open() }
            }
        }
        return PolicyActionResult(when (result.code) {
            "OPENED" -> app.getString(R.string.window_opened)
            "BLOCKED" -> app.getString(R.string.window_closed)
            "LIMIT" -> app.getString(R.string.window_limit)
            else -> app.getString(R.string.window_error, result.code)
        })
    }

    @Synchronized
    fun finishDns(): InstallMaintenanceController.Result {
        if (dns.load() == null) return InstallMaintenanceController.Result(true, "BLOCKED")
        val result = network.close()
        internet.ended()
        return result
    }

    @Synchronized
    private fun reconcile(force: Boolean): InstallMaintenanceController.Result? {
        if (dns.load() == null) return null
        if (force) return finishDns()
        return network.status().also {
            if (it.code == "BLOCKED" || it.code == "FAILED_BLOCKED") internet.ended()
        }
    }

    fun reconcileAsync(force: Boolean = false, done: () -> Unit = {}) {
        worker.execute {
            try {
                reconcile(force)
            } catch (e: RuntimeException) {
                Log.e("FocusDPC.DNS", "Cannot restore DNS", e)
                dns.retry()
            } finally {
                done()
            }
        }
    }

    @Synchronized
    fun state(): PhoneState {
        val net = reconcile(false)
        val (left, wait) = internet.state()
        val install = installs.status()
        val mobile = installs.phoneActive()
        val now = SystemClock.elapsedRealtime()
        fun until(seconds: Long) = if (seconds > 0) now + seconds * 1000 else 0L
        val deadline = until(install.remainingSeconds)
        return PhoneState(left, updates.state().first, now + wait, until(net?.remainingSeconds ?: 0),
            if (mobile) deadline else 0L, if (mobile) 0L else deadline,
            installs.suspended(), installs.failedPackages(),
            dns.load() != null && net?.code != "OPEN", mobile && install.code != "OPEN")
    }

    companion object {
        const val EXPIRE = "io.github.focusdpc.DNS_EXPIRE"
        const val RETRY = "io.github.focusdpc.DNS_RETRY"
    }
}
