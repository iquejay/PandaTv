package app.panda.tv.shortline

/** 单条线路的持久化健康状态（失败计数 / 退避 / 状态）。 */
data class ShortLineHealth(
    val status: ShortLineStatus = ShortLineStatus.STANDBY,
    val failures: Int = 0,
    val unavailableCount: Int = 0,
    val backoffUntil: Long = 0L,
    val checkedAt: Long = 0L,
)

/**
 * 红果互备链状态机（§4.12 C / D / F）。
 *
 * - 链：`rotate([local-a, local-b, gateway, cloud], preferred)`，过滤未注册 / 未配置线路。
 * - 用户手选只改 `preferred`；自动切换只改生效线路（active），不改偏好。
 * - 线路级失败累计 3 次 → 暂不可用并退避 `min(2^(n-1) × 60s, 30min)`；退避到期自动重探，再失败退避翻倍，成功清零。
 */
class ShortLineFailover(
    private val registered: (ShortLineKey) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    initial: Map<ShortLineKey, ShortLineHealth> = emptyMap(),
    private val persist: (Map<ShortLineKey, ShortLineHealth>) -> Unit = {},
) {
    var preferred: ShortLineKey = ShortLineKey.LOCAL_A
        private set

    private val health = LinkedHashMap<ShortLineKey, ShortLineHealth>().apply {
        ShortLineKey.ALL.forEach { put(it, initial[it] ?: ShortLineHealth()) }
    }

    private fun raw(key: ShortLineKey): ShortLineHealth = health[key] ?: ShortLineHealth()

    private fun commit(key: ShortLineKey, next: ShortLineHealth) {
        health[key] = next
        runCatching { persist(health.toMap()) }
    }

    /** 面板 / 探测展示用状态：未注册或未配置为 UNCONFIGURED；退避期内的暂不可用保持 UNAVAILABLE。 */
    fun status(key: ShortLineKey): ShortLineStatus {
        if (!registered(key)) return ShortLineStatus.UNCONFIGURED
        return raw(key).status
    }

    /** 互备链：从 [preferred] 起环序轮转一周，过滤未注册 / 未配置线路。 */
    fun chain(preferred: ShortLineKey = this.preferred): List<ShortLineKey> {
        val idx = ShortLineKey.ALL.indexOf(preferred).coerceAtLeast(0)
        val rotated = ShortLineKey.ALL.drop(idx) + ShortLineKey.ALL.take(idx)
        return rotated.filter { registered(it) }
    }

    /** 当前生效线路：链内第一个 ACTIVE。 */
    fun activeKey(): ShortLineKey? = chain().firstOrNull { raw(it).status == ShortLineStatus.ACTIVE }

    /** 是否需要重新探测该线路（退避到期的暂不可用线路可重探）。 */
    fun backoffExpired(key: ShortLineKey): Boolean {
        val h = raw(key)
        return h.status == ShortLineStatus.UNAVAILABLE && clock() >= h.backoffUntil
    }

    /** 探测候选顺序：链内非 ACTIVE 的已注册线路；暂不可用且仍在退避期内的跳过。 */
    fun probeCandidates(): List<ShortLineKey> = chain().filter { key ->
        val h = raw(key)
        when (status(key)) {
            ShortLineStatus.UNCONFIGURED -> false
            ShortLineStatus.ACTIVE -> false
            ShortLineStatus.UNAVAILABLE -> clock() >= h.backoffUntil
            else -> true
        }
    }

    /** 起播顺序：生效线路优先，其余按链序；跳过未配置与退避期内的暂不可用线路。 */
    fun playOrder(): List<ShortLineKey> {
        val chain = chain()
        val active = activeKey()
        return chain.filter { key ->
            val h = raw(key)
            status(key) != ShortLineStatus.UNCONFIGURED &&
                !(h.status == ShortLineStatus.UNAVAILABLE && clock() < h.backoffUntil)
        }.sortedWith(compareByDescending<ShortLineKey> { it == active }.thenBy { chain.indexOf(it) })
    }

    private fun activate(key: ShortLineKey, now: Long) {
        val chain = chain()
        val pos = chain.indexOf(key)
        if (pos < 0) return
        // 链中位于它之前的线路若仍 ACTIVE 则让位为 STANDBY
        for (other in chain) {
            val h = raw(other)
            if (other == key) {
                commit(other, h.copy(status = ShortLineStatus.ACTIVE, failures = 0, unavailableCount = 0, backoffUntil = 0L, checkedAt = now))
            } else if (h.status == ShortLineStatus.ACTIVE) {
                commit(other, h.copy(status = ShortLineStatus.STANDBY, checkedAt = now))
            }
        }
    }

    /** 探测通过：清零失败计数并把这个线路置为 ACTIVE（链序靠前的先到先得）。 */
    fun onProbeSuccess(key: ShortLineKey, now: Long = clock()) {
        val h = raw(key)
        val currentActive = activeKey()
        val chain = chain()
        val keyPos = chain.indexOf(key)
        val activePos = currentActive?.let { chain.indexOf(it) } ?: -1
        if (currentActive == null || currentActive == key || keyPos in 0 until activePos) {
            activate(key, now)
        } else {
            commit(key, h.copy(status = ShortLineStatus.STANDBY, failures = 0, unavailableCount = 0, backoffUntil = 0L, checkedAt = now))
        }
    }

    /** 线路级失败：累计 3 次转「暂不可用」并按 2^(n-1)×60s（上限 30 分钟）写入退避；退避到期后再失败退避翻倍。 */
    fun onLineFailure(key: ShortLineKey, now: Long = clock()) {
        val h = raw(key)
        val expiring = h.status == ShortLineStatus.UNAVAILABLE && now >= h.backoffUntil
        if (expiring) {
            val level = (h.unavailableCount + 1).coerceAtLeast(1)
            commit(key, h.copy(unavailableCount = level, failures = 0, backoffUntil = now + backoffMs(level), checkedAt = now))
            return
        }
        val failures = h.failures + 1
        if (failures >= MAX_FAILURES) {
            val level = (h.unavailableCount + 1).coerceAtLeast(1)
            commit(key, h.copy(status = ShortLineStatus.UNAVAILABLE, failures = 0, unavailableCount = level, backoffUntil = now + backoffMs(level), checkedAt = now))
        } else {
            commit(key, h.copy(failures = failures, checkedAt = now))
        }
    }

    /** 取流成功（起播兜底顺延后成功）：清零该线路失败计数与退避；若它原为暂不可用则恢复为备用。 */
    fun onPlaySuccess(key: ShortLineKey, now: Long = clock()) {
        val h = raw(key)
        val status = if (h.status == ShortLineStatus.UNAVAILABLE) ShortLineStatus.STANDBY else h.status
        commit(key, h.copy(status = status, failures = 0, unavailableCount = 0, backoffUntil = 0L, checkedAt = now))
    }

    /** 用户手动选择某条红果线路为偏好（立即改写 preferred；不直接改 active，交由随后的探测/起播决定）。 */
    fun selectPreferred(key: ShortLineKey) {
        if (!registered(key)) return
        preferred = key
    }

    /** 自建线路地址变更：清空该线路的失败计数 / 退避 / 在途状态，等待重新探测。 */
    fun resetLine(key: ShortLineKey, now: Long = clock()) {
        commit(key, ShortLineHealth(status = ShortLineStatus.STANDBY, checkedAt = now))
    }

    /** 用于持久化恢复时重置 "检测中" 之类瞬态。 */
    fun snapshot(): Map<ShortLineKey, ShortLineHealth> = health.toMap()

    companion object {
        const val MAX_FAILURES = 3
        const val BASE_BACKOFF_MS = 60_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L

        fun backoffMs(level: Int): Long {
            val n = level.coerceAtLeast(1)
            val shift = (n - 1).coerceAtMost(10)
            return (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
        }
    }
}
