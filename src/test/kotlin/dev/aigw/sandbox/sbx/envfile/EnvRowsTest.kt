package dev.aigw.sandbox.sbx.envfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EnvRowsTest {
    private val full = """
schemaVersion: "1"
name: web-app
agent: claude
args:
  channel:
    default: stable
    description: Release channel
    enum:
      - stable
      - beta
  endpoint:
    required: true
    description: API endpoint
  cpus:
    default: "4"
    pattern: "[1-9][0-9]*"
kits:
  - ./plain
  - source: ./kits/tool
    args:
      version: ${'$'}{{ env.args.channel }}
  - source: ./extra
    foo: bar
additionalWorkspaces:
  - path: ./shared-components
  - path: ../shared-libs
    target: /workspace/libs
    readOnly: true
  - path: ./docs
    readOnly: false
mounts:
  /home/agent/history: ./history
env:
  RELEASE_CHANNEL: ${'$'}{{ env.args.channel }}
sandboxOptions:
  cpus: ${'$'}{{ env.args.cpus }}
secrets:
  anthropic:
    ref: op://Private/Anthropic/api-key
    refresh: 55m
  github:
    command: gh auth token
    snapshot: true
  lit:
    value: abc
    backend: cli
    noVerify: true
bindings:
  github:
    apiKey:
      domains:
        - api.github.com
    oauth:
      domains:
        - github.com
registries:
  ghcr.io:
    secret:
      command: gh auth token
    username:
      value: me
mcp:
  servers:
    - name: remote
      url: https://example.com/mcp
    - name: local
      command: npx
      args:
        - -y
        - server
ports:
  - sandbox: 8080
    host: 8081
    protocol: tcp
    hostIP: 127.0.0.1
  - sandbox: 1
    foo: bar
  - sandbox: ${'$'}{{ env.args.port }}
lifecycle:
  initialize:
    - name: Prepare workspace
      command: test -d web-app || git clone https://github.com/example/web-app
      timeout: 5m
  postCreate:
    - command: ./scripts/seed-fixtures.sh
      workdir: web-app
  preRemove:
    - command: ./scripts/archive-state.sh
foo:
  bar: 1
""".trimStart()

    @Test
    fun roundTripEveryTable() {
        val doc = parseEnvYaml(full)
        val original = deepCopy(doc.root)
        writeArgs(doc, readArgs(doc))
        writeKits(doc, readKits(doc))
        writeAdditionalWorkspaces(doc, readAdditionalWorkspaces(doc))
        writeMap(doc, listOf("mounts"), readMap(doc, listOf("mounts")))
        writeMap(doc, listOf("env"), readMap(doc, listOf("env")))
        writeSecrets(doc, readSecrets(doc))
        writeBindings(doc, readBindings(doc))
        writeRegistries(doc, readRegistries(doc))
        writeMcp(doc, readMcp(doc))
        writePorts(doc, readPorts(doc))
        for (p in EnvSchema.LIFECYCLE_PHASES) writeLifecycle(doc, p, readLifecycle(doc, p))
        assertEquals(original, doc.root)
        assertEquals(dumpEnvYaml(parseEnvYaml(full)), dumpEnvYaml(doc))
    }

    @Test
    fun portRefStaysString() {
        val doc = EnvDoc.empty()
        writePorts(doc, listOf(PortRow(sandbox = "\${{ env.args.port }}"), PortRow(sandbox = "8080", host = "")))
        val ports = doc.get("ports") as List<*>
        assertEquals("\${{ env.args.port }}", (ports[0] as Map<*, *>)["sandbox"])
        assertEquals(mapOf("sandbox" to 8080), ports[1])
    }

    @Test
    fun unknownEntryKeysSurvive() {
        val doc = parseEnvYaml("ports:\n  - sandbox: 1\n    foo: bar\n")
        writePorts(doc, readPorts(doc))
        assertEquals("bar", ((doc.get("ports") as List<*>)[0] as Map<*, *>)["foo"])
    }

    @Test
    fun kitStringVsObject() {
        val doc = EnvDoc.empty()
        writeKits(doc, listOf(KitRow("./a"), KitRow("./b", mutableListOf(KeyValueRow("version", "1")))))
        assertEquals(listOf("./a", mapOf("source" to "./b", "args" to mapOf("version" to "1"))), doc.get("kits"))
    }

    @Test
    fun emptyRowsRemoveKey() {
        val doc = parseEnvYaml("ports:\n  - sandbox: 1\nmcp:\n  servers:\n    - name: a\n      command: x\n")
        writePorts(doc, emptyList())
        writeMcp(doc, emptyList())
        assertFalse(doc.has("ports"))
        assertFalse(doc.has("mcp"))
    }

    @Test
    fun clearedOptionalFieldIsRemoved() {
        val doc = parseEnvYaml("ports:\n  - sandbox: 1\n    host: 2\n")
        val rows = readPorts(doc); rows[0].host = ""
        writePorts(doc, rows)
        assertTrue(!(doc.get("ports") as List<*>)[0].let { (it as Map<*, *>).containsKey("host") })
    }

    @Test
    fun unknownBindingAndRegistryKeysSurvive() {
        val text = """
bindings:
  github:
    note: keep
    apiKey:
      domains:
        - api.github.com
      header: X-Token
  plain:
    foo: bar
registries:
  ghcr.io:
    secret:
      command: gh auth token
      snapshot: true
    username:
      value: me
      foo: bar
""".trimStart()
        val doc = parseEnvYaml(text)
        val original = deepCopy(doc.root)
        writeBindings(doc, readBindings(doc))
        writeRegistries(doc, readRegistries(doc))
        assertEquals(original, doc.root)
        assertEquals(dumpEnvYaml(parseEnvYaml(text)), dumpEnvYaml(doc))

        val rows = readBindings(doc).filter { it.service == "github" }
        rows[0].domains = mutableListOf("example.com")
        val regs = readRegistries(doc)
        regs[0].secret = "other"
        writeBindings(doc, rows)
        writeRegistries(doc, regs)
        assertEquals("keep", doc.get("bindings", "github", "note"))
        assertEquals("X-Token", doc.get("bindings", "github", "apiKey", "header"))
        assertEquals(listOf("example.com"), doc.get("bindings", "github", "apiKey", "domains"))
        assertEquals(mapOf("command" to "other", "snapshot" to true), doc.get("registries", "ghcr.io", "secret"))
        assertEquals("bar", doc.get("registries", "ghcr.io", "username", "foo"))
    }
}
