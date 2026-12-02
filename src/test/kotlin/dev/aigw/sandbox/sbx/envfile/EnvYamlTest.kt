package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvYamlTest {
    private fun fixture(name: String): String =
        EnvYamlTest::class.java.getResource("/fixtures/$name")!!.readText()

    private fun body(dump: String): List<String> = dump.removePrefix(ENV_FILE_HEADER + "\n").lines().filter { it.isNotBlank() }

    @Test
    fun roundTripsFixtures() {
        for (name in listOf("sbxenv.yaml", "sbxenv.ug-claude.yaml")) {
            val parsed = parseEnvYaml(fixture(name))
            assertEquals(parsed.root, parseEnvYaml(dumpEnvYaml(parsed)).root, name)
        }
    }

    @Test
    fun keepsUnknownKeysAndCanonicalOrder() {
        val lines = body(dumpEnvYaml(parseEnvYaml("foo: 1\nagent: claude\nschemaVersion: \"1\"\n")))
        assertEquals(listOf("schemaVersion: \"1\"", "agent: claude", "foo: 1"), lines)
    }

    @Test
    fun argRefStaysPlain() {
        val doc = EnvDoc.empty()
        doc.set(listOf("sandboxOptions", "cpus"), "\${{ env.args.cpus }}")
        assertTrue(dumpEnvYaml(doc).lines().contains("  cpus: \${{ env.args.cpus }}"), dumpEnvYaml(doc))
    }

    @Test
    fun schemaVersionStaysString() {
        val doc = EnvDoc.empty()
        doc.set(listOf("schemaVersion"), "1")
        assertEquals("1", parseEnvYaml(dumpEnvYaml(doc)).get("schemaVersion"))
    }

    @Test
    fun rejectsNonMapAndBrokenYaml() {
        assertThrows(EnvYamlException::class.java) { parseEnvYaml("- a") }
        assertThrows(EnvYamlException::class.java) { parseEnvYaml("a: [") }
    }

    @Test
    fun headerFirst() {
        assertTrue(dumpEnvYaml(EnvDoc.empty()).startsWith(ENV_FILE_HEADER + "\n"))
    }
}
