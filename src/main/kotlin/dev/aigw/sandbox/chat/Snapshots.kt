package dev.aigw.sandbox.chat

import dev.aigw.sandbox.sbx.SbxClient

/**
 * Snapshots of the sandbox's working tree as commits, without touching its branch, index or stash: the tree is built in a
 * temporary index and kept alive by a private ref `refs/aigw/chat/<label>`. Ignored files are left out (`git add -A`).
 * `$1` = label, `$2` = optional earlier snapshot to diff against (prints `--name-status` lines after the commit id).
 */
internal const val SNAPSHOT_SCRIPT = """set -e
cd "${'$'}(git rev-parse --show-toplevel)"
gitdir=${'$'}(git rev-parse --absolute-git-dir)
idx="${'$'}gitdir/aigw-chat-index.${'$'}${'$'}"
trap 'rm -f "${'$'}idx"' EXIT
export GIT_INDEX_FILE="${'$'}idx"
export GIT_AUTHOR_NAME=aigw GIT_AUTHOR_EMAIL=aigw@localhost GIT_COMMITTER_NAME=aigw GIT_COMMITTER_EMAIL=aigw@localhost
if git rev-parse -q --verify HEAD >/dev/null; then
  git read-tree HEAD
  parent="-p HEAD"
else
  git read-tree --empty
  parent=""
fi
git add -A
tree=${'$'}(git write-tree)
commit=${'$'}(git commit-tree "${'$'}tree" ${'$'}parent -m "aigw chat snapshot")
git update-ref "refs/aigw/chat/${'$'}1" "${'$'}commit"
echo "${'$'}commit"
if [ -n "${'$'}2" ]; then
  git -c core.quotePath=false diff --name-status --no-renames "${'$'}2" "${'$'}commit" --
fi
"""

/** Deletes every chat snapshot ref (a new conversation starts clean). */
internal const val PRUNE_SCRIPT = """cd "${'$'}(git rev-parse --show-toplevel)" || exit 0
git for-each-ref --format='%(refname)' refs/aigw/chat | while read -r r; do git update-ref -d "${'$'}r"; done
"""

data class Snapshot(val commit: String, val changes: List<EditedFile>)

/** Parses [SNAPSHOT_SCRIPT] output. [before] is the snapshot the diff was taken against (null: no diff requested). */
fun parseSnapshotOutput(stdout: String, before: String?): Snapshot? {
    val lines = stdout.lines().filter { it.isNotBlank() }
    val commit = lines.firstOrNull()?.trim()?.takeIf { it.matches(Regex("[0-9a-f]{40,64}")) } ?: return null
    val changes = lines.drop(1).mapNotNull { line ->
        val tab = line.indexOf('\t').takeIf { it > 0 } ?: return@mapNotNull null
        val status = when (line[0]) {
            'A' -> FileStatus.ADDED
            'D' -> FileStatus.DELETED
            'M', 'T' -> FileStatus.MODIFIED
            else -> return@mapNotNull null
        }
        EditedFile(line.substring(tab + 1), status, before, commit)
    }
    return Snapshot(commit, changes)
}

/** Runs snapshots and reads files from them, in the sandbox's project dir. Background threads only. */
class SandboxSnapshots(private val sbx: SbxClient, private val sandbox: String, private val workDir: String) {
    /** Takes snapshot [label]; with [diffAgainst], also lists what changed since that snapshot. Null if it failed. */
    fun take(label: String, diffAgainst: String?): Snapshot? {
        val r = sbx.exec(sandbox, listOf("sh", "-c", SNAPSHOT_SCRIPT, "aigw-snapshot", label, diffAgainst.orEmpty()), workDir)
        return if (r.ok) parseSnapshotOutput(r.stdout, diffAgainst) else null
    }

    fun prune() {
        sbx.exec(sandbox, listOf("sh", "-c", PRUNE_SCRIPT), workDir)
    }

    /** [path] as of snapshot [commit], or null if it doesn't exist there. */
    fun read(commit: String, path: String): String? {
        val r = sbx.exec(sandbox, listOf("git", "-c", "core.quotePath=false", "show", "$commit:$path"), workDir)
        return if (r.ok) r.stdout else null
    }
}
