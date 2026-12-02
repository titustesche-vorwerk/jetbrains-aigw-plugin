package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvDocTest {
    @Test
    fun setCreatesParentsAndRemoveCleansUp() {
        val doc = EnvDoc.empty()
        doc.set(listOf("sandboxOptions", "cpus"), 4)
        assertEquals(4, doc.get("sandboxOptions", "cpus"))
        doc.remove(listOf("sandboxOptions", "cpus"))
        assertFalse(doc.has("sandboxOptions"))
    }

    @Test
    fun setOrOmitOmitsDefaultOnlyForNewPaths() {
        val path = listOf("sandboxOptions", "pullPolicy")
        val fresh = EnvDoc.empty()
        fresh.setOrOmit(path, "always", "always")
        assertFalse(fresh.has("sandboxOptions", "pullPolicy"))

        val loaded = EnvDoc.loaded(mapOf("sandboxOptions" to mapOf("pullPolicy" to "always")))
        assertTrue(loaded.wasLoaded(path))
        loaded.setOrOmit(path, "always", "always")
        assertEquals("always", loaded.get("sandboxOptions", "pullPolicy"))
    }

    @Test
    fun copyIsDeep() {
        val doc = EnvDoc.loaded(mapOf("env" to mapOf("A" to "1"), "kits" to listOf("x")))
        val copy = doc.copy()
        copy.set(listOf("env", "A"), "2")
        @Suppress("UNCHECKED_CAST")
        (copy.get("kits") as MutableList<Any?>).add("y")
        assertEquals("1", doc.get("env", "A"))
        assertEquals(listOf<Any?>("x"), doc.get("kits"))
        assertTrue(copy.wasLoaded(listOf("env", "A")))
    }
}
