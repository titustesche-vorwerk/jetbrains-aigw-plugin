package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvSetupTest {
    private val none: (String) -> String? = { null }

    private fun fresh(): EnvSetupState =
        (buildSetupState(EnvTemplates.DEFAULT_LOCAL_FILES, emptyList(), "sb", emptyList(), none) as SetupLoad.Ok).state

    private val goodArgs = mapOf("ugWorkspace" to "https://example.cloud.databricks.com")

    @Test
    fun unconfiguredUsesDefaults() {
        assertEquals(EnvTemplates.DEFAULT_LOCAL_FILES, setupPaths(emptyList()))
        assertEquals(listOf("a"), setupPaths(listOf("", "a")))
    }

    @Test
    fun needsSetupWhenAnyMissing() {
        assertTrue(needsSetup(listOf("a", "b")) { it == "a" })
        assertFalse(needsSetup(listOf("a", "b")) { true })
    }

    @Test
    fun brokenFileIsNotReplaced() {
        val r = buildSetupState(EnvTemplates.DEFAULT_LOCAL_FILES, emptyList(), "sb", emptyList()) { if (it == "sbxenv.yaml") "a: [" else null }
        assertEquals("sbxenv.yaml", (r as SetupLoad.Unreadable).path)
    }

    @Test
    fun missingFilesGetTemplates() {
        val s = fresh()
        assertEquals(2, s.local.size)
        assertTrue(s.local[1].doc.has("entrypoint"))
        assertFalse(s.local[1].existed)
        assertEquals(listOf("cloud.sbxenv.yaml"), s.cloud.map { it.path })
        assertFalse(s.cloud[0].existed)
    }

    @Test
    fun unchangedFilesAreNotWritten() {
        val s = fresh()
        val t = s.local[0]
        s.local[0] = EnvFileTab(t.path, t.doc, true, dumpEnvYaml(t.doc))
        val plan = planSave(s, goodArgs) { false }
        assertTrue(plan.writes.none { it.path == "sbxenv.yaml" })
        assertTrue(plan.overwrites.isEmpty())
        assertTrue(plan.writes.any { it.path == "sandbox_config/sbxenv.ug-claude.yaml" })
        assertTrue(plan.errors.isEmpty(), plan.errors.toString())
    }

    @Test
    fun overwritesListExistingChangedFiles() {
        val s = fresh()
        val t = s.local[0]
        s.local[0] = EnvFileTab(t.path, t.doc, true, "old")
        assertEquals(listOf("sbxenv.yaml"), planSave(s, goodArgs) { false }.overwrites)
    }

    @Test
    fun kitWrittenOnlyWhenMissing() {
        val s = fresh()
        val kit = "sandbox_config/ug-claude/ug-claude.yaml"
        assertTrue(planSave(s, goodArgs) { false }.writes.any { it.path == kit })
        assertTrue(planSave(s, goodArgs) { it == "sandbox_config/ug-claude" }.writes.none { it.path == kit })
        writeKits(s.local[1].doc, emptyList())
        assertTrue(planSave(s, goodArgs) { false }.writes.none { it.path == kit })
    }

    @Test
    fun requiredArgBlocks() {
        val plan = planSave(fresh(), emptyMap()) { false }
        assertTrue(plan.errors.contains(Problem(listOf("args", "ugWorkspace"), "Required")), plan.errors.toString())
    }

    @Test
    fun cloudTargetWritesOnlyCloud() {
        val s = fresh()
        s.target = Target.CLOUD
        val plan = planSave(s, emptyMap()) { false }
        assertEquals(listOf("cloud.sbxenv.yaml"), plan.writes.map { it.path })
        assertEquals(EnvTemplates.DEFAULT_LOCAL_FILES, plan.envFiles)
        assertEquals(listOf("cloud.sbxenv.yaml"), plan.cloudEnvFiles)
        assertTrue(plan.errors.none { it.severity == Severity.ERROR }, plan.errors.toString())
    }

    @Test
    fun envArgsAreMerged() {
        val plan = planSave(fresh(), goodArgs) { false }
        assertEquals(listOf("ugWorkspace=https://example.cloud.databricks.com"), plan.envArgs)
    }
}
