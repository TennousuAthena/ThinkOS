package moe.kiwi.thinkos.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import moe.kiwi.thinkos.net.LocalNetworkPolicy
import java.net.Inet4Address

internal class LinkDiscovery(context: Context, private val handler: Handler) {
    data class Info(val id: String, val name: String, val fp: String, val model: String, val port: Int)
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val networks = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var desired: Info? = null
    private var generation = 0L
    private var listener: NsdManager.RegistrationListener? = null
    private var registered = false
    private var unregistering = false
    private var advertised = -1L
    private val changes = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
        override fun onLost(network: Network) = refresh()
        private fun refresh() { handler.post { generation++; reconcile() } }
    }

    fun set(info: Info?) {
        if (desired == info) return
        if (desired == null && info != null) networks.registerDefaultNetworkCallback(changes)
        if (desired != null && info == null) runCatching { networks.unregisterNetworkCallback(changes) }
        desired = info
        generation++
        reconcile()
    }

    fun addresses(port: Int): List<String> {
        val net = networks.activeNetwork ?: return emptyList()
        return networks.getLinkProperties(net)?.linkAddresses.orEmpty().map { it.address }
            .filter { !it.isLoopbackAddress && LocalNetworkPolicy.privateAddress(it) }
            .sortedBy { if (it is Inet4Address) 0 else 1 }.mapNotNull { address -> address.hostAddress?.let {
                if (address is Inet4Address) "$it:$port" else "[" + it.substringBefore('%') + "]:$port"
            } }.distinct().take(3)
    }

    private fun reconcile() {
        val old = listener
        if (old != null) {
            if (registered && advertised != generation && !unregistering) {
                unregistering = true
                runCatching { nsd.unregisterService(old) }.onFailure { reset(old) }
            }
            return
        }
        val info = desired ?: return
        if (addresses(info.port).isEmpty()) return
        advertised = generation
        val delegate = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(service: NsdServiceInfo) { handler.post { if (listener === this) { registered = true; reconcile() } } }
            override fun onRegistrationFailed(service: NsdServiceInfo, code: Int) { handler.post { reset(this) } }
            override fun onServiceUnregistered(service: NsdServiceInfo) { handler.post { reset(this) } }
            override fun onUnregistrationFailed(service: NsdServiceInfo, code: Int) { handler.post {
                if (listener === this) { unregistering = false; handler.postDelayed(::reconcile, 1000) }
            } }
        }
        listener = delegate
        val record = NsdServiceInfo().apply {
            serviceName = info.name; serviceType = "_thinkos-link._tcp"; port = info.port
            setAttribute("v", "1"); setAttribute("id", info.id.take(16)); setAttribute("name", info.name)
            setAttribute("fp", info.fp.take(16)); setAttribute("m", info.model)
        }
        runCatching { nsd.registerService(record, NsdManager.PROTOCOL_DNS_SD, delegate) }.onFailure { reset(delegate) }
    }

    private fun reset(previous: NsdManager.RegistrationListener) {
        if (previous !== listener) return
        listener = null; registered = false; unregistering = false
        if (desired != null) handler.postDelayed(::reconcile, 1000)
    }
}
