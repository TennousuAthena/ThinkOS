package moe.kiwi.thinkos.link

import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

internal class LinkFault(val status: Int, val code: String, val retryAfter: Long? = null, val received: Long? = null,
                         val rev: String? = null, val fields: List<LinkSettingIssue>? = null, val problems: List<LinkDeckProblem>? = null,
                         val reason: String? = null, val offer: JSONObject? = null) : Exception(code)

internal class LinkAccounts(
    saved: JSONObject?,
    private val persist: (JSONObject) -> Unit,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val boot: Int,
    private val random: SecureRandom = SecureRandom(),
) {
    private data class Account(val client: LinkClient, val digest: ByteArray)
    private var accounts = listOf<Account>()
    private var failures = 0
    private var until = 0L
    private var flushAt = 0L

    init {
        if (saved != null) {
            val entries = saved.getJSONArray("clients")
            require(entries.length() <= LinkLimits.clients)
            accounts = List(entries.length()) { index ->
                val entry = entries.getJSONObject(index)
                Account(LinkClient.fromJson(entry), LinkSas.decode(entry.getString("digest"), 32))
            }
            failures = saved.getInt("failures")
            require(failures in 0..LinkLimits.attempts)
            until = if (failures == LinkLimits.attempts && saved.getInt("boot") != boot) elapsed() + LinkLimits.lockMs else saved.getLong("until")
            if (saved.getInt("boot") != boot) save(accounts, failures, until)
        }
    }

    private fun save(next: List<Account>, failed: Int = failures, lockUntil: Long = until) {
        val serialized = JSONArray()
        for (account in next) serialized.put(account.client.toJson().put("digest", LinkSas.encode(account.digest)))
        persist(JSONObject().put("clients", serialized).put("failures", failed).put("until", lockUntil).put("boot", boot))
        accounts = next
        failures = failed
        until = lockUntil
        flushAt = elapsed() + 60000
    }

    @Synchronized fun checkLock() {
        if (failures < LinkLimits.attempts) return
        val remaining = until - elapsed()
        if (remaining > 0) throw LinkFault(423, "locked", remaining)
        save(accounts, 0, 0)
    }

    @Synchronized fun fail() {
        checkLock()
        val count = failures + 1
        save(accounts, count, if (count == LinkLimits.attempts) elapsed() + LinkLimits.lockMs else 0L)
        checkLock()
    }

    @Synchronized fun grant(id: String, name: String, platform: String): String {
        checkLock()
        val others = accounts.filter { it.client.clientId != id }
        if (others.size >= LinkLimits.clients) throw LinkFault(409, "too_many_clients")
        val token = LinkSas.encode(ByteArray(32).also(random::nextBytes))
        val now = wall()
        val client = LinkClient(id, name, platform, "owner", now, now, false)
        save(others + Account(client, digest(token)), 0, 0)
        return token
    }

    @Synchronized fun authorize(header: String?): LinkClient {
        val token = header?.takeIf { it.startsWith("Bearer ") }?.substring(7)
        if (token == null || token.length != 43) throw LinkFault(401, "unauthorized")
        val input = digest(token)
        val account = accounts.firstOrNull { MessageDigest.isEqual(it.digest, input) } ?: throw LinkFault(401, "unauthorized")
        val updated = account.copy(client = account.client.copy(lastSeenAt = wall()))
        val next = accounts.map { if (it === account) updated else it }
        if (elapsed() >= flushAt) save(next) else accounts = next
        return updated.client
    }

    @Synchronized fun clients(self: String?) = accounts.map { it.client.copy(self = it.client.clientId == self) }
    @Synchronized fun remove(id: String): Boolean {
        val next = accounts.filter { it.client.clientId != id }
        if (accounts.size == next.size) return false
        save(next)
        return true
    }

    private fun digest(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))
}
