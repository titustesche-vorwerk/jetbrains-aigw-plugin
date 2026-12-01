package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EnvMergeTest {
    private fun fixture(name: String) = EnvMergeTest::class.java.getResource("/fixtures/$name")!!.readText()
    private fun merge(vararg yaml: String) = mergeEnvDocs(yaml.map { parseEnvYaml(it) })

    @Test
    fun scalarsOverrideMapsMerge() {
        val m = merge(
            "sandboxOptions: {cpus: 4, memory: 8g}\nenv: {A: \"1\"}\n",
            "sandboxOptions: {memory: 12g}\nenv: {B: \"2\"}\n",
        )
        assertEquals(4, m.get("sandboxOptions", "cpus"))
        assertEquals("12g", m.get("sandboxOptions", "memory"))
        assertEquals("1", m.get("env", "A"))
        assertEquals("2", m.get("env", "B"))
    }

    @Test
    fun listsAppend() {
        assertEquals(listOf<Any?>("a", "b"), merge("kits: [a]", "kits: [b]").get("kits"))
    }

    @Test
    fun portsMatchBySandboxAndProtocol() {
        val m = merge(
            "ports:\n  - {sandbox: 8080, host: 3000}\n  - {sandbox: 9000, host: 9000}\n",
            "ports:\n  - {sandbox: 8080, host: 4000, protocol: TCP4}\n  - {sandbox: 8080, host: 5000, protocol: udp}\n",
        )
        val ports = m.get("ports") as List<*>
        assertEquals(3, ports.size)
        assertEquals(4000, (ports[0] as Map<*, *>)["host"])
        assertEquals(9000, (ports[1] as Map<*, *>)["host"])
        assertEquals("udp", (ports[2] as Map<*, *>)["protocol"])
    }

    @Test
    fun mcpServersAndWorkspacesMatch() {
        val m = merge(
            "mcp:\n  servers:\n    - {name: a, url: x}\nadditionalWorkspaces:\n  - {path: ./p, target: /t}\n  - {path: ./q}\n",
            "mcp:\n  servers:\n    - {name: a, url: y}\nadditionalWorkspaces:\n  - {path: ./z, target: /t}\n  - {path: ./q, readOnly: true}\n",
        )
        assertEquals(listOf<Any?>(mapOf("name" to "a", "url" to "y")), m.get("mcp", "servers"))
        assertEquals(
            listOf<Any?>(mapOf("path" to "./z", "target" to "/t"), mapOf("path" to "./q", "readOnly" to true)),
            m.get("additionalWorkspaces"),
        )
    }

    @Test
    fun kitsMergeArgsBySource() {
        val m = merge(
            "kits:\n  - ./a\n  - {source: ./k, args: {x: \"1\", y: \"1\"}}\n",
            "kits:\n  - {source: ./a, args: {z: \"1\"}}\n  - {source: ./k, args: {y: \"2\"}}\n  - ./b\n",
        )
        assertEquals(
            listOf<Any?>(
                mapOf("source" to "./a", "args" to mapOf("z" to "1")),
                mapOf("source" to "./k", "args" to mapOf("x" to "1", "y" to "2")),
                "./b",
            ),
            m.get("kits"),
        )
    }

    @Test
    fun entrypointReplaces() {
        assertEquals(listOf<Any?>("b"), merge("entrypoint: [a, x]", "entrypoint: [b]").get("entrypoint"))
        assertEquals(listOf<Any?>("a"), merge("entrypoint: [a]", "entrypoint:\nname: n").get("entrypoint"))
        assertEquals(emptyList<Any?>(), merge("cmd: [a]", "cmd: []").get("cmd"))
    }

    @Test
    fun fixturesMerge() {
        val m = merge(fixture("sbxenv.yaml"), fixture("sbxenv.ug-claude.yaml"))
        assertEquals("claude", m.get("agent"))
        assertEquals("ug", (m.get("entrypoint") as List<*>)[0])
        assertEquals(listOf<Any?>("./sandbox_config/dev-tools", "./ug-claude"), m.get("kits"))
        assertEquals(listOf(8080, 8020), (m.get("ports") as List<*>).map { (it as Map<*, *>)["sandbox"] })
    }

    @Test
    fun mergedNeedsAgent() {
        assertEquals(listOf("Choose an agent"), validateMerged(merge("name: x"), Target.LOCAL).map { it.message })
        assertEquals(emptyList<Problem>(), validateMerged(merge("agent: claude"), Target.LOCAL))
    }
}
