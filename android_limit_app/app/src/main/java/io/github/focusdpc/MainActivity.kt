package io.github.focusdpc

import android.app.Activity
import android.app.AlertDialog
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/** 画面の担当です。ポリシーの具体的なAPI呼び出しはPolicyManagerに集約しています。 */
class MainActivity : Activity() {
    private val tasks: PolicyTaskRunner
        get() = (application as FocusDpcApplication).policyTasks
    private val stateListener: (PolicyUiState) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        configureWindowInsets()

        findViewById<TextView>(R.id.configured_hostname).text =
            getString(R.string.configured_hostname, PolicyConfig.NEXTDNS_HOSTNAME)
        findViewById<Button>(R.id.internet_button).setOnClickListener { request(Access.INTERNET) }
        findViewById<Button>(R.id.update_button).setOnClickListener { request(Access.UPDATE) }
        findViewById<Button>(R.id.apply_button).setOnClickListener { tasks.applyPolicies() }
        findViewById<Button>(R.id.refresh_button).setOnClickListener {
            tasks.refresh()
            refreshLineBrowserStatus()
        }
        findViewById<Button>(R.id.line_browser_settings_button).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.line_browser_settings_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        tasks.observe(stateListener)
        handler.post(tick)
    }

    override fun onResume() {
        super.onResume()
        // 設定画面やADB側で変更されている場合も、戻ってきたときに最新状態を読みます。
        tasks.refresh()
        refreshLineBrowserStatus()
    }

    override fun onStop() {
        // 破棄されたActivityをApplicationが保持し続けることを防ぎます。
        confirmation?.dismiss()
        handler.removeCallbacks(tick)
        tasks.stopObserving(stateListener)
        super.onStop()
    }

    private fun render(ui: PolicyUiState) {
        current = ui
        renderWindows()
        val status = ui.status
        showStatus(R.id.owner_status, status?.deviceOwner)
        showStatus(R.id.dns_status, status?.nextDnsConfigured, isDns = true)
        showStatus(R.id.dns_restriction_status, status?.privateDnsChangesBlocked)
        showStatus(R.id.install_status, status?.appInstallationBlocked)
        showStatus(R.id.uninstall_status, status?.selfUninstallBlocked)

        findViewById<Button>(R.id.apply_button).isEnabled = !ui.busy
        findViewById<Button>(R.id.refresh_button).isEnabled = !ui.busy
        findViewById<ProgressBar>(R.id.progress).visibility = if (ui.busy) View.VISIBLE else View.GONE

        val hostView = findViewById<TextView>(R.id.current_hostname)
        hostView.text = getString(R.string.current_hostname, status?.currentDnsHostname ?: getString(R.string.none))
        findViewById<TextView>(R.id.owner_hint).visibility =
            if (status?.deviceOwner == true) View.GONE else View.VISIBLE

        val resultView = findViewById<TextView>(R.id.action_result)
        val details = buildList {
            ui.actionResult?.let { result ->
                add(result.summary)
                result.steps.forEach { step -> add(getString(R.string.result_line, step.label, step.detail)) }
            }
            status?.readErrors?.let { addAll(it) }
        }
        resultView.text = details.joinToString("\n")
        resultView.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE
    }

    private var current = PolicyUiState()
    private var confirmation: AlertDialog? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastRefresh = 0L
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val phone = current.phone
            val expired = phone != null && listOf(phone.internetUntil, phone.updateUntil, phone.pcUntil)
                .any { it in 1..now }
            if (confirmation == null && !current.busy && (expired || now - lastRefresh >= 30_000)) {
                lastRefresh = now
                tasks.refresh()
            }
            renderWindows()
            handler.postDelayed(this, 1000)
        }
    }

    private fun request(access: Access) {
        val phone = current.phone ?: return
        val net = access == Access.INTERNET
        val active = if (net) phone.internetUntil > 0 || phone.dnsPending
            else phone.updateUntil > 0 || phone.updatePending
        if (active) {
            tasks.change(access, close = true)
            return
        }
        if (confirmation != null) return
        val prompt = getString(if (net) R.string.internet_prompt else R.string.update_prompt)
        val left = if (net) phone.internetLeft else phone.updatesLeft
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (net) R.string.internet_title else R.string.update_title)
            .setMessage(getString(R.string.confirm_prompt, prompt, left))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.window_confirm) { _, _ -> tasks.change(access, close = false) }
            .show()
        confirmation = dialog
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.filterTouchesWhenObscured = true
        button.isEnabled = false
        val timer = object : CountDownTimer(10_000, 250) {
            override fun onTick(ms: Long) {
                button.text = getString(R.string.wait_seconds, (ms + 999) / 1000)
            }
            override fun onFinish() {
                button.setText(R.string.window_confirm)
                button.isEnabled = true
            }
        }.start()
        dialog.setOnDismissListener {
            timer.cancel()
            confirmation = null
        }
    }

    private fun renderWindows() {
        val netButton = findViewById<Button>(R.id.internet_button)
        val updateButton = findViewById<Button>(R.id.update_button)
        val notice = findViewById<TextView>(R.id.window_notice)
        val phone = current.phone
        val status = current.status
        netButton.isEnabled = false
        updateButton.isEnabled = false
        if (phone == null || status?.deviceOwner != true) {
            notice.setText(if (status?.deviceOwner == true) R.string.operation_failed else R.string.owner_hint)
            return
        }
        val now = SystemClock.elapsedRealtime()
        fun timer(until: Long, format: Int = R.string.time_left): String {
            val secs = (maxOf(0L, until - now) + 999) / 1000
            return getString(format, secs / 60, secs % 60)
        }
        fun showTimer(id: Int, text: String) {
            findViewById<TextView>(id).apply {
                this.text = text
                visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
        }
        val net = phone.internetUntil > 0 || phone.dnsPending
        val update = phone.updateUntil > 0 || phone.updatePending
        val available = !net && !update && status.appInstallationBlocked == true && phone.pcUntil == 0L
        val configured = status.nextDnsConfigured == true && status.privateDnsChangesBlocked == true
        findViewById<TextView>(R.id.internet_left).text = getString(R.string.daily_left,
            getString(R.string.internet_title), phone.internetLeft, Access.INTERNET.limit)
        findViewById<TextView>(R.id.update_left).text = getString(R.string.daily_left,
            getString(R.string.update_title), phone.updatesLeft, Access.UPDATE.limit)
        showTimer(R.id.internet_timer, when {
            phone.internetUntil > 0 -> timer(phone.internetUntil)
            phone.cooldownUntil > now -> timer(phone.cooldownUntil, R.string.cooldown)
            else -> ""
        })
        showTimer(R.id.update_timer, when {
            phone.updateUntil > 0 -> timer(phone.updateUntil)
            phone.pcUntil > 0 -> getString(R.string.pc_active, timer(phone.pcUntil))
            else -> ""
        })
        netButton.setText(if (net) R.string.window_end else R.string.internet_open)
        updateButton.setText(if (update) R.string.window_end else R.string.update_open)
        netButton.isEnabled = !current.busy && (net || (available && configured &&
            phone.internetLeft > 0 && phone.cooldownUntil <= now))
        updateButton.isEnabled = !current.busy && (update || (available && phone.updatesLeft > 0))
        notice.text = buildList {
            if (phone.dnsPending) add(getString(R.string.dns_pending))
            if (phone.updatePending) add(getString(R.string.install_pending))
            if (!net && phone.linkedDns) add(getString(R.string.linked_dns_active))
            else if (!net && !configured) add(getString(R.string.window_dns_required))
            if (phone.failures.isNotEmpty()) add(getString(R.string.failed_apps, phone.failures.joinToString()))
            if (phone.suspended.isNotEmpty()) add(getString(R.string.held_apps, phone.suspended.joinToString()))
        }.joinToString("\n")
    }

    private fun showStatus(viewId: Int, value: Boolean?, isDns: Boolean = false) {
        findViewById<TextView>(viewId).apply {
            setText(when (value) {
                true -> if (isDns) R.string.state_configured else R.string.state_enabled
                false -> if (isDns) R.string.state_unconfigured else R.string.state_disabled
                null -> R.string.state_unknown
            })
            setTextColor(getColor(if (value == true) R.color.active else R.color.muted))
        }
    }

    private fun refreshLineBrowserStatus() {
        val manager = getSystemService(AccessibilityManager::class.java)
        val component = ComponentName(this, LineBrowserAccessibilityService::class.java)
        val enabled = manager?.isEnabled == true && manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any {
            val info = it.resolveInfo.serviceInfo
            ComponentName(info.packageName, info.name) == component
        }
        findViewById<TextView>(R.id.line_browser_status).setText(
            if (enabled) R.string.line_browser_enabled else R.string.line_browser_disabled
        )
    }

    /** Android 15以降のedge-to-edge表示でも、ボタンがシステムバーに隠れないようにします。 */
    private fun configureWindowInsets() {
        if (Build.VERSION.SDK_INT >= 35) {
            val root = findViewById<View>(R.id.main_scroll)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            root.requestApplyInsets()
        }
    }
}
