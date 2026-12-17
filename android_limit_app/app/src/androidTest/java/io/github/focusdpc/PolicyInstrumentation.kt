package io.github.focusdpc

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.view.inspector.WindowInspector
import android.widget.Button
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.net.Uri

/**
 * 追加のテストライブラリを使わず、実際の端末管理APIを検証します。
 * Device Ownerの登録・解除はscripts/emulator_smoke_test.pyがADBで実施します。
 * 制限を変更するため、実機での実行を明示的に拒否します。
 */
class PolicyInstrumentation : Instrumentation() {
    private var scenario = "non_owner"

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("scenario") ?: "non_owner"
        start()
    }

    private fun awaitUi(ready: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        do {
            var done = false
            runOnMainSync { done = ready() }
            if (done) return
            SystemClock.sleep(200)
        } while (SystemClock.elapsedRealtime() - start < 45_000)
        error("Timed out waiting for phone UI")
    }

    private fun openUpdateFromScreen() {
        val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            awaitUi { activity.findViewById<Button>(R.id.update_button).isEnabled }
            var clickedAt = 0L
            var initiallyDisabled = false
            var confirm: Button? = null
            runOnMainSync {
                clickedAt = SystemClock.elapsedRealtime()
                activity.findViewById<Button>(R.id.update_button).performClick()
                confirm = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
                    it.findViewById<Button>(android.R.id.button1)
                }
                initiallyDisabled = confirm?.isEnabled == false
            }
            check(initiallyDisabled)
            awaitUi { confirm?.isEnabled == true }
            check(SystemClock.elapsedRealtime() - clickedAt >= 10_000)
            runOnMainSync { confirm?.performClick() }
            awaitUi {
                activity.findViewById<Button>(R.id.update_button).text ==
                    targetContext.getString(R.string.window_end)
            }
        } finally {
            runOnMainSync { activity.finish() }
        }
    }

    override fun onStart() {
        val output = Bundle()
        try {
            check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
                "このテストはAndroid Emulator専用です。実機では制限を変更しません。"
            }
            val manager = PolicyManager(targetContext)
            val dpm = requireNotNull(targetContext.getSystemService(DevicePolicyManager::class.java))
            val admin = ComponentName(targetContext, MyDeviceAdminReceiver::class.java)
            val userManager = requireNotNull(targetContext.getSystemService(UserManager::class.java))

            when (scenario) {
                "non_owner" -> {
                    check(manager.readStatus().deviceOwner == false)
                    check(manager.applyPolicies().summary == targetContext.getString(R.string.not_device_owner))
                    check(manager.clearBetaPolicies().summary == targetContext.getString(R.string.not_device_owner))
                    check(manager.readStatus().nextDnsConfigured == null)
                    check(manager.readStatus().selfUninstallBlocked == null)
                }
                "owner_apply", "owner_repeat" -> {
                    check(manager.readStatus().deviceOwner == true)
                    val result = manager.applyPolicies()
                    check(result.steps.size == 4)
                    val state = manager.readStatus()
                    check(state.appInstallationBlocked == true)
                    check(state.selfUninstallBlocked == true)
                    if (!PolicyConfig.isUsableHostname(PolicyConfig.NEXTDNS_HOSTNAME)) {
                        check(!result.steps[0].success)
                        check(!result.steps[1].success)
                        check(state.privateDnsChangesBlocked == false)
                        check(state.nextDnsConfigured == false)
                    }
                    check(!userManager.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES))
                    check(!userManager.hasUserRestriction(UserManager.DISALLOW_FACTORY_RESET))
                }
                "owner_dns_failure" -> {
                    check(manager.readStatus().deviceOwner == true)
                    // API 29はアプリ側でTLS接続を確認します。権限不足による失敗を取り違えません。
                    check(targetContext.checkSelfPermission(Manifest.permission.INTERNET) ==
                        PackageManager.PERMISSION_GRANTED)
                    check(manager.clearBetaPolicies().steps.all { it.success })
                    // .invalidは予約ドメインです。実際のDNS APIの失敗経路を検証します。
                    val failureManager = PolicyManager(targetContext, "focusdpc-test.invalid")
                    val result = failureManager.applyPolicies()
                    check(!result.steps[0].success)
                    check(result.steps[0].detail == targetContext.getString(R.string.dns_host_not_serving))
                    check(!result.steps[1].success)
                    check(result.steps[2].success && result.steps[3].success)
                    val state = failureManager.readStatus()
                    check(state.nextDnsConfigured == false)
                    check(state.privateDnsChangesBlocked == false)
                    check(state.appInstallationBlocked == true)
                    check(state.selfUninstallBlocked == true)
                }
                "owner_clear" -> {
                    check(manager.readStatus().deviceOwner == true)
                    check(manager.clearBetaPolicies().steps.all { it.success })
                    val state = manager.readStatus()
                    check(state.appInstallationBlocked == false)
                    check(state.privateDnsChangesBlocked == false)
                    check(state.selfUninstallBlocked == false)
                    check(dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC)
                    // テストの後片付けはDevice Owner自体を解除しません。
                    check(state.deviceOwner == true)
                }
                "fixture_dns" -> {
                    // 使い捨てAVD上でのみ、外部TLSサーバーなしで初期状態を作ります。
                    val host = "focusdpc-offline-test.dns.nextdns.io"
                    dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
                    try {
                        for (setting in listOf("private_dns_specifier $host", "private_dns_mode hostname")) {
                            val fd = uiAutomation.executeShellCommand("settings put global $setting")
                            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use {
                                check(it.readText().isBlank())
                            }
                        }
                    } finally {
                        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
                    }
                    check(dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME)
                    check(dpm.getGlobalPrivateDnsHost(admin) == host)
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
                }
                "phone_open" -> {
                    val app = targetContext.applicationContext as FocusDpcApplication
                    val hadNextDns = dpm.getGlobalPrivateDnsHost(admin)?.endsWith(".dns.nextdns.io") == true &&
                        dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME
                    val searches = app.phone.state().internetLeft
                    // 使い捨てエミュレータで同日に繰り返すため、更新回数だけを初期化します。
                    check(app.createDeviceProtectedStorageContext()
                        .getSharedPreferences("quota_UPDATE", 0).edit().clear().commit())
                    check(app.phone.state().updatesLeft == 1)
                    openUpdateFromScreen()
                    val state = app.phone.state()
                    check(state.updateUntil > android.os.SystemClock.elapsedRealtime())
                    check(state.updatesLeft == 0)
                    check(!userManager.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
                    check(app.installMaintenance.open().code == "PHONE_ACTIVE")
                    check(state.internetLeft == searches)
                    check(state.linkedDns == hadNextDns)
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
                    if (hadNextDns) {
                        check(dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC)
                    }
                }
                "phone_closed" -> {
                    val app = targetContext.applicationContext as FocusDpcApplication
                    check(dpm.isPackageSuspended(admin, "io.github.focusdpc.fixture"))
                    check(!dpm.isPackageSuspended(admin, "io.github.focusdpc.test"))
                    app.phone.change(Access.UPDATE, close = false)
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
                    val state = app.phone.state()
                    check(state.updatesLeft == 0)
                    check(state.cooldownUntil > SystemClock.elapsedRealtime())
                    check(!state.linkedDns)
                }
                "phone_restored" -> {
                    check(!dpm.isPackageSuspended(admin, "io.github.focusdpc.fixture"))
                }
                "owner_maintenance" -> {
                    check(dpm.isDeviceOwnerApp(targetContext.packageName))
                    val maintenance = (targetContext.applicationContext as FocusDpcApplication).installMaintenance
                    dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
                    dpm.setUninstallBlocked(admin, targetContext.packageName, true)
                    val dnsMode = dpm.getGlobalPrivateDnsMode(admin)
                    val dnsHost = dpm.getGlobalPrivateDnsHost(admin)
                    check(maintenance.open().code == "OPENED")
                    check(!userManager.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
                    if (dnsHost?.endsWith(".dns.nextdns.io") == true &&
                        dnsMode == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME) {
                        check(dpm.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC)
                    } else {
                        check(dpm.getGlobalPrivateDnsMode(admin) == dnsMode)
                    }
                    check(dpm.isUninstallBlocked(admin, targetContext.packageName))
                    check(dpm.isDeviceOwnerApp(targetContext.packageName))
                    val remaining = maintenance.status().remainingSeconds
                    check(maintenance.open().remainingSeconds <= remaining)
                    // DUMP権限の模擬付与だけでは、通常アプリのUIDをshellには偽装できません。
                    uiAutomation.adoptShellPermissionIdentity(Manifest.permission.DUMP)
                    try {
                        var rejected = false
                        try {
                            targetContext.contentResolver.call(Uri.parse("content://io.github.focusdpc.maintenance"),
                                "open", null, null)
                        } catch (_: SecurityException) { rejected = true }
                        check(rejected) { "An app could invoke the PC-only entry point" }
                    } finally {
                        uiAutomation.dropShellPermissionIdentity()
                    }
                    check(maintenance.onBoot().code == "BLOCKED")
                    check(dpm.getGlobalPrivateDnsMode(admin) == dnsMode)
                    if (dnsMode == DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME) {
                        check(dpm.getGlobalPrivateDnsHost(admin) == dnsHost)
                    }
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_INSTALL_APPS))
                    check(userManager.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
                    check(maintenance.open().success)
                    // 画面の既存操作による再適用でも、一時許可を終了できることを確認します。
                    manager.applyPolicies()
                    check(maintenance.status().code == "BLOCKED")
                }
                "hostname_validation" -> {
                    check(targetContext.checkSelfPermission(Manifest.permission.INTERNET) ==
                        PackageManager.PERMISSION_GRANTED)
                    check(!PolicyConfig.isUsableHostname("YOUR_ID.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("your_id.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("https://abcdef.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("bad host.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("-abc.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("abc-.dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname("a".repeat(64) + ".dns.nextdns.io"))
                    check(!PolicyConfig.isUsableHostname(""))
                    check(PolicyConfig.isUsableHostname("abcdef.dns.nextdns.io"))
                    check(PolicyConfig.isUsableHostname("my-phone-abcdef.dns.nextdns.io"))
                }
                else -> error("不明なテスト: $scenario")
            }
            output.putString("stream", "\nFOCUSDPC_TEST_PASS: $scenario\n")
            finish(Activity.RESULT_OK, output)
        } catch (exception: Exception) {
            output.putString("stream", "\nFOCUSDPC_TEST_FAIL: $scenario\n${exception.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, output)
        }
    }
}
