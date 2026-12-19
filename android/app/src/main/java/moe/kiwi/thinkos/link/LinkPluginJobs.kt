package moe.kiwi.thinkos.link

import kotlinx.coroutines.*
import moe.kiwi.thinkos.net.runNetworkTask
import moe.kiwi.thinkos.plugin.RegistryRepository
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal class LinkPluginJobs(private val registry: RegistryRepository, private val allowed: () -> Boolean,
                             private val publish: (JSONObject) -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val installing = AtomicBoolean(false)

    private fun progress(id: String, state: String, error: String? = null) {
        runNetworkTask("plugin progress", ::linkLog) {
            publish(LinkPluginProgress("plugin", id, state, error).toJson())
        }
    }

    suspend fun start(action: String, id: String, consent: LinkPluginConsent?, locale: Locale) {
        if (!allowed()) throw LinkFault(503, "unavailable")
        if (!installing.compareAndSet(false, true)) throw LinkFault(409, "busy")
        val admission = CompletableDeferred<Unit>()
        val job = scope.launch {
            var accepted = false
            try {
                val installed = withTimeout(120_000L) {
                    registry.mutate(action, id, remote = RegistryRepository.RemoteInstall(locale) { offer, required ->
                        if (!allowed()) throw LinkFault(503, "unavailable")
                        authorize(consent, offer, required)
                        if (!admission.complete(Unit)) throw CancellationException("Admission expired")
                        accepted = true
                        progress(id, "installing")
                    })
                }
                if (installed) progress(id, "installed")
                else throw LinkFault(422, "plugin_rejected", reason = "activation")
            } catch (failure: Throwable) {
                if (failure is InterruptedException) Thread.currentThread().interrupt()
                val fault = failure as? LinkFault ?: when (val reason = failure.message) {
                    "trial-in-progress", "revoked", "blocked", "not-newer", "plugin-unavailable", "blob-hash" -> LinkFault(422, "plugin_rejected", reason = reason)
                    else -> LinkFault(503, "unavailable")
                }
                if (accepted) progress(id, "failed", fault.reason ?: fault.code)
                else admission.completeExceptionally(fault)
            } finally {
                admission.completeExceptionally(LinkFault(503, "unavailable"))
                installing.set(false)
            }
        }
        try { withTimeout(25_000L) { admission.await() } }
        finally { if (admission.cancelIfPending()) job.cancel() }
    }

    private fun CompletableDeferred<Unit>.cancelIfPending() = completeExceptionally(LinkFault(503, "unavailable"))

    companion object {
        fun authorize(consent: LinkPluginConsent?, offer: Map<String, Any?>, required: Boolean) {
            if (consent == null && required) throw LinkFault(428, "consent_required", offer = JSONObject(offer))
            if (consent != null && (consent.repo != offer["repo"] || consent.tier != offer["tier"] ||
                    consent.commit != offer["commit"] || consent.permissions != offer["permissions"])) {
                throw LinkFault(409, "consent_mismatch", offer = JSONObject(offer))
            }
        }
    }
}
