package io.github.focusdpc

/**
 * インストール許可と同じ期限を使うため、独立した検索枠・アラームは作りません。
 * APK更新で設定定数が変わっても、開始前の端末のホスト名を復元します。
 */
internal class MaintenanceDns(private val device: Device) {
    interface Device {
        var savedHost: String?
        fun currentHost(): String?
        fun automatic(): Boolean
        fun useAutomatic()
        fun useHost(host: String)
    }

    val pending get() = device.savedHost != null

    fun pause() {
        check(!pending)
        val host = device.currentHost() ?: return
        // 未設定・他社のDNS設定は変更しません。
        if (!host.endsWith(".dns.nextdns.io", ignoreCase = true) &&
            !host.equals(PolicyConfig.NEXTDNS_HOSTNAME, ignoreCase = true)) return
        check(PolicyConfig.isUsableHostname(host))
        device.savedHost = host
        device.useAutomatic()
        check(device.automatic())
    }

    fun restore() {
        val host = device.savedHost ?: return
        check(PolicyConfig.isUsableHostname(host))
        if (!host.equals(device.currentHost(), ignoreCase = true)) device.useHost(host)
        check(host.equals(device.currentHost(), ignoreCase = true))
        device.savedHost = null
    }
}
