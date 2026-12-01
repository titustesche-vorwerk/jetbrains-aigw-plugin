package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class EnvDetectionTest {
    @TempDir lateinit var root: Path

    private fun write(rel: String, text: String = "schemaVersion: \"1\"\nagent: claude\n") {
        val p = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    @Test
    fun detectsRootAndSubdirs() {
        write("sbxenv.yaml")
        write("sandbox_config/sbxenv.ug-claude.yaml")
        write("cloud.sbxenv.yaml")
        write(".hidden/sbxenv.yaml")
        write("a/b/sbxenv.yaml")
        write("sandbox_config/ug-claude/ug-claude.yaml")
        write("broken.sbxenv.yaml", "a: [")
        write("other.sbxenv.yaml", "agent: claude\n")
        assertEquals(listOf("sbxenv.yaml", "cloud.sbxenv.yaml", "sandbox_config/sbxenv.ug-claude.yaml"), detectEnvFiles(root))
    }

    @Test
    fun namePatterns() {
        for (n in listOf("sbxenv.yaml", "local.sbxenv.yaml", "sbxenv.ug-claude.yaml")) assertTrue(isEnvFileName(n), n)
        for (n in listOf("sbxenv.yml", "ug-claude.yaml", ".sbxenv.yaml")) assertFalse(isEnvFileName(n), n)
        assertTrue(isCloudEnvFileName("cloud.sbxenv.yaml"))
        assertFalse(isCloudEnvFileName("sbxenv.yaml"))
    }

    @Test
    fun offerImport() {
        val two = listOf("sbxenv.yaml", "x/sbxenv.y.yaml")
        assertFalse(shouldOfferImport(emptyList(), false, listOf("sbxenv.yaml")))
        assertFalse(shouldOfferImport(emptyList(), true, two))
        assertFalse(shouldOfferImport(listOf("a.yaml"), false, two))
        assertFalse(shouldOfferImport(emptyList(), false, emptyList()))
        assertTrue(shouldOfferImport(listOf(" "), false, two))
    }

    @Test
    fun splitsImport() {
        assertEquals(
            listOf("sbxenv.yaml", "x/sbxenv.y.yaml") to listOf("cloud.sbxenv.yaml"),
            splitImport(listOf("sbxenv.yaml", "cloud.sbxenv.yaml", "x/sbxenv.y.yaml")),
        )
    }
}
