package com.herald.sdk.internal

import org.json.JSONObject
import java.io.File

/** A queued event plus the identity it was recorded under (not part of the wire event). */
internal data class QueuedEvent(val userId: String?, val userToken: String?, val event: JSONObject)

/**
 * Disk-backed FIFO of events, one JSON object per line (as on iOS). Survives process death; the oldest events are
 * dropped past [cap] and counted in [dropped] until a batch carrying that count is accepted. Appends are O(1); removals
 * and overflow rewrite the file atomically. A `{"dropped":n}` line sets the count (the last one wins); a torn last line
 * (crash mid-append) is skipped on load and the file is rewritten clean.
 */
internal class EventQueue(private val file: File, private val cap: Int = 1000) {
    private val entries = ArrayDeque<QueuedEvent>()
    var dropped: Int = 0
        private set

    val size: Int get() = entries.size

    init {
        load()
    }

    /** Counts an event dropped before it was queued (reported in [dropped] like an overflow). */
    fun countDropped() {
        dropped++
        append(JSONObject().put("dropped", dropped))
    }

    fun add(entry: QueuedEvent) {
        entries.addLast(entry)
        if (entries.size <= cap) return append(line(entry))
        while (entries.size > cap) {
            entries.removeFirst()
            dropped++
        }
        persist()
    }

    /** Oldest run of events recorded under one user, at most [max], skipping the users in [held]. */
    fun peekBatch(max: Int, held: Set<String> = emptySet()): List<QueuedEvent> {
        val sendable = entries.asSequence().filter { it.userId == null || it.userId !in held }
        val first = sendable.firstOrNull() ?: return emptyList()
        return sendable.takeWhile { it.userId == first.userId }.take(max).toList()
    }

    /**
     * Removes [batch] (events from [peekBatch]) and subtracts the dropped count the batch reported. Matched by event
     * object, so an entry [assignToken] replaced while the batch was in flight is still removed.
     */
    fun remove(batch: List<QueuedEvent>, reportedDropped: Int) {
        entries.removeAll { e -> batch.any { it.event === e.event } }
        dropped = (dropped - reportedDropped).coerceAtLeast(0)
        persist()
    }

    /** Gives [userId]'s queued events that have no token the one set later. */
    fun assignToken(userId: String, token: String) {
        var changed = false
        entries.replaceAll { e ->
            if (e.userId == userId && e.userToken == null) e.copy(userToken = token).also { changed = true } else e
        }
        if (changed) persist()
    }

    /** Drops events stamped before [cutoffMs] (Herald would reject them), counting them in [dropped]. */
    fun dropOlderThan(cutoffMs: Long): Int {
        val before = entries.size
        entries.removeAll { e -> parseIso(e.event.optString("timestamp"))?.let { it < cutoffMs } ?: false }
        val removed = before - entries.size
        if (removed > 0) {
            dropped += removed
            persist()
        }
        return removed
    }

    /** Removes the events [drop] matches (not counted in `dropped`). */
    fun removeWhere(drop: (QueuedEvent) -> Boolean) {
        if (entries.removeAll(drop)) persist()
    }

    fun clear() {
        entries.clear()
        dropped = 0
        file.delete()
    }

    private fun line(e: QueuedEvent): JSONObject =
        JSONObject().put("u", e.userId ?: JSONObject.NULL).put("t", e.userToken ?: JSONObject.NULL).put("e", e.event)

    private fun append(line: JSONObject) {
        try {
            file.parentFile?.mkdirs()
            file.appendText("$line\n")
        } catch (e: Exception) {
            HeraldLog.error("Could not persist event queue", e)
        }
    }

    private fun persist() {
        val text = StringBuilder().append(JSONObject().put("dropped", dropped)).append('\n')
        entries.forEach { text.append(line(it)).append('\n') }
        try {
            file.writeAtomically(text.toString())
        } catch (e: Exception) {
            HeraldLog.error("Could not persist event queue", e)
        }
    }

    private fun load() {
        if (!file.exists()) return
        val text = try {
            file.readText()
        } catch (e: Exception) {
            return HeraldLog.error("Event queue file unreadable; starting empty", e)
        }
        var rewrite = text.isNotEmpty() && !text.endsWith('\n')
        for (raw in text.lineSequence()) {
            if (raw.isBlank()) continue
            val o = runCatching { JSONObject(raw) }.getOrNull()
            if (o == null) {
                rewrite = true
                continue
            }
            o.num("dropped")?.let { dropped = it.toInt() }
            val legacy = o.arr("entries") // the single-object file of SDKs up to 0.7.0
            if (legacy != null) {
                rewrite = true
                for (i in 0 until legacy.length()) legacy.optJSONObject(i)?.let(::addLoaded)
            } else if (!o.has("dropped")) {
                addLoaded(o)
            }
        }
        while (entries.size > cap) {
            entries.removeFirst()
            rewrite = true
        }
        if (rewrite) persist()
    }

    private fun addLoaded(o: JSONObject) {
        val event = o.obj("e") ?: return
        entries.addLast(QueuedEvent(o.str("u"), o.str("t"), event))
    }
}
