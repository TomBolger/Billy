package com.tombo.billyassistant.companion.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchSettingsTest {
    private val schema = JSONObject("""{"title":"T","sections":[{"title":"S","items":[{"key":"a","type":"toggle","label":"A"}]}]}""")

    private fun settings(sv: String, vh: String, values: String, withSchema: Boolean = false, ok: List<String>? = null) =
        JSONObject().put("t", "settings").put("sv", sv).put("vh", vh).put("values", JSONObject(values)).apply {
            if (withSchema) put("schema", schema)
            if (ok != null) put("ok", JSONArray(ok)).put("bad", JSONArray())
        }

    @Test fun hiFromANewAppAsksForEverything() {
        val step = WatchSettings.onMessage(WatchSettings.State(), JSONObject("""{"t":"hi","sv":"1","vh":"aa"}"""), 1000)
        assertEquals("get", step.reply!!.getString("t"))
        assertEquals("", step.reply!!.getString("have"))
    }

    @Test fun hiWithNothingNewSendsNothing() {
        val st = WatchSettings.onMessage(WatchSettings.State(), settings("1", "aa", """{"a":true}""", withSchema = true), 1000).state
        val step = WatchSettings.onMessage(st, JSONObject("""{"t":"hi","sv":"1","vh":"aa"}"""), 2000)
        assertNull(step.reply)
        assertEquals(2000, step.state.heardAt)
    }

    @Test fun hiAfterAPageChangeAsksForValuesOnly() {
        val st = WatchSettings.onMessage(WatchSettings.State(), settings("1", "aa", """{"a":true}""", withSchema = true), 1000).state
        val step = WatchSettings.onMessage(st, JSONObject("""{"t":"hi","sv":"1","vh":"bb"}"""), 2000)
        assertEquals("1", step.reply!!.getString("have"))
    }

    @Test fun aChangeWaitsUntilTheAppTookIt() {
        var st = WatchSettings.onMessage(WatchSettings.State(), settings("1", "aa", """{"a":true}""", withSchema = true), 1000).state
        val changed = WatchSettings.change(st, "a", false)
        assertEquals("set", changed.reply!!.getString("t"))
        st = changed.state
        assertEquals(false, st.values.getBoolean("a"))
        // The app wasn't open; next time it starts, the change goes again.
        val hi = WatchSettings.onMessage(st, JSONObject("""{"t":"hi","sv":"1","vh":"aa"}"""), 2000)
        assertEquals("set", hi.reply!!.getString("t"))
        assertEquals(false, hi.reply!!.getJSONObject("values").getBoolean("a"))
        // The app took it: nothing pending, and its values are the truth.
        val done = WatchSettings.onMessage(hi.state, settings("1", "cc", """{"a":false}""", ok = listOf("a")), 3000)
        assertEquals(0, done.state.pending.length())
        assertNull(done.reply)
        assertNotNull(done.state.schema)
    }

    @Test fun aPendingChangeStillShowsOverAnUnrelatedReport() {
        val st = WatchSettings.change(
            WatchSettings.onMessage(WatchSettings.State(), settings("1", "aa", """{"a":true}""", withSchema = true), 1000).state, "a", false,
        ).state
        val step = WatchSettings.onMessage(st, settings("1", "dd", """{"a":true}"""), 2000)
        assertEquals(false, step.state.values.getBoolean("a"))
        assertEquals("set", step.reply!!.getString("t"))
    }

    @Test fun aNewSchemaVersionWithoutTheSchemaIsAskedFor() {
        val st = WatchSettings.onMessage(WatchSettings.State(), settings("1", "aa", """{"a":true}""", withSchema = true), 1000).state
        val step = WatchSettings.onMessage(st, settings("2", "aa", """{"a":true}"""), 100_000)
        assertEquals("get", step.reply!!.getString("t"))
        assertEquals("", step.reply!!.getString("have"))
        // ...but not again right away.
        val again = WatchSettings.onMessage(step.state, settings("2", "aa", """{"a":true}"""), 101_000)
        assertNull(again.reply)
    }

    @Test fun partsComeBackTogether() {
        val p2 = Parts(clock = { 0L })
        assertNull(p2.add(3, 1, 2, "b"))
        assertEquals("ab", p2.add(3, 0, 2, "a"))
        assertTrue(Parts(clock = { 0L }).add(1, 0, 1, "{}") == "{}")
    }
}
