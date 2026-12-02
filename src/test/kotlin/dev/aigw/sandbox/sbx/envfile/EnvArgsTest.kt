package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class EnvArgsTest {
    private fun fixture(name: String) = EnvArgsTest::class.java.getResource("/fixtures/$name")!!.readText()

    @Test
    fun requiredArgsFromFixtures() {
        val docs = listOf(fixture("sbxenv.yaml"), fixture("sbxenv.ug-claude.yaml")).map { parseEnvYaml(it) }
        assertEquals(listOf("ugWorkspace"), requiredArgs(docs).map { it.name })
    }

    @Test
    fun argSpecsReadAllFields() {
        val spec = argSpecs(parseEnvYaml("args:\n  a:\n    default: x\n    description: d\n    enum: [x, y]\n")).single()
        assertEquals(ArgSpec("a", false, "x", "d", listOf("x", "y"), null), spec)
    }

    @Test
    fun parseEnvArgsSplitsAtFirstEquals() {
        assertEquals(mapOf("a" to "b=c", "d" to "e"), parseEnvArgs(listOf("a=b=c", "", "  ", "d=e", "noequals")))
    }

    @Test
    fun withEnvArgsReplacesAndAppends() {
        assertEquals(listOf("b=3", "c=4"), withEnvArgs(listOf("a=1", "b=2"), mapOf("b" to "3", "c" to "4", "a" to "")))
    }

    @Test
    fun argValueProblem() {
        val ws = argSpecs(parseEnvYaml(fixture("sbxenv.ug-claude.yaml"))).single()
        assertEquals("Required", argValueProblem(ws, ""))
        assertEquals("Doesn't match ^https://[A-Za-z0-9.-]+(/.*)?$", argValueProblem(ws, "http://x"))
        assertNull(argValueProblem(ws, "https://example.cloud.databricks.com"))
        val channel = ArgSpec("c", false, null, null, listOf("stable", "beta"), null)
        assertEquals("Pick one of: stable, beta", argValueProblem(channel, "x"))
        assertNull(argValueProblem(channel, ""))
    }

    @Test
    fun prefill() {
        assertEquals("https://example.cloud.databricks.com", prefilledArgValue("ugWorkspace", "n", "example.cloud.databricks.com/"))
        assertEquals("n", prefilledArgValue("sandbox", "n", null))
        assertNull(prefilledArgValue("other", "n", "h"))
        assertNull(prefilledArgValue("ugWorkspace", "n", " "))
    }
}
