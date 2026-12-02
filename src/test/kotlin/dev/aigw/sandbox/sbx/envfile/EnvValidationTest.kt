package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvValidationTest {
    private fun fixture(name: String) = EnvValidationTest::class.java.getResource("/fixtures/$name")!!.readText()

    private fun check(
        yaml: String,
        role: FileRole = FileRole.OVERLAY,
        target: Target = Target.LOCAL,
        kitDirExists: (String) -> Boolean = { true },
    ): List<Problem> = validateFile(parseEnvYaml("schemaVersion: \"1\"\n$yaml"), role, target, kitDirExists)

    private fun msgs(yaml: String, role: FileRole = FileRole.OVERLAY, target: Target = Target.LOCAL) =
        check(yaml, role, target).map { it.message }

    @Test
    fun fixturesHaveNoErrors() {
        val base = validateFile(parseEnvYaml(fixture("sbxenv.yaml")), FileRole.BASE, Target.LOCAL)
        val overlay = validateFile(parseEnvYaml(fixture("sbxenv.ug-claude.yaml")), FileRole.OVERLAY, Target.LOCAL)
        assertTrue((base + overlay).none { it.severity == Severity.ERROR }, (base + overlay).toString())
    }

    @Test
    fun schemaVersionMustBeOne() {
        val p = validateFile(parseEnvYaml("schemaVersion: \"2\"\n"), FileRole.OVERLAY, Target.LOCAL)
        assertEquals(listOf("schemaVersion must be \"1\""), p.map { it.message })
        assertEquals(listOf("schemaVersion must be \"1\""), validateFile(EnvDoc.empty(), FileRole.OVERLAY, Target.LOCAL).map { it.message })
    }

    @Test
    fun baseNeedsAgent() {
        assertTrue("Choose an agent" in msgs("workspace: {path: ., clone: true}", FileRole.BASE))
        assertTrue("Choose an agent" in msgs("agent: \" \"", FileRole.BASE))
        assertFalse("Choose an agent" in msgs("agent: claude", FileRole.BASE))
        assertFalse("Choose an agent" in msgs("", FileRole.OVERLAY))
    }

    @Test
    fun workspaceWarnings() {
        val none = check("agent: claude", FileRole.BASE).single { it.message.startsWith("No workspace") }
        assertEquals(Severity.WARNING, none.severity)
        assertTrue(msgs("agent: claude\nworkspace: {path: ., clone: false}", FileRole.BASE)
            .contains("Pull, Push and Diff need clone mode (workspace.clone: true)"))
        assertTrue(msgs("agent: claude\nworkspace: .", FileRole.BASE).contains("Pull, Push and Diff need clone mode (workspace.clone: true)"))
        assertTrue(msgs("agent: claude\nworkspace: {path: ., clone: true}", FileRole.BASE).isEmpty())
        assertFalse(msgs("agent: claude", FileRole.BASE, Target.CLOUD).any { it.startsWith("No workspace") })
    }

    @Test
    fun cloudRejectsLocalOnly() {
        val p = check("workspace: .\nports:\n  - sandbox: 80\nsandboxOptions:\n  cpus: 2\n  pullPolicy: never\n", target = Target.CLOUD)
        assertEquals(
            listOf(listOf("workspace"), listOf("ports"), listOf("sandboxOptions", "pullPolicy")),
            p.filter { it.message == "Not supported in cloud environments" }.map { it.path },
        )
    }

    @Test
    fun argRules() {
        assertTrue("Argument names start with a letter or _ and contain letters, digits, _ or -" in msgs("args:\n  1bad:\n    default: x"))
        assertTrue("Set either a default value or required" in msgs("args:\n  a:\n    description: d"))
        assertTrue("Set either a default value or required" in msgs("args:\n  a:\n    default: x\n    required: true"))
        assertFalse("Set either a default value or required" in msgs("args:\n  a:\n    required: true"))
        assertTrue("Use allowed values or a pattern, not both" in msgs("args:\n  a:\n    default: x\n    enum: [x]\n    pattern: x"))
        assertTrue("References can't be used inside args" in msgs("args:\n  a:\n    default: \"\${{ env.projectDir }}\""))
    }

    @Test
    fun portRules() {
        assertTrue("Sandbox port is required" in msgs("ports:\n  - host: 80"))
        assertTrue("Port must be 1-65535" in msgs("ports:\n  - sandbox: 70000"))
        assertTrue("Port must be 1-65535" in msgs("ports:\n  - sandbox: 80\n    host: 0"))
        assertTrue("Unknown protocol" in msgs("ports:\n  - sandbox: 80\n    protocol: sctp"))
        assertTrue(msgs("ports:\n  - sandbox: \${{ env.args.p }}\n    host: 80\n    protocol: UDP").isEmpty())
    }

    @Test
    fun sandboxOptionRules() {
        assertTrue("CPUs must be 0 or more" in msgs("sandboxOptions:\n  cpus: -1"))
        assertTrue(msgs("sandboxOptions:\n  cpus: \${{ env.args.cpus }}\n  memory: 512m").isEmpty())
        assertTrue("Use a size like 8g or 512m" in msgs("sandboxOptions:\n  memory: lots"))
        assertTrue("Unknown value" in msgs("sandboxOptions:\n  pullPolicy: sometimes"))
        assertTrue("Unknown value" in msgs("sandboxOptions:\n  skills: all"))
    }

    @Test
    fun lifecycleRules() {
        assertTrue("Command is required" in msgs("lifecycle:\n  postCreate:\n    - timeout: 5m"))
        assertTrue("Use a duration like 90s or 5m" in msgs("lifecycle:\n  postCreate:\n    - command: x\n      timeout: soon"))
        assertTrue(msgs("lifecycle:\n  postCreate:\n    - command: x\n      timeout: 1h30m").isEmpty())
    }

    @Test
    fun secretRules() {
        assertTrue("Set exactly one of value, ref or command" in msgs("secrets:\n  a:\n    ref: r\n    command: c"))
        assertTrue("Set exactly one of value, ref or command" in msgs("secrets:\n  a:\n    refresh: 5m"))
        val literal = check("secrets:\n  a:\n    value: v").single()
        assertEquals("A literal value is visible to anyone with read access to the file", literal.message)
        assertEquals(Severity.WARNING, literal.severity)
        assertTrue("Cloud secrets need snapshot: true" in msgs("secrets:\n  a:\n    ref: r", target = Target.CLOUD))
        assertFalse("Cloud secrets need snapshot: true" in msgs("secrets:\n  a:\n    ref: r\n    snapshot: true", target = Target.CLOUD))
        assertTrue("A snapshot can't set refresh or noVerify" in msgs("secrets:\n  a:\n    ref: r\n    snapshot: true\n    refresh: 5m"))
        assertTrue("A snapshot can't set refresh or noVerify" in msgs("secrets:\n  a:\n    ref: r\n    snapshot: true\n    noVerify: true"))
    }

    @Test
    fun registryCredentialsFollowSecretRules() {
        val y = "registries:\n  registry.example.com:\n    secret:\n      ref: r\n      command: c\n    username:\n      value: u"
        val p = check(y)
        assertTrue(p.any { it.path == listOf("registries", "registry.example.com", "secret") && it.message == "Set exactly one of value, ref or command" })
        assertTrue(p.any { it.path == listOf("registries", "registry.example.com", "username", "value") && it.severity == Severity.WARNING })
    }

    @Test
    fun mcpRules() {
        assertTrue("Set exactly one of url or command" in msgs("mcp:\n  servers:\n    - name: a"))
        assertTrue("Set exactly one of url or command" in msgs("mcp:\n  servers:\n    - name: a\n      url: u\n      command: c"))
        assertTrue("Name is required" in msgs("mcp:\n  servers:\n    - url: u"))
    }

    @Test
    fun additionalWorkspaceTargetMustBeAbsolute() {
        assertTrue("Target must be an absolute path" in msgs("additionalWorkspaces:\n  - path: ../x\n    target: rel"))
        assertTrue(msgs("additionalWorkspaces:\n  - path: ../x\n    target: /abs").isEmpty())
    }

    @Test
    fun missingKitFolderWarns() {
        val p = check("kits:\n  - ./a\n  - source: ../b\n  - docker.io/kit\n", kitDirExists = { false })
        assertEquals(listOf("kits" to "0", "kits" to "1"), p.map { it.path[0] to it.path[1] })
        assertTrue(p.all { it.message == "Kit folder not found" && it.severity == Severity.WARNING })
        assertTrue(check("kits:\n  - ./a").isEmpty())
    }
}
