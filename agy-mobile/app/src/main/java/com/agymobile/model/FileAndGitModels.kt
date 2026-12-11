@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@Immutable
@Serializable
data class FileTreeEntry(
    @SerialName("name")
    val name: String,
    @SerialName("path")
    val path: String,
    @SerialName("is_dir")
    @JsonNames("isDir")
    val isDir: Boolean = false,
    @SerialName("size")
    @JsonNames("size_bytes", "sizeBytes")
    val size: Long = 0L,
    @SerialName("modified_at")
    @JsonNames("modifiedAt", "mod_time")
    val modifiedAt: String = ""
)

@Serializable
data class FileTreeResponse(
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("path")
    val path: String = "",
    @SerialName("entries")
    val entries: List<FileTreeEntry> = emptyList()
)

@Immutable
@Serializable
data class IndexedFile(
    @SerialName("path")
    val path: String = "",
    @SerialName("name")
    val name: String = "",
    @SerialName("dir")
    val dir: String = "",
    @SerialName("is_dir")
    @JsonNames("isDir")
    val isDir: Boolean = false
) {
    val effectiveName: String
        get() = name.ifBlank { path.substringAfterLast('/').ifBlank { path } }

    val effectiveDir: String
        get() = dir.ifBlank {
            if (path.contains('/')) path.substringBeforeLast('/') else ""
        }
}

@Immutable
@Serializable
data class ProjectFilesResponse(
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("path")
    val path: String = "",
    @SerialName("files")
    val files: List<IndexedFile> = emptyList(),
    @SerialName("total")
    val total: Int = files.size,
    @SerialName("truncated")
    val truncated: Boolean = false
)

@Immutable
data class ProjectFileSearchResult(
    val files: List<IndexedFile>,
    val total: Int = files.size,
    val truncated: Boolean = false,
    val isFallbackRootTree: Boolean = false
)

@Immutable
@Serializable
data class FileContentResponse(
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("path")
    val path: String = "",
    @SerialName("content")
    val content: String = "",
    @SerialName("is_binary")
    @JsonNames("isBinary")
    val isBinary: Boolean = false,
    @SerialName("truncated")
    val truncated: Boolean = false,
    @SerialName("size")
    @JsonNames("size_bytes", "sizeBytes")
    val size: Long = 0L,
    @SerialName("language")
    val language: String = "",
    @SerialName("message")
    val message: String = ""
)

@Immutable
@Serializable
data class GitStatusEntry(
    @SerialName("path")
    val path: String,
    @SerialName("status")
    val status: String = "M",
    @SerialName("staged")
    val staged: Boolean = false,
    @SerialName("additions")
    @JsonNames("added")
    val additions: Int = 0,
    @SerialName("deletions")
    @JsonNames("deleted")
    val deletions: Int = 0
)

@Immutable
@Serializable
data class GitStatusResponse(
    @SerialName("branch")
    val branch: String = "",
    @SerialName("ahead")
    val ahead: Int = 0,
    @SerialName("behind")
    val behind: Int = 0,
    @SerialName("staged")
    val staged: List<GitStatusEntry> = emptyList(),
    @SerialName("unstaged")
    val unstaged: List<GitStatusEntry> = emptyList(),
    @SerialName("untracked")
    val untracked: List<GitStatusEntry> = emptyList(),
    @SerialName("total_additions")
    @JsonNames("totalAdditions")
    val totalAdditions: Int = 0,
    @SerialName("total_deletions")
    @JsonNames("totalDeletions")
    val totalDeletions: Int = 0
) {
    val dirtyCount: Int
        get() = staged.size + unstaged.size + untracked.size
}

enum class DiffLineType {
    HEADER,
    CONTEXT,
    ADD,
    DELETE
}

@Immutable
data class DiffLine(
    val type: DiffLineType,
    val oldLineNumber: Int?,
    val newLineNumber: Int?,
    val content: String
)

@Immutable
data class DiffHunk(
    val header: String,
    val lines: List<DiffLine>
)

@Immutable
data class GitDiffFile(
    val path: String,
    val oldPath: String? = null,
    val status: String = "M",
    val additions: Int = 0,
    val deletions: Int = 0,
    val hunks: List<DiffHunk> = emptyList(),
    val rawPatch: String = ""
)

