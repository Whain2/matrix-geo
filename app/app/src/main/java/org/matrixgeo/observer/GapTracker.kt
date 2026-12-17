package org.matrixgeo.observer

/**
 * Учёт событий, о которых сообщил push, но которые не пришли синхронизацией. По
 * ним наблюдатель понимает, что точки потерялись, и просит отправителя повторить
 * трек. Время передаётся параметром, поэтому логика проверяется юнит-тестами.
 *
 * Методы вызываются из разных корутин, все они под монитором объекта.
 */
internal class GapTracker(private val seenMax: Int = SEEN_MAX) {
    data class Request(val since: Long, val missing: Int)

    private class Pushed(val latestTsBefore: Long, val pushedAt: Long)

    // Последние seenMax id пришедших событий. Push приходит не позже чем через
    // минуты после события, и старые id для сверки не нужны.
    private val seen = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > seenMax
    }
    private val expected = HashMap<String, Pushed>()
    private var pendingSince: Long? = null
    private var pendingCount = 0

    @Synchronized
    fun markSeen(eventId: String) {
        seen[eventId] = Unit
    }

    /**
     * Push о событии. latestTs - время самой новой точки на момент push: трек
     * будет запрошен начиная с него. false, если событие уже пришло.
     */
    @Synchronized
    fun onPushed(eventId: String, latestTs: Long, now: Long): Boolean {
        if (eventId in seen) return false
        expected[eventId] = Pushed(latestTs, now)
        return true
    }

    /**
     * Снимает ожидания, push которых пришёл не позже dueBefore. Не пришедшие среди
     * них события копятся в запрос трека. true, если запрашивать есть что.
     */
    @Synchronized
    fun collectMissing(dueBefore: Long): Boolean {
        val due = expected.filterValues { it.pushedAt <= dueBefore }
        expected.keys.removeAll(due.keys)
        val missing = due.filterKeys { it !in seen }
        if (missing.isEmpty()) return false
        val since = missing.values.minOf { it.latestTsBefore }
        pendingSince = minOf(pendingSince ?: since, since)
        pendingCount += missing.size
        return true
    }

    /** Накопленный запрос трека или null; накопленное сбрасывается. */
    @Synchronized
    fun takeRequest(): Request? {
        val since = pendingSince ?: return null
        val request = Request(since, pendingCount)
        pendingSince = null
        pendingCount = 0
        return request
    }

    private companion object {
        const val SEEN_MAX = 2_000
    }
}
