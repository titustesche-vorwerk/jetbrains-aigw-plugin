package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvTemplatesTest {
    private fun noErrors(p: List<Problem>) = assertTrue(p.none { it.severity == Severity.ERROR }, p.toString())

    @Test
    fun templatesAreValid() {
        noErrors(validateFile(EnvTemplates.base(), FileRole.BASE, Target.LOCAL))
        noErrors(validateFile(EnvTemplates.ugClaudeOverlay(), FileRole.OVERLAY, Target.LOCAL))
    }

    @Test
    fun overlayMatchesFixtureContent() {
        val fixture = parseEnvYaml(EnvTemplatesTest::class.java.getResource("/fixtures/sbxenv.ug-claude.yaml")!!.readText())
        assertEquals(fixture.root, EnvTemplates.ugClaudeOverlay().root)
    }

    @Test
    fun baseHasNoName() = assertFalse(EnvTemplates.base().has("name"))

    @Test
    fun forFilePicksTemplate() {
        assertTrue(EnvTemplates.forFile("sbxenv.yaml", 0).has("agent"))
        assertEquals("ug", (EnvTemplates.forFile("x/sbxenv.ug-claude.yaml", 1).get("entrypoint") as List<*>)[0])
        assertEquals(listOf("schemaVersion"), EnvTemplates.forFile("local.sbxenv.yaml", 2).root.keys.toList())
    }

    @Test
    fun templatesAreNew() = assertFalse(EnvTemplates.base().wasLoaded(listOf("agent")))

    @Test
    fun cloudFromDropsLocalOnly() {
        val (cloud, dropped) = EnvTemplates.cloudFrom(listOf(EnvTemplates.base(), EnvTemplates.ugClaudeOverlay()))
        assertFalse(cloud.has("workspace"))
        assertFalse(cloud.has("ports"))
        assertTrue(listOf("workspace") in dropped && listOf("ports") in dropped)
        assertEquals(2, cloud.get("sandboxOptions", "cpus"))
        assertEquals("4g", cloud.get("sandboxOptions", "memory"))
        noErrors(validateFile(cloud, FileRole.BASE, Target.CLOUD))
    }

    @Test
    fun cloudKeepsDocumentedSize() {
        val local = EnvDoc.empty().also {
            it.set(listOf("sandboxOptions", "cpus"), 8)
            it.set(listOf("sandboxOptions", "memory"), "16g")
            it.set(listOf("sandboxOptions", "pullPolicy"), "never")
        }
        val (cloud, dropped) = EnvTemplates.cloudFrom(listOf(local))
        assertEquals(8, cloud.get("sandboxOptions", "cpus"))
        assertEquals(listOf(listOf("sandboxOptions", "pullPolicy")), dropped)
        assertFalse(cloud.has("sandboxOptions", "pullPolicy"))
        val (snapped, _) = EnvTemplates.cloudFrom(listOf(EnvDoc.empty().also { it.set(listOf("sandboxOptions", "cpus"), 3) }))
        assertEquals(2, snapped.get("sandboxOptions", "cpus"))
    }

    @Test
    fun kit() {
        val text = UgClaudeKit.text()
        assertTrue(text.startsWith("# syntax=docker/sandbox-kit:3"))
        assertTrue(text.contains("kind: mixin"))
        assertEquals(listOf("# syntax=docker/sandbox-kit:3"), text.lines().filter { it.trimStart().startsWith("#") })
        assertEquals("mixin", parseEnvYaml(text).get("kind"))
        assertEquals("sandbox_config/ug-claude", UgClaudeKit.targetDir("sandbox_config/sbxenv.ug-claude.yaml"))
        assertEquals("ug-claude", UgClaudeKit.targetDir("sbxenv.ug-claude.yaml"))
        assertTrue(UgClaudeKit.referencedBy(EnvTemplates.ugClaudeOverlay()))
        assertFalse(UgClaudeKit.referencedBy(EnvTemplates.base()))
    }
}