@Serializable
data class GitDiffResponse(
    @SerialName("path")
    val path: String = "",
    @SerialName("staged")
    val staged: Boolean = false,
    @SerialName("diff")
    @JsonNames("unified_diff", "unifiedDiff", "patch")
    val unifiedDiff: String = "",
    @SerialName("truncated")
    val truncated: Boolean = false
) {
    fun parsedFiles(): List<GitDiffFile> = UnifiedDiffParser.parse(unifiedDiff)
}

@Immutable
@Serializable
data class GitShowResponse(
    @SerialName("hash")
    val hash: String = "",
    @SerialName("short_hash")
    @JsonNames("shortHash")
    val shortHash: String = "",
    @SerialName("author")
    val author: String = "",
    @SerialName("email")
    val email: String = "",
    @SerialName("date")
    @JsonNames("timestamp", "committed_at")
    val date: String = "",
    @SerialName("subject")
    val subject: String = "",
    @SerialName("message")
    val message: String = "",
    @SerialName("body")
    val body: String = "",
    @SerialName("stat")
    val stat: String = "",
    @SerialName("diff")
    @JsonNames("unified_diff", "unifiedDiff", "patch")
    val diff: String = "",
    @SerialName("truncated")
    val truncated: Boolean = false
) {
    val effectiveShortHash: String
        get() = shortHash.ifBlank { hash.take(7) }

    val effectiveMessage: String
        get() = message.ifBlank { subject }

    fun parsedFiles(): List<GitDiffFile> = UnifiedDiffParser.parse(diff)
}

@Immutable
@Serializable
data class GitBranchInfo(
    @SerialName("name")
    val name: String = "",
    @SerialName("short_hash")
    @JsonNames("shortHash")
    val shortHash: String = "",
    @SerialName("upstream")
    val upstream: String = "",
    @SerialName("current")
    val current: Boolean = false
)

@Immutable
@Serializable
data class GitBranchesResponse(
    @SerialName("current")
    val current: String = "",
    @SerialName("detached")
    val detached: Boolean = false,
    @SerialName("branches")
    val branches: List<GitBranchInfo> = emptyList()
)

@Serializable
data class GitCheckoutRequest(
    @SerialName("branch")
    val branch: String,
    @SerialName("create")
    val create: Boolean = false,
    @SerialName("base_ref")
    @JsonNames("baseRef")
    val baseRef: String = "",
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String = ""
)

@Immutable
@Serializable
data class GitCheckoutResponse(
    @SerialName("branch")
    val branch: String = "",
    @SerialName("status")
    val status: GitStatusResponse? = null
)

@Serializable
data class GitPathsRequest(
    @SerialName("paths")
    val paths: List<String> = emptyList(),
    @SerialName("all")
    val all: Boolean = false,
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String = ""
)

@Immutable
@Serializable
data class GitPathsStatusResponse(
    @SerialName("status")
    val status: GitStatusResponse? = null
)

@Serializable
data class GitDiscardRequest(
    @SerialName("paths")
    val paths: List<String>,
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String = ""
)

@Immutable
@Serializable
data class GitDiscardResponse(
    @SerialName("discarded")
    val discarded: List<String> = emptyList(),
    @SerialName("status")
    val status: GitStatusResponse? = null
)

@Serializable
data class GitCommitRequest(
    @SerialName("message")
    val message: String,
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String = ""
)

@Immutable
@Serializable
data class GitCommitResponse(
    @SerialName("commit")
    val commit: GitLogEntry? = null,
    @SerialName("status")
    val status: GitStatusResponse? = null
)

@Immutable
@Serializable
data class CheckpointInfo(
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("ref")
    val ref: String = "",
    @SerialName("commit")
    val commit: String = "",
    @SerialName("base_commit")
    @JsonNames("baseCommit")
    val baseCommit: String = "",
    @SerialName("files_changed")
    @JsonNames("filesChanged")
    val filesChanged: Int = 0,
    @SerialName("additions")
    val additions: Int = 0,
    @SerialName("deletions")
    val deletions: Int = 0,
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = "",
    @SerialName("phase")
    val phase: String = ""
) {
    val effectiveShortCommit: String
        get() = commit.take(7)
}

@Immutable
@Serializable
data class CheckpointListResponse(
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("checkpoints")
    val checkpoints: List<CheckpointInfo> = emptyList()
)

