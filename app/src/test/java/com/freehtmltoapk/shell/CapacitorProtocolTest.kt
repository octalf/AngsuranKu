package com.freehtmltoapk.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapacitorProtocolTest {
    private class MemStore : CapacitorProtocol.KeyValueStore {
        val m = linkedMapOf<String, String>()
        override fun get(key: String) = m[key]
        override fun set(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
        override fun keys(): Collection<String> = m.keys
        override fun clear() = m.clear()
    }

    @Test fun routingTable() {
        assertEquals(CapacitorProtocol.Route.NATIVE, CapacitorProtocol.routeOf("Preferences", "get"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("Haptics", "impact"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("App", "addListener"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("Preferences", "removeAllListeners"))
        assertNull("unknown method", CapacitorProtocol.routeOf("Haptics", "explode"))
        assertNull("unknown plugin", CapacitorProtocol.routeOf("GoogleMap", "create"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("Motion", "addListener"))
        assertNull("Motion has events only", CapacitorProtocol.routeOf("Motion", "getStatus"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("Filesystem", "readFile"))
        assertEquals(CapacitorProtocol.Route.JS, CapacitorProtocol.routeOf("BarcodeScanner", "scan"))
        assertNull("listeners need a known plugin", CapacitorProtocol.routeOf("Nope", "addListener"))
    }

    @Test fun unimplementedEnvelope() {
        assertEquals(
            """{"callbackId":"7","pluginId":"Foo","methodName":"bar","success":false,"error":{"message":"\"Foo.bar()\" is not implemented on android","code":"UNIMPLEMENTED"}}""",
            CapacitorProtocol.unimplemented("7", "Foo", "bar")
        )
    }

    @Test fun successAndErrorEnvelopes() {
        assertEquals("""{"callbackId":"1","pluginId":"P","methodName":"m","success":true,"data":{}}""", CapacitorProtocol.success("1", "P", "m"))
        assertEquals("""{"callbackId":"1","pluginId":"P","methodName":"m","success":true,"data":{"a":1}}""", CapacitorProtocol.success("1", "P", "m", """{"a":1}"""))
        assertEquals("""{"callbackId":"1","pluginId":"P","methodName":"m","success":false,"error":{"message":"x"}}""", CapacitorProtocol.error("1", "P", "m", "x"))
    }

    @Test fun quoteEscapes() {
        assertEquals("\"a\\\"b\\\\c\\nd\\u0001\\u2028\"", CapacitorProtocol.quote("a\"b\\c\nd\u0001\u2028"))
    }

    @Test fun headersListEveryMethodWithListenerMethods() {
        val h = CapacitorProtocol.headersJson()
        assertTrue(h.startsWith("[") && h.endsWith("]"))
        assertTrue(h.contains("""{"name":"Haptics","methods":[{"name":"impact","rtype":"promise"}"""))
        assertTrue(h.contains("""{"name":"addListener","rtype":"callback"}"""))
        assertTrue(h.contains("""{"name":"watchPosition","rtype":"callback"}"""))
        for ((p, ms) in CapacitorProtocol.NATIVE + CapacitorProtocol.JS) for (m in ms) assertTrue("$p.$m", h.contains("\"name\":\"$m\""))
        assertEquals("balanced braces", h.count { it == '{' }, h.count { it == '}' })
    }

    @Test fun everyJsMethodHasAHandlerInTheScript() {
        val handlers = Regex("""H\['(\w+)\.(\w+)'\]""").findAll(CapacitorShim.SCRIPT).map { it.groupValues[1] to it.groupValues[2] }.toSet()
        for ((p, ms) in CapacitorProtocol.JS) for (m in ms) assertTrue("missing handler H['$p.$m']", (p to m) in handlers)
        for ((p, m) in handlers) assertTrue("handler H['$p.$m'] not in the routing table (calls would be UNIMPLEMENTED)", CapacitorProtocol.JS[p]?.contains(m) == true)
    }

    @Test fun scriptIsSafeToEmbed() {
        assertFalse("raw Kotlin string: no template dollar", CapacitorShim.SCRIPT.contains('$'))
        assertFalse(CapacitorShim.SCRIPT.contains("</script", ignoreCase = true))
        assertTrue(CapacitorShim.SCRIPT.contains("window.__fhtaCap"))  // idempotent
    }

    @Test fun preferencesRoundTrip() {
        val s = MemStore()
        assertEquals("""{"value":null}""", CapacitorProtocol.preferences(s, "get", "k", null))
        assertEquals("{}", CapacitorProtocol.preferences(s, "set", "k", "v\"1"))
        assertEquals("""{"value":"v\"1"}""", CapacitorProtocol.preferences(s, "get", "k", null))
        CapacitorProtocol.preferences(s, "set", "a", "")
        assertEquals("""{"keys":["a","k"]}""", CapacitorProtocol.preferences(s, "keys", null, null))
        CapacitorProtocol.preferences(s, "remove", "k", null)
        assertEquals("""{"value":null}""", CapacitorProtocol.preferences(s, "get", "k", null))
        CapacitorProtocol.preferences(s, "clear", null, null)
        assertEquals("""{"keys":[]}""", CapacitorProtocol.preferences(s, "keys", null, null))
    }

    @Test fun preferencesValidation() {
        val s = MemStore()
        for (bad in listOf(Triple("get", null, null), Triple("set", "", "x"), Triple("set", "k", null), Triple("remove", null, null)))
            try { CapacitorProtocol.preferences(s, bad.first, bad.second, bad.third); throw AssertionError("expected failure for $bad") }
            catch (e: IllegalArgumentException) { assertTrue(e.message!!.isNotBlank()) }
        try { CapacitorProtocol.preferences(s, "set", "k", "x".repeat(CapacitorProtocol.MAX_VALUE + 1)); throw AssertionError("too large") }
        catch (e: IllegalArgumentException) { }
    }

    @Test fun groupNames() {
        assertTrue(CapacitorProtocol.validGroup("CapacitorStorage"))
        assertTrue(CapacitorProtocol.validGroup("my-app_1.v2"))
        assertFalse(CapacitorProtocol.validGroup(""))
        assertFalse(CapacitorProtocol.validGroup("../x"))
        assertFalse(CapacitorProtocol.validGroup(null))
    }
}
