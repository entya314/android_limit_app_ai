package io.github.focusdpc

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * Activityより長く生きるApplicationに処理を保持します。
 * 画面を回転したり一時的に別アプリへ移動したりしても、DNS設定を二重に実行しません。
 */
class FocusDpcApplication : Application() {
    val policyTasks: PolicyTaskRunner by lazy { PolicyTaskRunner(this) }
    internal val installMaintenance: InstallMaintenanceManager by lazy { InstallMaintenanceManager(this) }

    internal val phone by lazy { PhoneAccess(this) }

    override fun onCreate() {
        super.onCreate()
        // プロセスが作り直されても、保存済みの期限を確認します。許可の延長は行いません。
        // Android 8以降では暗黙のPACKAGE_ADDEDを実行時にも購読します。
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_PACKAGE_ADDED) return
                val pending = goAsync()
                installMaintenance.reconcileAsync { pending.finish() }
            }
        }
        val filter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        installMaintenance.reconcileAsync()
        phone.reconcileAsync()
    }
}
