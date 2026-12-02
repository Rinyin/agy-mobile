package com.agymobile

import android.net.Uri
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.ui.components.FileLinkResolution
import com.agymobile.ui.components.FileLinkResolver
import com.agymobile.ui.components.extractMarkdownLinkDestination
import com.agymobile.ui.components.findClosingLinkParen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FileLinkResolverTest {

    private val winProjects = listOf(
        ProjectSummary(
            id = "agy",
            name = "AgyShort",
            path = "C:\\Users\\Rinyi\\Documents\\agy"
        ),
        ProjectSummary(
            id = "agy-mobile",
            name = "AgyMobile",
            path = "C:\\Users\\Rinyi\\Documents\\agy-mobile"
        ),
        ProjectSummary(
            id = "agy-mobile-sub",
            name = "AgyMobileApp",
            path = "C:\\Users\\Rinyi\\Documents\\agy-mobile\\agy-mobile\\"
        ),
        ProjectSummary(
            id = "space-proj",
            name = "My Space Repo",
            path = "C:\\Users\\Rinyi\\Documents\\My Repo"
        ),
        ProjectSummary(
            id = "cpp-proj",
            name = "C++ Repo",
            path = "C:\\Users\\Rinyi\\Documents\\c++ proj"
        )
    )

    private val unixProjects = listOf(
        ProjectSummary(
            id = "repo",
            name = "MainRepo",
            path = "/home/user/repo"
        ),
        ProjectSummary(
            id = "repo-sub",
            name = "SubRepo",
            path = "/home/user/repo/sub"
        )
    )

    // -------------------------------------------------------------------------
    // 1. Windows file:// URIs (drive casing, slashes, URL encoding, Chinese, +)
    // -------------------------------------------------------------------------

    @Test
    fun `Windows file URI with triple slash, double slash, localhost, backslashes and case-insensitive drive resolves cleanly`() {
        val cases = listOf(
            "file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md",
            "file:///c:/users/rinyi/documents/agy-mobile/AGENTS.md",
            "file:///c%3A/Users/Rinyi/Documents/agy-mobile/AGENTS.md",
            "file://C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md",
            "file:/C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md",
            "file://localhost/C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md",
            "file:///C:\\Users\\Rinyi\\Documents\\agy-mobile\\AGENTS.md",
            "file:///\\\\?\\C:\\Users\\Rinyi\\Documents\\agy-mobile\\AGENTS.md"
        )
        for (uri in cases) {
            val res = FileLinkResolver.resolve(uri, winProjects)
            assertTrue("Expected ProjectFile for $uri, got $res", res is FileLinkResolution.ProjectFile)
            val pf = res as FileLinkResolution.ProjectFile
            assertEquals("Failed for $uri", "agy-mobile", pf.projectId)
            assertEquals("Failed for $uri", "AgyMobile", pf.projectName)
            assertEquals("Failed for $uri", "AGENTS.md", pf.relativePath)
            assertNull(pf.startLine)
            assertNull(pf.endLine)
        }
    }

    @Test
    fun `Windows file URI decodes percent-20 spaces, UTF-8 Chinese characters, and preserves literal plus`() {
        val zhUri = "file:///C:/Users/Rinyi/Documents/My%20Repo/%E6%96%87%E6%A1%A3/%E8%AE%BE%E8%AE%A1%20%E8%AF%B4%E6%98%8E.md#L12"
        val zhRes = FileLinkResolver.resolve(zhUri, winProjects) as FileLinkResolution.ProjectFile
        assertEquals("space-proj", zhRes.projectId)
        assertEquals("文档/设计 说明.md", zhRes.relativePath)
        assertEquals(12, zhRes.startLine)
        assertNull(zhRes.endLine)

        val plusUri = "file:///C:/Users/Rinyi/Documents/c++%20proj/src/a+b.cpp"
        val plusRes = FileLinkResolver.resolve(plusUri, winProjects) as FileLinkResolution.ProjectFile
        assertEquals("cpp-proj", plusRes.projectId)
        assertEquals("src/a+b.cpp", plusRes.relativePath)
    }

    // -------------------------------------------------------------------------
    // 2. Unix file:// URIs & Case Sensitivity
    // -------------------------------------------------------------------------

    @Test
    fun `Unix file URI resolves with case-sensitive path matching`() {
        val res = FileLinkResolver.resolve("file:///home/user/repo/src/main.go", unixProjects)
        assertTrue(res is FileLinkResolution.ProjectFile)
        val pf = res as FileLinkResolution.ProjectFile
        assertEquals("repo", pf.projectId)
        assertEquals("src/main.go", pf.relativePath)

        val localhostRes = FileLinkResolver.resolve("file://localhost/home/user/repo/README.md", unixProjects)
        assertTrue(localhostRes is FileLinkResolution.ProjectFile)
        assertEquals("README.md", (localhostRes as FileLinkResolution.ProjectFile).relativePath)

        // Unix paths are case-sensitive: `/home/user/Repo/...` must NOT match `/home/user/repo`
        val wrongCase = FileLinkResolver.resolve("file:///home/user/Repo/src/main.go", unixProjects)
        assertTrue(wrongCase is FileLinkResolution.OutsideWorkspace)
    }

    // -------------------------------------------------------------------------
    // 3. Line Anchors (#L10, #L10-L20, #L10-20, :10, :10-20, :10:5)
    // -------------------------------------------------------------------------

    @Test
    fun `line anchors parse hash and colon forms accurately`() {
        val base = "file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md"

        val singleHash = FileLinkResolver.resolve("$base#L10", winProjects) as FileLinkResolution.ProjectFile
        assertEquals("AGENTS.md", singleHash.relativePath)
        assertEquals(10, singleHash.startLine)
        assertNull(singleHash.endLine)

        val lowerHash = FileLinkResolver.resolve("$base#l25", winProjects) as FileLinkResolution.ProjectFile
        assertEquals(25, lowerHash.startLine)
        assertNull(lowerHash.endLine)

        val rangeHash = FileLinkResolver.resolve("$base#L10-L20", winProjects) as FileLinkResolution.ProjectFile
        assertEquals(10, rangeHash.startLine)
        assertEquals(20, rangeHash.endLine)

        val shortRangeHash = FileLinkResolver.resolve("$base#L10-20", winProjects) as FileLinkResolution.ProjectFile
        assertEquals(10, shortRangeHash.startLine)
        assertEquals(20, shortRangeHash.endLine)

        val reversedHash = FileLinkResolver.resolve("$base#L30-L15", winProjects) as FileLinkResolution.ProjectFile
        assertEquals(15, reversedHash.startLine)
        assertEquals(30, reversedHash.endLine)

        val colHash = FileLinkResolver.resolve("$base#L10C4-L18C12", winProjects) as FileLinkResolution.ProjectFile
        assertEquals(10, colHash.startLine)
        assertEquals(18, colHash.endLine)

        val queryAndHash = FileLinkResolver.resolve("$base?view=raw#L7-L9", winProjects) as FileLinkResolution.ProjectFile
        assertEquals("AGENTS.md", queryAndHash.relativePath)
        assertEquals(7, queryAndHash.startLine)
        assertEquals(9, queryAndHash.endLine)

        val colonSingle = FileLinkResolver.resolve("$base:42", winProjects) as FileLinkResolution.ProjectFile
        assertEquals("AGENTS.md", colonSingle.relativePath)
        assertEquals(42, colonSingle.startLine)
        assertNull(colonSingle.endLine)

        val colonRange = FileLinkResolver.resolve("$base:42-58", winProjects) as FileLinkResolution.ProjectFile
        assertEquals("AGENTS.md", colonRange.relativePath)
        assertEquals(42, colonRange.startLine)
        assertEquals(58, colonRange.endLine)

        val colonLineCol = FileLinkResolver.resolve("$base:42:8", winProjects) as FileLinkResolution.ProjectFile
        assertEquals("AGENTS.md", colonLineCol.relativePath)
        assertEquals(42, colonLineCol.startLine)
        assertNull(colonLineCol.endLine)
    }

    // -------------------------------------------------------------------------
    // 4. Longest-Prefix Matching & Strict Path Boundary Checks
    // -------------------------------------------------------------------------

    @Test
    fun `longest matching project prefix wins and strict path boundary prevents false prefix match`() {
        // Nested project `agy-mobile-sub` (`.../agy-mobile/agy-mobile`) beats `agy-mobile` (`.../agy-mobile`)
        val nestedWin = FileLinkResolver.resolve(
            "file:///C:/Users/Rinyi/Documents/agy-mobile/agy-mobile/app/build.gradle.kts#L1-L5",
            winProjects
        ) as FileLinkResolution.ProjectFile
        assertEquals("agy-mobile-sub", nestedWin.projectId)
        assertEquals("app/build.gradle.kts", nestedWin.relativePath)
        assertEquals(1, nestedWin.startLine)
        assertEquals(5, nestedWin.endLine)

        // Nested Unix project `/home/user/repo/sub` beats `/home/user/repo`
        val nestedUnix = FileLinkResolver.resolve(
            "file:///home/user/repo/sub/lib.go",
            unixProjects
        ) as FileLinkResolution.ProjectFile
        assertEquals("repo-sub", nestedUnix.projectId)
        assertEquals("lib.go", nestedUnix.relativePath)

        // Boundary check: `/home/user/repo` must NOT match `/home/user/repo-other` or `/home/user/repo2`
        assertTrue(
            FileLinkResolver.resolve("file:///home/user/repo-other/a.go", unixProjects)
                is FileLinkResolution.OutsideWorkspace
        )
        assertTrue(
            FileLinkResolver.resolve("file:///home/user/repo2/a.go", unixProjects)
                is FileLinkResolution.OutsideWorkspace
        )

        // Windows boundary check: `C:\Users\Rinyi\Documents\agy` must NOT match `C:\Users\Rinyi\Documents\agy-other`
        assertTrue(
            FileLinkResolver.resolve("file:///C:/Users/Rinyi/Documents/agy-other/AGENTS.md", winProjects)
                is FileLinkResolution.OutsideWorkspace
        )
    }

    // -------------------------------------------------------------------------
    // 5. Relative Workspace Links & Active/Draft Project Context
    // -------------------------------------------------------------------------

    @Test
    fun `relative workspace links resolve against active project and handle dots, anchors, and projectless state`() {
        val dotRel = FileLinkResolver.resolve("./AGENTS.md", winProjects, activeProjectId = "agy-mobile")
        assertTrue(dotRel is FileLinkResolution.ProjectFile)
        assertEquals("agy-mobile", (dotRel as FileLinkResolution.ProjectFile).projectId)
        assertEquals("AGENTS.md", dotRel.relativePath)

        val nestedRel = FileLinkResolver.resolve(
            "docs/WINDOWS_ARCHITECTURE.md#L10-L20",
            winProjects,
            activeProjectId = "agy-mobile"
        ) as FileLinkResolution.ProjectFile
        assertEquals("agy-mobile", nestedRel.projectId)
        assertEquals("docs/WINDOWS_ARCHITECTURE.md", nestedRel.relativePath)
        assertEquals(10, nestedRel.startLine)
        assertEquals(20, nestedRel.endLine)

        val colonRel = FileLinkResolver.resolve(
            "agy-mobile/build.gradle.kts:15-30",
            winProjects,
            activeProjectId = "agy-mobile"
        ) as FileLinkResolution.ProjectFile
        assertEquals("agy-mobile/build.gradle.kts", colonRel.relativePath)
        assertEquals(15, colonRel.startLine)
        assertEquals(30, colonRel.endLine)

        val backslashRel = FileLinkResolver.resolve(
            ".\\docs\\.\\README.md",
            winProjects,
            activeProjectId = "agy-mobile"
        ) as FileLinkResolution.ProjectFile
        assertEquals("docs/README.md", backslashRel.relativePath)

        // Without active project (e.g., No Project session or draft PROJECT_FILTER_NONE), relative links fail closed
        assertTrue(
            FileLinkResolver.resolve("AGENTS.md", winProjects, activeProjectId = null)
                is FileLinkResolution.OutsideWorkspace
        )
        assertTrue(
            FileLinkResolver.resolve("AGENTS.md", winProjects, activeProjectId = PROJECT_FILTER_NONE)
                is FileLinkResolution.OutsideWorkspace
        )
    }

    @Test
    fun `resolveContextProjectId respects active session project, projectless session, and draft project`() {
        val boundSession = SessionSummary(sessionId = "s1", projectId = "agy-mobile")
        val projectlessSession = SessionSummary(sessionId = "s2", projectId = "")

        assertEquals(
            "agy-mobile",
            FileLinkResolver.resolveContextProjectId(boundSession, effectiveDraftProjectId = "agy")
        )
        assertNull(
            FileLinkResolver.resolveContextProjectId(projectlessSession, effectiveDraftProjectId = "agy-mobile")
        )
        assertEquals(
            "agy-mobile",
            FileLinkResolver.resolveContextProjectId(null, effectiveDraftProjectId = "agy-mobile")
        )
        assertNull(
            FileLinkResolver.resolveContextProjectId(null, effectiveDraftProjectId = PROJECT_FILTER_NONE)
        )
    }

    // -------------------------------------------------------------------------
    // 6. Mandatory Google Antigravity ToS & Security Fail-Closed Guards
    // -------------------------------------------------------------------------

    @Test
    fun `dot-gemini variants and parent traversal are strictly blocked fail-closed`() {
        val blockedInputs = listOf(
            "file:///C:/Users/Rinyi/.gemini/antigravity/brain/note.md",
            "file:///\\\\?\\C:\\Users\\Rinyi\\.gemini\\oauth_creds.json",
            "\\\\?\\C:\\Users\\Rinyi\\.gemini.\\oauth_creds.json",
            "file:///C:/Users/Rinyi/.GEMINI/oauth_creds.json",
            "file:///C:/Users/Rinyi/.gemini./oauth_creds.json",
            "file:///C:/Users/Rinyi/.gemini. /token.json",
            "file:///C:/Users/Rinyi/.gemini../settings.json",
            "file:///C:/Users/Rinyi/.gemini:\$DATA/secret.txt",
            "file:///C:/Users/Rinyi/%2egemini/credentials.json",
            "file:///C:/Users/Rinyi/%2egemini:10",
            "file:///home/user/.gemini/settings.json",
            // Even inside an authorized project root!
            "file:///C:/Users/Rinyi/Documents/agy-mobile/.gemini/secret.txt",
            "file:///C:/Users/Rinyi/Documents/agy-mobile/.gemini./secret.txt",
            // Relative `.gemini` & home-prefixed `.gemini`
            ".gemini/oauth_creds.json",
            ".gemini./oauth_creds.json",
            "~/.gemini/oauth_creds.json",
            "%USERPROFILE%\\.gemini\\oauth_creds.json",
            // Parent traversal (`..`) in absolute and relative paths
            "file:///C:/Users/Rinyi/Documents/agy-mobile/../secret.txt",
            "file:///C:/Users/Rinyi/Documents/agy-mobile/%2e%2e/secret.txt",
            "file:///home/user/repo/sub/../../etc/passwd",
            "../secret.txt",
            "docs/../../secret.txt",
            "docs/.. /secret.txt",
            // NUL byte injection
            "file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md%00.txt",
            "AGENTS.md\u0000.txt"
        )

        for (input in blockedInputs) {
            val res = FileLinkResolver.resolve(input, winProjects + unixProjects, activeProjectId = "agy-mobile")
            assertTrue("Expected Blocked for [$input], got $res", res is FileLinkResolution.Blocked)
            assertFalse("Must never be safe external URL: $input", FileLinkResolver.isSafeExternalUrl(input))
        }

        assertFalse(FileLinkResolver.isSafeRelativePath(".gemini/foo"))
        assertFalse(FileLinkResolver.isSafeRelativePath(".gemini./foo"))
        assertFalse(FileLinkResolver.isSafeRelativePath("../AGENTS.md"))
        assertFalse(FileLinkResolver.isSafeRelativePath("/etc/passwd"))
        assertFalse(FileLinkResolver.isSafeRelativePath("C:/Windows/win.ini"))
        assertTrue(FileLinkResolver.isSafeRelativePath("agy-mobile/app/build.gradle.kts"))
    }

    // -------------------------------------------------------------------------
    // 7. Outside-Workspace, External URL Passthrough, and Unsupported Schemes
    // -------------------------------------------------------------------------

    @Test
    fun `outside-workspace paths never resolve as external URLs and safe web URLs pass through`() {
        val outsideInputs = listOf(
            "file:///C:/Windows/System32/drivers/etc/hosts",
            "file:///etc/passwd",
            "~/notes.md",
            "C:drive-relative.txt"
        )
        for (input in outsideInputs) {
            val res = FileLinkResolver.resolve(input, winProjects + unixProjects, activeProjectId = "agy-mobile")
            assertTrue("Expected OutsideWorkspace for $input, got $res", res is FileLinkResolution.OutsideWorkspace)
            assertFalse(FileLinkResolver.isSafeExternalUrl(input))
        }

        val externalInputs = listOf(
            "https://antigravity.google/docs/ide/extensions/acp",
            "http://example.com/path?a=1#top",
            "mailto:dev@example.com",
            "tel:+15551234567"
        )
        for (url in externalInputs) {
            val res = FileLinkResolver.resolve(url, winProjects, activeProjectId = "agy-mobile")
            assertEquals(FileLinkResolution.ExternalUrl(url), res)
            assertTrue(FileLinkResolver.isSafeExternalUrl(url))
        }

        val unsupportedInputs = listOf(
            "javascript:alert(1)",
            "content://com.example.provider/secret",
            "agybridge://v1/pair?name=test&url=http%3A%2F%2F127.0.0.1%3A8787&token=abc",
            "#section-anchor",
            "file:///C:/Users/Rinyi/Documents/agy-mobile",
            "file:///C:/Users/Rinyi/Documents/agy-mobile/docs/"
        )
        for (input in unsupportedInputs) {
            val res = FileLinkResolver.resolve(input, winProjects, activeProjectId = "agy-mobile")
            assertTrue("Expected Unsupported for $input, got $res", res is FileLinkResolution.Unsupported)
            assertFalse(FileLinkResolver.isSafeExternalUrl(input))
        }
    }

    // -------------------------------------------------------------------------
    // 8. Markdown Link Destination Parsing Helpers
    // -------------------------------------------------------------------------

    @Test
    fun `Markdown destination helpers handle balanced parentheses, angle brackets, and optional titles`() {
        val withParens = "[Foo](file:///C:/Program Files (x86)/repo/Foo.kt#L10) tail"
        val startIdx = withParens.indexOf('(') + 1
        val closeIdx = findClosingLinkParen(withParens, startIdx)
        assertEquals(withParens.indexOf(") tail"), closeIdx)
        assertEquals(
            "file:///C:/Program Files (x86)/repo/Foo.kt#L10",
            extractMarkdownLinkDestination(withParens.substring(startIdx, closeIdx))
        )

        val withAngles = "[Doc](<file:///C:/My Folder/AGENTS.md> \"Guide\")"
        val angleStart = withAngles.indexOf('(') + 1
        val angleClose = findClosingLinkParen(withAngles, angleStart)
        assertEquals(
            "file:///C:/My Folder/AGENTS.md",
            extractMarkdownLinkDestination(withAngles.substring(angleStart, angleClose))
        )

        assertEquals(
            "https://antigravity.google/terms",
            extractMarkdownLinkDestination("https://antigravity.google/terms \"Terms\"")
        )
    }

    // -------------------------------------------------------------------------
    // 9. End-to-End AgyMainViewModel File Link Preview & Security Integration
    // -------------------------------------------------------------------------

    @Test
    fun `AgyMainViewModel opens preview for authorized file links and blocks dot-gemini and outside paths without calling Bridge`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = FileLinkFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv1", name = "WinHost", baseUrl = "http://100.64.0.10:8787")
            )
            repo.projectsFlow.value = winProjects
            repo.sessionsFlow.value = listOf(
                SessionSummary(sessionId = "sess1", projectId = "agy-mobile", title = "Dev")
            )
            repo.fileHandler = { _, projectId, path ->
                Result.success(
                    FileContentResponse(
                        projectId = projectId,
                        path = path,
                        content = "# AGENTS\nline 2\nline 3",
                        size = 24L,
                        language = "markdown"
                    )
                )
            }

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            val openedExternalUrls = mutableListOf<String>()

            // 1. Authorized Windows file:// link with line range opens in-chat preview via Bridge API
            vm.handleMarkdownLink(
                rawLink = "file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md#L2-L3",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()

            assertEquals(listOf("srv1:agy-mobile:AGENTS.md"), repo.fetchedFiles)
            assertTrue(openedExternalUrls.isEmpty())
            val preview = vm.uiState.value.fileLinkPreview
            assertNotNull(preview)
            assertFalse(preview!!.isLoading)
            assertNull(preview.error)
            assertEquals("AGENTS.md", preview.fileName)
            assertEquals("AgyMobile", preview.projectName)
            assertEquals("L2-L3", preview.lineRangeLabel)
            assertEquals(2..3, preview.highlightLineRange)
            assertEquals("# AGENTS\nline 2\nline 3", preview.file?.content)

            // 2. Dismiss clears preview cleanly
            vm.dismissFileLinkPreview()
            assertNull(vm.uiState.value.fileLinkPreview)

            // 3. `.gemini` and `..` links NEVER call Bridge or external URI handler
            val callsBeforeBlocked = repo.fetchedFiles.size
            vm.handleMarkdownLink(
                rawLink = "file:///C:/Users/Rinyi/.gemini./oauth_creds.json",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()
            assertEquals(callsBeforeBlocked, repo.fetchedFiles.size)
            assertTrue(openedExternalUrls.isEmpty())
            assertNull(vm.uiState.value.fileLinkPreview)
            assertTrue(vm.uiState.value.snackbarMessage.orEmpty().contains("禁止"))

            vm.consumeSnackbar()
            vm.handleMarkdownLink(
                rawLink = "../secret.txt",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()
            assertEquals(callsBeforeBlocked, repo.fetchedFiles.size)
            assertTrue(openedExternalUrls.isEmpty())
            assertTrue(vm.uiState.value.snackbarMessage.orEmpty().contains("禁止"))

            // 4. Outside-workspace file:// link NEVER calls Bridge or external URI handler
            vm.consumeSnackbar()
            vm.handleMarkdownLink(
                rawLink = "file:///C:/Windows/System32/drivers/etc/hosts",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()
            assertEquals(callsBeforeBlocked, repo.fetchedFiles.size)
            assertTrue(openedExternalUrls.isEmpty())
            assertNull(vm.uiState.value.fileLinkPreview)
            assertTrue(vm.uiState.value.snackbarMessage.orEmpty().contains("工作区"))

            // 5. External https:// link routes to onOpenExternalUrl only
            vm.handleMarkdownLink(
                rawLink = "https://antigravity.google/terms",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()
            assertEquals(listOf("https://antigravity.google/terms"), openedExternalUrls)
            assertEquals(callsBeforeBlocked, repo.fetchedFiles.size)
            assertNull(vm.uiState.value.fileLinkPreview)

            // 6. Bridge error displays clean preview error and retry recovers
            repo.fileHandler = { _, _, _ ->
                Result.failure(BridgeApiException(403, ApiErrorCode.PATH_OUT_OF_BOUNDS, "out of bounds"))
            }
            vm.handleMarkdownLink(
                rawLink = "./docs/WINDOWS_ARCHITECTURE.md#L10",
                onOpenExternalUrl = { openedExternalUrls.add(it) }
            )
            advanceUntilIdle()
            val errPreview = vm.uiState.value.fileLinkPreview
            assertNotNull(errPreview)
            assertFalse(errPreview!!.isLoading)
            assertNull(errPreview.file)
            assertTrue(errPreview.error.orEmpty().contains("工作区白名单"))

            repo.fileHandler = { _, projectId, path ->
                Result.success(FileContentResponse(projectId = projectId, path = path, content = "Recovered!"))
            }
            vm.retryFileLinkPreview()
            advanceUntilIdle()
            val recovered = vm.uiState.value.fileLinkPreview
            assertNotNull(recovered)
            assertFalse(recovered!!.isLoading)
            assertNull(recovered.error)
            assertEquals("Recovered!", recovered.file?.content)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class FileLinkFakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val projectsFlow = MutableStateFlow<List<ProjectSummary>>(emptyList())
        val sessionsFlow = MutableStateFlow<List<SessionSummary>>(emptyList())
        val fetchedFiles = mutableListOf<String>()
        var fileHandler: (String, String, String) -> Result<FileContentResponse> = { _, p, path ->
            Result.success(FileContentResponse(projectId = p, path = path, content = ""))
        }

        override val servers: Flow<List<ServerProfile>> = serversFlow
        override val connectionStates: StateFlow<Map<String, ConnectionState>> = MutableStateFlow(emptyMap())
        override val authBanners: StateFlow<Map<String, String?>> = MutableStateFlow(emptyMap())
        override val allPendingPermissions: StateFlow<List<PendingPermission>> = MutableStateFlow(emptyList())
        override val globalRunningCount: StateFlow<Int> = MutableStateFlow(0)
        override val hideLowRiskOnLockscreen: StateFlow<Boolean> = MutableStateFlow(true)
        override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = MutableStateFlow(emptyMap())
        override val serverPlatforms: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap())
        override val lastConnectedServerId: StateFlow<String?> = MutableStateFlow(null)
        override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> = MutableStateFlow(emptyMap())

        override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> = projectsFlow
        override fun observeSessions(serverId: String): Flow<List<SessionSummary>> = sessionsFlow
        override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> =
            MutableStateFlow(emptyList())
        override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()
        override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()
        override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
            MutableStateFlow(emptyList<SlashCommandItem>()).asStateFlow()
        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> =
            MutableStateFlow(null)
        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit
        override suspend fun refreshServer(serverId: String) = Unit
        override suspend fun markServerConnected(serverId: String, connectedAt: Long) = Unit
        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit
        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun removeServer(serverId: String) = Unit
        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> = Result.failure(UnsupportedOperationException())
        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())
        override suspend fun openSubagentSession(
            serverId: String,
            parentSessionId: String,
            childSessionId: String,
            displayName: String,
            role: String
        ): Result<SessionSummary> = Result.failure(UnsupportedOperationException())
        override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse> =
            Result.success(SessionActivityResponse())
        override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun updateSessionConfig(
            serverId: String,
            sessionId: String,
            model: String?,
            thinkingLevel: String?,
            mode: String?,
            autoApproveAll: Boolean?
        ): Result<SessionConfigOptions> = Result.success(SessionConfigOptions())
        override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> =
            Result.failure(UnsupportedOperationException())
        override suspend fun uploadAttachment(
            serverId: String,
            sessionId: String,
            attachment: PendingAttachment
        ): Result<AttachmentUploadResult> = Result.failure(UnsupportedOperationException())
        override suspend fun loadAttachmentPreview(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): AttachmentPreviewState = AttachmentPreviewState.Error(attachment.filename, "unsupported")
        override suspend fun loadPendingAttachmentPreview(pending: PendingAttachment): AttachmentPreviewState =
            AttachmentPreviewState.Error(pending.filename, "unsupported")
        override suspend fun ensureCachedAttachmentFile(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): String? = null
        override fun createShareableUriForFile(filePath: String): Uri? = null
        override suspend fun sendPrompt(
            serverId: String,
            sessionId: String,
            text: String,
            attachmentIds: List<String>,
            mode: String,
            attachments: List<AttachmentSummary>
        ): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> =
            Result.success(Unit)
        override suspend fun sendQueuedPromptNow(
            serverId: String,
            sessionId: String,
            queueId: String
        ): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelTurn(
            serverId: String,
            sessionId: String,
            clearQueue: Boolean?,
            dispatchQueued: Boolean?
        ): Result<CancelSessionResponse> = Result.success(CancelSessionResponse())
        override suspend fun rewindSession(
            serverId: String,
            sessionId: String,
            targetSeq: Long,
            editText: String?,
            attachmentIds: List<String>
        ): Result<RewindSessionResponse> = Result.success(RewindSessionResponse())
        override suspend fun forkSession(
            serverId: String,
            sessionId: String,
            upToSeq: Long?,
            title: String?,
            branchLabel: String?,
            initialPrompt: String?
        ): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(
            serverId: String,
            sessionId: String
        ): Result<SessionBranchesResponse> = Result.success(SessionBranchesResponse())
        override suspend fun askSessionBtw(
            serverId: String,
            sessionId: String,
            question: String
        ): Result<BtwResponse> = Result.success(BtwResponse())
        override suspend fun respondPermission(
            serverId: String,
            reqId: String,
            optionId: String,
            source: String
        ): Result<RespondPermissionResponse> = Result.success(RespondPermissionResponse(reqId = reqId))
        override suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse> =
            Result.success(FileTreeResponse())
        override suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse> {
            fetchedFiles.add("$serverId:$projectId:$path")
            return fileHandler(serverId, projectId, path)
        }
        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> =
            Result.success(GitStatusResponse())
        override suspend fun fetchGitDiff(
            serverId: String,
            projectId: String,
            path: String?,
            staged: Boolean
        ): Result<GitDiffResponse> = Result.success(GitDiffResponse())
        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> =
            Result.success(GitLogResponse())
        override suspend fun getQuota(serverId: String, refresh: Boolean): Result<QuotaSnapshot> =
            Result.success(QuotaSnapshot())
        override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> = Result.success(ProxyStatus())
        override suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus> =
            Result.success(ProxyStatus())
        override suspend fun reloadProxy(serverId: String, force: Boolean): Result<ProxyStatus> =
            Result.success(ProxyStatus())
        override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> =
            Result.success(SystemPermissionsStatus())
        override suspend fun updateSystemPermissions(
            serverId: String,
            autoApproveAll: Boolean
        ): Result<SystemPermissionsStatus> = Result.success(SystemPermissionsStatus(autoApproveAll = autoApproveAll))
        override suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>> =
            Result.success(emptyList())
        override suspend fun listMcpServers(serverId: String): Result<McpListResponse> = Result.success(McpListResponse())
        override suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit> = Result.success(Unit)
        override suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)
        override suspend fun removeMcpServer(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listPlugins(serverId: String): Result<PluginListResponse> = Result.success(PluginListResponse())
        override suspend fun installPlugin(serverId: String, target: String): Result<Unit> = Result.success(Unit)
        override suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)
        override suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listAgents(serverId: String): Result<AgentListResponse> = Result.success(AgentListResponse())
        override fun setHideLowRiskOnLockscreen(hide: Boolean) = Unit
    }
}