@Immutable
@Serializable
data class CheckpointDiffResponse(
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("base_commit")
    @JsonNames("baseCommit")
    val baseCommit: String = "",
    @SerialName("commit")
    val commit: String = "",
    @SerialName("files_changed")
    @JsonNames("filesChanged")
    val filesChanged: Int = 0,
    @SerialName("additions")
    val additions: Int = 0,
    @SerialName("deletions")
    val deletions: Int = 0,
    @SerialName("diff")
    @JsonNames("unified_diff", "unifiedDiff", "patch")
    val diff: String = "",
    @SerialName("truncated")
    val truncated: Boolean = false
) {
    fun parsedFiles(): List<GitDiffFile> = UnifiedDiffParser.parse(diff)
}

@Immutable
@Serializable
data class CheckpointRestoreResponse(
    @SerialName("restored_turn_id")
    @JsonNames("restoredTurnId")
    val restoredTurnId: String = "",
    @SerialName("undo_turn_id")
    @JsonNames("undoTurnId")
    val undoTurnId: String = "",
    @SerialName("commit")
    val commit: String = ""
)

@Immutable
@Serializable
data class GitLogEntry(
    @SerialName("hash")
    val hash: String,
    @SerialName("short_hash")
    @JsonNames("shortHash")
    val shortHash: String = hash.take(7),
    @SerialName("author")
    val author: String = "",
    @SerialName("date")
    @JsonNames("timestamp", "committed_at")
    val date: String = "",
    @SerialName("message")
    @JsonNames("subject")
    val message: String = ""
)

@Serializable
data class GitLogResponse(
    @SerialName("entries")
    @JsonNames("commits", "log")
    val entries: List<GitLogEntry> = emptyList()
)

@Immutable
@Serializable
data class WorktreeInfo(
    @SerialName("path")
    val path: String = "",
    @SerialName("slug")
    val slug: String = "",
    @SerialName("branch")
    val branch: String = "",
    @SerialName("head")
    val head: String = "",
    @SerialName("is_main")
    @JsonNames("isMain")
    val isMain: Boolean = false,
    @SerialName("managed")
    val managed: Boolean = false,
    @SerialName("locked")
    val locked: Boolean = false,
    @SerialName("dirty")
    val dirty: Boolean = false,
    @SerialName("dirty_count")
    @JsonNames("dirtyCount")
    val dirtyCount: Int = 0
)

@Immutable
@Serializable
data class WorktreesListResponse(
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("worktrees")
    val worktrees: List<WorktreeInfo> = emptyList()
)

@Serializable
data class CreateWorktreeRequest(
    @SerialName("name")
    val name: String,
    @SerialName("branch")
    val branch: String = "",
    @SerialName("base_ref")
    @JsonNames("baseRef")
    val baseRef: String = "",
    @SerialName("create_branch")
    @JsonNames("createBranch")
    val createBranch: Boolean = true
)

@Immutable
@Serializable
data class CreateWorktreeResponse(
    @SerialName("worktree")
    val worktree: WorktreeInfo
)

/**
 * Lightweight Unified Diff parser producing file-grouped hunks and old/new line numbers
 * for the Diff tab and permission diff preview.
 */
