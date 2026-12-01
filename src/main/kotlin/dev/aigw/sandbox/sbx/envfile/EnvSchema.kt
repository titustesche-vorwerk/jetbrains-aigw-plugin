package dev.aigw.sandbox.sbx.envfile

/** Field names and value sets, taken from the Docker Sandboxes environment-files docs. */
object EnvSchema {
    val AGENTS = listOf("claude", "codex", "copilot", "cursor", "devin", "docker-agent", "droid", "kiro", "opencode", "shell")
    val PULL_POLICIES = listOf("always", "missing", "never") // default "always"
    val SKILLS = listOf("off", "readonly", "readwrite") // default: daemon
    val PROTOCOLS = listOf("tcp", "tcp4", "tcp6", "udp", "udp4", "udp6") // default tcp4 (tcp6 for IPv6 hostIP)
    val SECRET_BACKENDS = listOf("sdk", "cli") // default automatic
    val LIFECYCLE_PHASES = listOf("initialize", "postCreate", "preRemove")
    val BINDING_KINDS = listOf("apiKey", "oauth")

    data class CloudSize(val name: String, val cpus: Int, val memory: String)

    val CLOUD_SIZES = listOf(
        CloudSize("micro", 1, "2g"), CloudSize("small", 2, "4g"), CloudSize("medium", 4, "8g"),
        CloudSize("large", 8, "16g"), CloudSize("xl", 16, "32g"),
    ) // default "small"

    val LOCAL_ONLY_TOP = listOf("workspace", "additionalWorkspaces", "mounts", "ports", "registries", "mcp")
    val LOCAL_ONLY_SANDBOX_OPTIONS =
        listOf("template", "profile", "pullPolicy", "skills", "display", "fuse", "gpu", "usb", "writableEnvFiles")

    val ARG_NAME = Regex("^[A-Za-z_][A-Za-z0-9_-]*$")
    val ARG_REF = Regex("""^\$\{\{ *env\.args\.([A-Za-z_][A-Za-z0-9_-]*) *}}$""")
    val ANY_REF = Regex("""\$\{\{ *env\.(args\.[A-Za-z0-9_-]+|projectDir|fileDir) *}}""")
    val MEMORY = Regex("^[0-9]+[bkmgBKMG]?$")
    val DURATION = Regex("^([0-9]+(\\.[0-9]+)?(ns|us|µs|ms|s|m|h))+$") // Go duration, e.g. 90s, 5m, 55m
}
