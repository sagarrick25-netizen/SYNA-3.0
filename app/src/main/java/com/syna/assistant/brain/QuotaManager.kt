package com.syna.assistant.brain

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Quota evidence is kept separate from the model's context/output limits. */
class QuotaManager(
    private val store: Store = Store.NONE,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    enum class Evidence { UNKNOWN, HEADER, RESPONSE, OFFICIAL, ESTIMATE }
    interface Store {
        fun read(): String
        fun write(value: String)
        companion object { val NONE = object : Store { override fun read() = ""; override fun write(value: String) = Unit } }
    }
    data class Snapshot(
        val provider: String,
        val model: String,
        val credentialId: String,
        val requestsPerMinuteLimit: Long? = null,
        val requestsPerMinuteRemaining: Long? = null,
        val requestsPerDayLimit: Long? = null,
        val requestsPerDayRemaining: Long? = null,
        val tokensPerMinuteLimit: Long? = null,
        val tokensPerMinuteRemaining: Long? = null,
        val tokensPerDayLimit: Long? = null,
        val tokensPerDayRemaining: Long? = null,
        val requestResetAtMs: Long? = null,
        val tokenResetAtMs: Long? = null,
        val cooldownUntilMs: Long? = null,
        val lastSuccessAtMs: Long? = null,
        val lastRateLimitAtMs: Long? = null,
        val evidence: Evidence = Evidence.UNKNOWN
    )

    private val records = ConcurrentHashMap<String, Snapshot>()

    companion object {
        /**
         * Parse a provider reset value into an absolute epoch millisecond time.
         *
         * Groq documents Go-style durations such as `7.66s` and `1m2.4s`, while
         * other providers send plain seconds or an absolute timestamp. Unknown
         * values stay unknown rather than being guessed.
         */
        internal fun parseResetMillis(raw: String, nowMs: Long = System.currentTimeMillis()): Long? {
            val value = raw.trim().lowercase()
            if (value.isEmpty()) return null
            value.toLongOrNull()?.let { numeric ->
                return if (numeric > 1_000_000_000_000L) numeric else nowMs + numeric.coerceAtLeast(0L) * 1_000L
            }
            value.toDoubleOrNull()?.let { seconds ->
                return nowMs + (seconds * 1_000.0).toLong().coerceAtLeast(0L)
            }
            var totalMs = 0.0
            var index = 0
            val part = Regex("(\\d+(?:\\.\\d+)?)(ms|h|m|s)")
            while (index < value.length) {
                val match = part.find(value, index) ?: return null
                if (match.range.first != index) return null
                val amount = match.groupValues[1].toDoubleOrNull() ?: return null
                totalMs += when (match.groupValues[2]) {
                    "ms" -> amount
                    "s" -> amount * 1_000.0
                    "m" -> amount * 60_000.0
                    "h" -> amount * 3_600_000.0
                    else -> return null
                }
                index = match.range.last + 1
            }
            return nowMs + totalMs.toLong().coerceAtLeast(0L)
        }
    }

    init { restore(store.read()) }

    private fun key(provider: String, model: String, credential: String) =
        "${provider.lowercase()}|$model|$credential"

    fun snapshot(provider: String, model: String, credentialId: String): Snapshot =
        records[key(provider, model, credentialId)] ?: Snapshot(provider.lowercase(), model, credentialId)

    fun isEligible(provider: String, model: String, credentialId: String): Boolean {
        val s = snapshot(provider, model, credentialId)
        val current = now()
        if ((s.cooldownUntilMs ?: 0) > current) return false
        if (s.requestsPerMinuteRemaining == 0L && (s.requestResetAtMs ?: 0) > current) return false
        if (s.tokensPerMinuteRemaining == 0L && (s.tokenResetAtMs ?: 0) > current) return false
        if (s.requestsPerDayRemaining == 0L && (s.requestResetAtMs ?: 0) > current) return false
        if (s.tokensPerDayRemaining == 0L && (s.tokenResetAtMs ?: 0) > current) return false
        return true
    }

    fun recordSuccess(provider: String, model: String, credentialId: String) {
        update(provider, model, credentialId) { it.copy(lastSuccessAtMs = now()) }
    }

    /**
     * Remaining cooldown after a rate limit or exhausted window, or 0 when this
     * exact provider/model/credential route is currently usable.
     */
    fun remainingCooldownMs(provider: String, model: String, credentialId: String): Long {
        val s = snapshot(provider, model, credentialId)
        val current = now()
        val deadlines = listOfNotNull(
            s.cooldownUntilMs?.takeIf { it > current },
            s.requestResetAtMs?.takeIf { it > current && (s.requestsPerMinuteRemaining == 0L || s.requestsPerDayRemaining == 0L) },
            s.tokenResetAtMs?.takeIf { it > current && (s.tokensPerMinuteRemaining == 0L || s.tokensPerDayRemaining == 0L) }
        )
        return deadlines.maxOrNull()?.minus(current)?.coerceAtLeast(0L) ?: 0L
    }

    fun recordRateLimit(
        provider: String,
        model: String,
        credentialId: String,
        retryAfterSeconds: Long,
        dailyExhausted: Boolean = false
    ) {
        val nowMs = now()
        val waitSeconds = retryAfterSeconds.coerceIn(1, 86_400)
        val proposedReset = nowMs + waitSeconds * 1_000
        update(provider, model, credentialId) { old ->
            // Never shorten an existing deadline; a repeated short Retry-After
            // may extend it, but unrelated routes are never touched.
            val mergedReset = maxOf(old.cooldownUntilMs ?: 0L, proposedReset)
            val mergedDayReset = if (dailyExhausted) maxOf(old.requestResetAtMs ?: 0L, proposedReset) else old.requestResetAtMs
            old.copy(
                cooldownUntilMs = mergedReset,
                lastRateLimitAtMs = nowMs,
                evidence = if (retryAfterSeconds > 0) Evidence.HEADER else old.evidence,
                requestsPerDayRemaining = if (dailyExhausted) 0L else old.requestsPerDayRemaining,
                requestResetAtMs = mergedDayReset
            )
        }
    }

    /** Drop expired route records so long-lived installs cannot grow forever. */
    fun clearExpired() {
        val current = now()
        val stale = records.filterValues { snapshot ->
            (snapshot.cooldownUntilMs ?: 0L) <= current &&
                (snapshot.requestResetAtMs ?: 0L) <= current &&
                (snapshot.tokenResetAtMs ?: 0L) <= current
        }.keys
        if (stale.isEmpty()) return
        stale.forEach { records.remove(it) }
        persist()
    }

    /** Parses only explicit provider headers; absent quota numbers remain unknown. */
    fun observeHeaders(provider: String, model: String, credentialId: String, headers: Map<String, String>) {
        val h = headers.entries.associate { it.key.lowercase() to it.value.trim() }
        fun long(vararg names: String) = names.firstNotNullOfOrNull { h[it]?.toLongOrNull() }
        fun reset(vararg names: String): Long? {
            val raw = names.firstNotNullOfOrNull { h[it] } ?: return null
            return parseResetMillis(raw, now())
        }
        val rpmLimit = long("x-ratelimit-limit-requests", "ratelimit-limit-requests", "x-ratelimit-limit")
        val rpmRemaining = long("x-ratelimit-remaining-requests", "ratelimit-remaining-requests", "x-ratelimit-remaining")
        val tpmLimit = long("x-ratelimit-limit-tokens", "ratelimit-limit-tokens")
        val tpmRemaining = long("x-ratelimit-remaining-tokens", "ratelimit-remaining-tokens")
        val requestReset = reset("x-ratelimit-reset-requests", "ratelimit-reset-requests", "x-ratelimit-reset")
        val tokenReset = reset("x-ratelimit-reset-tokens", "ratelimit-reset-tokens")
        if (rpmLimit == null && rpmRemaining == null && tpmLimit == null && tpmRemaining == null && requestReset == null && tokenReset == null) return
        update(provider, model, credentialId) { old -> old.copy(
            requestsPerMinuteLimit = rpmLimit ?: old.requestsPerMinuteLimit,
            requestsPerMinuteRemaining = rpmRemaining ?: old.requestsPerMinuteRemaining,
            tokensPerMinuteLimit = tpmLimit ?: old.tokensPerMinuteLimit,
            tokensPerMinuteRemaining = tpmRemaining ?: old.tokensPerMinuteRemaining,
            requestResetAtMs = requestReset ?: old.requestResetAtMs,
            tokenResetAtMs = tokenReset ?: old.tokenResetAtMs,
            evidence = Evidence.HEADER
        ) }
    }

    private fun update(provider: String, model: String, credentialId: String, transform: (Snapshot) -> Snapshot) {
        val k = key(provider, model, credentialId)
        records.compute(k) { _, old -> transform(old ?: Snapshot(provider.lowercase(), model, credentialId)) }
        persist()
    }

    private fun persist() = runCatching {
        val array = org.json.JSONArray()
        records.values.take(512).forEach { s ->
            array.put(JSONObject().apply {
                put("provider", s.provider); put("model", s.model); put("credentialId", s.credentialId)
                putNullable("rpmLimit", s.requestsPerMinuteLimit); putNullable("rpmRemaining", s.requestsPerMinuteRemaining)
                putNullable("rpdLimit", s.requestsPerDayLimit); putNullable("rpdRemaining", s.requestsPerDayRemaining)
                putNullable("tpmLimit", s.tokensPerMinuteLimit); putNullable("tpmRemaining", s.tokensPerMinuteRemaining)
                putNullable("tpdLimit", s.tokensPerDayLimit); putNullable("tpdRemaining", s.tokensPerDayRemaining)
                putNullable("requestReset", s.requestResetAtMs); putNullable("tokenReset", s.tokenResetAtMs)
                putNullable("cooldown", s.cooldownUntilMs); putNullable("success", s.lastSuccessAtMs)
                putNullable("rateLimit", s.lastRateLimitAtMs); put("evidence", s.evidence.name)
            })
        }
        store.write(array.toString())
    }

    private fun JSONObject.putNullable(key: String, value: Long?) { put(key, value ?: JSONObject.NULL) }

    private fun restore(json: String) = runCatching {
        val array = org.json.JSONArray(json)
        for (i in 0 until minOf(array.length(), 512)) {
            val o = array.optJSONObject(i) ?: continue
            fun value(key: String) = if (o.isNull(key)) null else o.optLong(key)
            val s = Snapshot(o.optString("provider"), o.optString("model"), o.optString("credentialId"),
                value("rpmLimit"), value("rpmRemaining"), value("rpdLimit"), value("rpdRemaining"),
                value("tpmLimit"), value("tpmRemaining"), value("tpdLimit"), value("tpdRemaining"),
                value("requestReset"), value("tokenReset"), value("cooldown"), value("success"), value("rateLimit"),
                runCatching { Evidence.valueOf(o.optString("evidence")) }.getOrDefault(Evidence.UNKNOWN))
            records[key(s.provider, s.model, s.credentialId)] = s
        }
    }
}
