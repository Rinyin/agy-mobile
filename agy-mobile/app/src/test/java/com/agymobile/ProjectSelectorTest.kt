package com.agymobile

import com.agymobile.model.ProjectSummary
import com.agymobile.model.SessionSummary
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.ui.components.NO_PROJECT_DISPLAY_LABEL
import com.agymobile.ui.components.ProjectSelectionAction
import com.agymobile.ui.components.extractPathLeafName
import com.agymobile.ui.components.resolveProjectSelectionAction
import com.agymobile.ui.components.resolveProjectSelectorTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectSelectorTest {

    private val sampleProjects = listOf(
        ProjectSummary(
            id = "agy-mobile",
            name = "AgyMobile",
            path = "C:\\Users\\Rinyi\\Documents\\agy-mobile",
            gitBranch = "dev"
        ),
        ProjectSummary(
            id = "maa",
            name = "MaaAssistantArknights",
            path = "/home/rinyi/MaaAssistantArknights",
            gitBranch = "main"
        )
    )

    @Test
    fun `draft mode resolves No Project when effectiveDraftProjectId is PROJECT_FILTER_NONE`() {
        val target = resolveProjectSelectorTarget(
            activeSession = null,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )

        assertEquals(PROJECT_FILTER_NONE, target.selectionId)
        assertEquals(NO_PROJECT_DISPLAY_LABEL, target.displayName)
        assertTrue(target.isProjectless)
        assertFalse(target.isActiveSession)
        assertNull(target.gitBranch)
    }

    @Test
    fun `draft mode resolves selected project name and branch`() {
        val uiState = AgyUiState(
            projects = sampleProjects,
            draftProjectId = "agy-mobile",
            activeSessionId = null
        )
        val target = resolveProjectSelectorTarget(
            activeSession = uiState.activeSession,
            projects = uiState.projects,
            effectiveDraftProjectId = uiState.effectiveDraftProjectId
        )

        assertEquals("agy-mobile", target.selectionId)
        assertEquals("AgyMobile", target.displayName)
        assertEquals("dev", target.gitBranch)
        assertFalse(target.isProjectless)
        assertFalse(target.isActiveSession)
    }

    @Test
    fun `draft mode falls back gracefully to No Project when draft project is missing from list`() {
        val target = resolveProjectSelectorTarget(
            activeSession = null,
            projects = sampleProjects,
            effectiveDraftProjectId = "deleted-project"
        )

        assertEquals(PROJECT_FILTER_NONE, target.selectionId)
        assertEquals(NO_PROJECT_DISPLAY_LABEL, target.displayName)
        assertTrue(target.isProjectless)
        assertFalse(target.isActiveSession)
    }

    @Test
    fun `active projectless session displays No Project`() {
        val session = SessionSummary(
            sessionId = "s_cli",
            projectId = "",
            cwd = "/home/rinyi",
            title = "General chat"
        )
        val target = resolveProjectSelectorTarget(
            activeSession = session,
            projects = sampleProjects,
            effectiveDraftProjectId = "agy-mobile"
        )

        assertEquals(PROJECT_FILTER_NONE, target.selectionId)
        assertEquals(NO_PROJECT_DISPLAY_LABEL, target.displayName)
        assertTrue(target.isProjectless)
        assertTrue(target.isActiveSession)
    }

    @Test
    fun `active project session displays matched project and ignores draftProjectId`() {
        val session = SessionSummary(
            sessionId = "s_proj",
            projectId = "maa",
            cwd = "/home/rinyi/MaaAssistantArknights",
            title = "Build fix"
        )
        val target = resolveProjectSelectorTarget(
            activeSession = session,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )

        assertEquals("maa", target.selectionId)
        assertEquals("MaaAssistantArknights", target.displayName)
        assertEquals("main", target.gitBranch)
        assertFalse(target.isProjectless)
        assertTrue(target.isActiveSession)
    }

    @Test
    fun `active session with unlisted project falls back to cwd leaf name then projectId`() {
        val withWindowsCwd = SessionSummary(
            sessionId = "s_win",
            projectId = "unlisted_id",
            cwd = "C:\\Workspace\\CustomRepo\\"
        )
        val winTarget = resolveProjectSelectorTarget(
            activeSession = withWindowsCwd,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )
        assertEquals("unlisted_id", winTarget.selectionId)
        assertEquals("CustomRepo", winTarget.displayName)
        assertFalse(winTarget.isProjectless)
        assertTrue(winTarget.isActiveSession)

        val withoutCwd = SessionSummary(
            sessionId = "s_bare",
            projectId = "unlisted_id",
            cwd = ""
        )
        val bareTarget = resolveProjectSelectorTarget(
            activeSession = withoutCwd,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )
        assertEquals("unlisted_id", bareTarget.displayName)
    }

    @Test
    fun `extractPathLeafName handles posix, windows, trailing slashes, and drive roots`() {
        assertEquals("agy-mobile", extractPathLeafName("/www/rinyi/agy-mobile/"))
        assertEquals("agy-mobile", extractPathLeafName("C:\\Users\\Rinyi\\agy-mobile\\"))
        assertNull(extractPathLeafName("/"))
        assertNull(extractPathLeafName("C:\\"))
        assertNull(extractPathLeafName("   "))
    }

    @Test
    fun `draft mode selection always updates draft target project`() {
        val current = resolveProjectSelectorTarget(
            activeSession = null,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )

        assertEquals(
            ProjectSelectionAction.SelectDraftProject("agy-mobile"),
            resolveProjectSelectionAction(current, "agy-mobile")
        )
        assertEquals(
            ProjectSelectionAction.SelectDraftProject(PROJECT_FILTER_NONE),
            resolveProjectSelectionAction(current, PROJECT_FILTER_NONE)
        )
        assertEquals(
            ProjectSelectionAction.SelectDraftProject(PROJECT_FILTER_NONE),
            resolveProjectSelectionAction(current, null)
        )
    }

    @Test
    fun `active session picking same project dismisses without disrupting chat`() {
        val boundSession = SessionSummary(sessionId = "s_1", projectId = "agy-mobile")
        val boundTarget = resolveProjectSelectorTarget(
            activeSession = boundSession,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )
        assertEquals(
            ProjectSelectionAction.DismissOnly,
            resolveProjectSelectionAction(boundTarget, "agy-mobile")
        )

        val projectlessSession = SessionSummary(sessionId = "s_2", projectId = "")
        val projectlessTarget = resolveProjectSelectorTarget(
            activeSession = projectlessSession,
            projects = sampleProjects,
            effectiveDraftProjectId = "agy-mobile"
        )
        assertEquals(
            ProjectSelectionAction.DismissOnly,
            resolveProjectSelectionAction(projectlessTarget, PROJECT_FILTER_NONE)
        )
        assertEquals(
            ProjectSelectionAction.DismissOnly,
            resolveProjectSelectionAction(projectlessTarget, null)
        )
    }

    @Test
    fun `active session picking different project starts clean new draft for that project`() {
        val boundSession = SessionSummary(sessionId = "s_1", projectId = "agy-mobile")
        val boundTarget = resolveProjectSelectorTarget(
            activeSession = boundSession,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )

        assertEquals(
            ProjectSelectionAction.SwitchActiveSessionToNewDraft("maa"),
            resolveProjectSelectionAction(boundTarget, "maa")
        )
        assertEquals(
            ProjectSelectionAction.SwitchActiveSessionToNewDraft(PROJECT_FILTER_NONE),
            resolveProjectSelectionAction(boundTarget, PROJECT_FILTER_NONE)
        )

        val projectlessSession = SessionSummary(sessionId = "s_2", projectId = "")
        val projectlessTarget = resolveProjectSelectorTarget(
            activeSession = projectlessSession,
            projects = sampleProjects,
            effectiveDraftProjectId = PROJECT_FILTER_NONE
        )
        assertEquals(
            ProjectSelectionAction.SwitchActiveSessionToNewDraft("agy-mobile"),
            resolveProjectSelectionAction(projectlessTarget, "agy-mobile")
        )
    }
}
