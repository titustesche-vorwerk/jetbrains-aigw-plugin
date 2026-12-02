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

/**
 * Deletes chat snapshot refs older than `$1` days. Snapshots are kept per conversation
 * (`refs/aigw/chat/<session id>/…`), so earlier conversations still show their diffs when they're opened again.
 */
internal const val PRUNE_SCRIPT = """cd "${'$'}(git rev-parse --show-toplevel)" || exit 0
cutoff=${'$'}(( ${'$'}(date +%s) - ${'$'}1 * 86400 ))
git for-each-ref --format='%(committerdate:unix) %(refname)' refs/aigw/chat | while read -r t r; do
  [ "${'$'}t" -lt "${'$'}cutoff" ] && git update-ref -d "${'$'}r"
done
exit 0
"""

/** Lists the snapshot refs of conversation `$1` (`<commit> <ref>` lines). */
internal const val LIST_SNAPSHOTS_SCRIPT = """cd "${'$'}(git rev-parse --show-toplevel)" || exit 0
git for-each-ref --format='%(objectname) %(refname)' "refs/aigw/chat/${'$'}1/"
"""

/** Each argument is `<turn>:<before>:<after>`; prints `@@ <turn> <before>`, the after commit, then the `--name-status` diff. */
internal const val TURN_DIFFS_SCRIPT = """cd "${'$'}(git rev-parse --show-toplevel)" || exit 0
for p in "${'$'}@"; do
  n=${'$'}{p%%:*}; rest=${'$'}{p#*:}; b=${'$'}{rest%%:*}; a=${'$'}{rest#*:}
  echo "@@ ${'$'}n ${'$'}b"
  echo "${'$'}a"
  git -c core.quotePath=false diff --name-status --no-renames "${'$'}b" "${'$'}a" -- || true
done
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

    /** Drops snapshots older than [maxAgeDays]. */
    fun prune(maxAgeDays: Int = 30) {
        sbx.exec(sandbox, listOf("sh", "-c", PRUNE_SCRIPT, "aigw-prune", maxAgeDays.toString()), workDir)
    }

    /** The snapshots conversation [key] left, label (`base`, `t<n>-before`, `t<n>-after`) → commit. */
    fun refs(key: String): Map<String, String> {
        val r = sbx.exec(sandbox, listOf("sh", "-c", LIST_SNAPSHOTS_SCRIPT, "aigw-refs", key), workDir)
        return if (r.ok) parseSnapshotRefs(r.stdout, key) else emptyMap()
    }

    /** What each of [turns] changed, by turn number. Turns whose snapshots are gone are left out. */
    fun turnDiffs(turns: List<TurnSnapshots>): Map<Int, List<EditedFile>> {
        if (turns.isEmpty()) return emptyMap()
        val args = turns.map { "${it.turn}:${it.before}:${it.after}" }
        val r = sbx.exec(sandbox, listOf("sh", "-c", TURN_DIFFS_SCRIPT, "aigw-diffs") + args, workDir)
        return if (r.ok) parseTurnDiffs(r.stdout) else emptyMap()
    }

    /** [path] as of snapshot [commit], or null if it doesn't exist there. */
    fun read(commit: String, path: String): String? {
        val r = sbx.exec(sandbox, listOf("git", "-c", "core.quotePath=false", "show", "$commit:$path"), workDir)
        return if (r.ok) r.stdout else null
    }
}
