package com.tombo.billyassistant.companion.sync

/** Puts a message sent in numbered parts back together, by id; unfinished ones are forgotten after a minute. */
class Parts(private val forgetMs: Long = 60_000L, private val clock: () -> Long = System::currentTimeMillis) {
    private class Entry(val of: Int, val at: Long) { val got = arrayOfNulls<String>(of) }
    private val entries = HashMap<Int, Entry>()

    /** The whole text once every part of [id] is in, else null. */
    @Synchronized
    fun add(id: Int, part: Int, of: Int, text: String): String? {
        val now = clock()
        entries.entries.removeIf { now - it.value.at > forgetMs }
        val count = of.coerceIn(1, 255)
        var e = entries.getOrPut(id) { Entry(count, now) }
        if (e.of != count) { e = Entry(count, now); entries[id] = e }
        if (part !in 0 until e.of) return null
        e.got[part] = text
        if (e.got.any { it == null }) return null
        entries.remove(id)
        return e.got.joinToString("")
    }
}