object UnifiedDiffParser {
    private val hunkHeaderRegex = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$""")

    fun parse(unifiedDiff: String): List<GitDiffFile> {
        if (unifiedDiff.isBlank()) return emptyList()
        val rawLines = unifiedDiff.replace("\r\n", "\n").lines()
        val files = mutableListOf<GitDiffFile>()

        var currentOldPath: String? = null
        var currentNewPath: String? = null
        var currentStatus = "M"
        var currentHunks = mutableListOf<DiffHunk>()
        var currentPatchLines = mutableListOf<String>()
        var currentHunkHeader: String? = null
        var currentHunkLines = mutableListOf<DiffLine>()
        var oldLine = 0
        var newLine = 0
        var additions = 0
        var deletions = 0

        fun flushHunk() {
            val header = currentHunkHeader ?: return
            currentHunks.add(DiffHunk(header = header, lines = currentHunkLines.toList()))
            currentHunkHeader = null
            currentHunkLines = mutableListOf()
        }

        fun flushFile() {
            flushHunk()
            val resolvedPath = currentNewPath?.takeIf { it != "/dev/null" }
                ?: currentOldPath?.takeIf { it != "/dev/null" }
                ?: return
            files.add(
                GitDiffFile(
                    path = resolvedPath,
                    oldPath = currentOldPath?.takeIf { it != "/dev/null" && it != resolvedPath },
                    status = currentStatus,
                    additions = additions,
                    deletions = deletions,
                    hunks = currentHunks.toList(),
                    rawPatch = currentPatchLines.joinToString("\n")
                )
            )
            currentOldPath = null
            currentNewPath = null
            currentStatus = "M"
            currentHunks = mutableListOf()
            currentPatchLines = mutableListOf()
            additions = 0
            deletions = 0
        }

        for (line in rawLines) {
            when {
                line.startsWith("diff --git ") -> {
                    flushFile()
                    val parts = line.removePrefix("diff --git ").split(" ")
                    if (parts.size >= 2) {
                        currentOldPath = parts[0].removePrefix("a/")
                        currentNewPath = parts[1].removePrefix("b/")
                    }
                    currentPatchLines.add(line)
                }
                line.startsWith("new file mode") -> {
                    currentStatus = "A"
                    currentPatchLines.add(line)
                }
                line.startsWith("deleted file mode") -> {
                    currentStatus = "D"
                    currentPatchLines.add(line)
                }
                line.startsWith("rename from ") -> {
                    currentStatus = "R"
                    currentOldPath = line.removePrefix("rename from ").trim()
                    currentPatchLines.add(line)
                }
                line.startsWith("rename to ") -> {
                    currentStatus = "R"
                    currentNewPath = line.removePrefix("rename to ").trim()
                    currentPatchLines.add(line)
                }
                line.startsWith("--- ") -> {
                    val path = line.removePrefix("--- ").trim().removePrefix("a/")
                    if (currentOldPath == null) currentOldPath = path
                    if (path == "/dev/null") currentStatus = "A"
                    currentPatchLines.add(line)
                }
                line.startsWith("+++ ") -> {
                    val path = line.removePrefix("+++ ").trim().removePrefix("b/")
                    if (path == "/dev/null") {
                        currentStatus = "D"
                    } else {
                        currentNewPath = path
                    }
                    currentPatchLines.add(line)
                }
                line.startsWith("@@ ") -> {
                    flushHunk()
                    currentHunkHeader = line
                    currentPatchLines.add(line)
                    val match = hunkHeaderRegex.find(line)
                    if (match != null) {
                        oldLine = match.groupValues[1].toIntOrNull() ?: 1
                        newLine = match.groupValues[2].toIntOrNull() ?: 1
                    }
                    currentHunkLines.add(
                        DiffLine(
                            type = DiffLineType.HEADER,
                            oldLineNumber = null,
                            newLineNumber = null,
                            content = line
                        )
                    )
                }
                currentHunkHeader != null -> {
                    currentPatchLines.add(line)
                    when {
                        line.startsWith("+") -> {
                            additions++
                            currentHunkLines.add(
                                DiffLine(
                                    type = DiffLineType.ADD,
                                    oldLineNumber = null,
                                    newLineNumber = newLine++,
                                    content = line.drop(1)
                                )
                            )
                        }
                        line.startsWith("-") -> {
                            deletions++
                            currentHunkLines.add(
                                DiffLine(
                                    type = DiffLineType.DELETE,
                                    oldLineNumber = oldLine++,
                                    newLineNumber = null,
                                    content = line.drop(1)
                                )
                            )
                        }
                        line.startsWith("\\ No newline") -> {
                            currentHunkLines.add(
                                DiffLine(
                                    type = DiffLineType.HEADER,
                                    oldLineNumber = null,
                                    newLineNumber = null,
                                    content = line
                                )
                            )
                        }
                        else -> {
                            val text = if (line.startsWith(" ")) line.drop(1) else line
                            currentHunkLines.add(
                                DiffLine(
                                    type = DiffLineType.CONTEXT,
                                    oldLineNumber = oldLine++,
                                    newLineNumber = newLine++,
                                    content = text
                                )
                            )
                        }
                    }
                }
                else -> {
                    if (currentNewPath != null || currentOldPath != null) {
                        currentPatchLines.add(line)
                    }
                }
            }
        }
        flushFile()
        return files
    }
}
