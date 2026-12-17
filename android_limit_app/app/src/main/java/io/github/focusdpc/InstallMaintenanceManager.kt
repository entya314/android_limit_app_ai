package io.github.focusdpc

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager
import android.util.Log
import java.util.concurrent.Executors

internal class InstallMaintenanceManager(context: Context) {
    private val app = context.applicationContext
    private val dpm = requireNotNull(app.getSystemService(DevicePolicyManager::class.java))
    private val users = requireNotNull(app.getSystemService(UserManager::class.java))
    private val admin = ComponentName(app, MyDeviceAdminReceiver::class.java)
    private val guard = NewAppGuard(app, dpm, admin)
    val internet = DailyQuota(app, Access.INTERNET)
    private val dnsRecord = app.createDeviceProtectedStorageContext()
        .getSharedPreferences("maintenance_dns", Context.MODE_PRIVATE)
    private val linkedDns = MaintenanceDns(object : MaintenanceDns.Device {
        override var savedHost: String?
            get() = dnsRecord.getString("host", null)
            set(value) {
                check(dnsRecord.edit().putString("host", value).commit())
            }

        override fun currentHost(): String? {
            val mode = dpm.getGlobalPrivateDnsMode(admin)
            check(mode != DevicePolicyManager.PRIVATE_DNS_MODE_UNKNOWN)
            return if (mode == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME) {
                requireNotNull(dpm.getGlobalPrivateDnsHost(admin))
            } else null
        }

        override fun automatic() = dpm.getGlobalPrivateDnsMode(admin) ==
            DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC

        override fun useAutomatic() {
            check(dpm.setGlobalPrivateDnsModeOpportunistic(admin) ==
                DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR)
        }

        override fun useHost(host: String) {
            check(dpm.setGlobalPrivateDnsModeSpecifiedHost(admin, host) ==
                DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR)
        }
    })
    private val backend = object : WindowBackend(app, "install_maintenance", ACTION_EXPIRE, ACTION_RETRY) {
        override fun isBlocked() = users.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS)
        override fun setBlocked(blocked: Boolean) {
            if (blocked) dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
            else dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
        }
    }
    private val pc = InstallMaintenanceController(backend, linkedDns = linkedDns)
    private val phone = InstallMaintenanceController(backend, PHONE_WINDOW, linkedDns)
    private val controller get() = if (guard.active) phone else pc

    fun open() = withLock {
        if (guard.active || (app as FocusDpcApplication).phone.searchPending()) {
            InstallMaintenanceController.Result(false, "PHONE_ACTIVE")
        } else report(pc.open())
    }

    fun openPhone(quota: DailyQuota) = withLock {
        if (!backend.isOwner() || guard.active || pc.status().code != "BLOCKED") {
            return@withLock InstallMaintenanceController.Result(false, "NOT_BLOCKED")
        }
        guard.begin()
        try {
            report(quota.start { phone.open() })
        } finally {
            if (guard.active && backend.isBlocked()) guard.scan(finish = true)
        }
    }

    fun closePhone() = withLock {
        if (guard.active) close() else InstallMaintenanceController.Result(false, "NO_WINDOW")
    }

    fun status() = withLock { report(controller.status()) }
    fun close() = withLock { report(controller.close()) }
    fun onBoot() = withLock { report(controller.onBoot()) }
    fun hasDnsRecord() = withLock { linkedDns.pending }
    fun phoneActive() = withLock { guard.active }
    fun suspended() = withLock { guard.suspended }
    fun failedPackages() = withLock { guard.failed }
    fun restorePackage(name: String) = withLock {
        backend.isOwner() && !guard.active && guard.restore(name)
    }

    /** インストール禁止を確認してから、連動したDNSを同じワーカーで復元します。 */
    fun reconcileAsync(afterBoot: Boolean = false, forceClose: Boolean = false, onComplete: () -> Unit = {}) {
        RECOVERY_WORKER.execute {
            try {
                if (forceClose) close() else if (afterBoot) onBoot() else status()
            } catch (exception: RuntimeException) {
                Log.e("FocusDPC.Maintenance", "Cannot reconcile maintenance", exception)
            } finally {
                onComplete()
            }
        }
    }

    fun <T> withLock(action: () -> T): T = synchronized(LOCK) { action() }

    private fun report(result: InstallMaintenanceController.Result): InstallMaintenanceController.Result {
        if (guard.active && result.code != "NOT_OWNER") {
            try {
                val ended = result.code == "BLOCKED" || result.code == "DNS_RESTORE_FAILED"
                if (ended) internet.afterUpdate()
                guard.scan(finish = ended || result.code == "FAILED_BLOCKED")
            } catch (e: RuntimeException) {
                Log.e("FocusDPC.Maintenance", "Cannot verify new packages", e)
                backend.retry()
                return InstallMaintenanceController.Result(false, "SCAN_FAILED")
            }
        }
        if (!result.success) Log.w("FocusDPC.Maintenance", "Maintenance: ${result.code}")
        return result
    }

    companion object {
        const val ACTION_EXPIRE = "io.github.focusdpc.INSTALL_MAINTENANCE_EXPIRE"
        const val ACTION_RETRY = "io.github.focusdpc.INSTALL_MAINTENANCE_RETRY"
        private val LOCK = Any()
        private val RECOVERY_WORKER = Executors.newSingleThreadExecutor { task ->
            Thread(task, "FocusDPC-install-recovery")
        }
    }
}
