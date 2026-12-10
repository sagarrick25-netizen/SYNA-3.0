package com.syna.assistant.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskScopePolicyTest {
    @Test fun localTorchActionRequiresTaskApprovalLikeOtherDeviceActions() {
        assertTrue(ActionApprovalManager.TASK_ORDINARY.contains("toggle_flashlight"))
    }

    @Test fun appLaunchMustMatchApprovedTarget() {
        assertTrue(TaskScopePolicy.allowsApp("YouTube", "Allow YouTube task", "youtube"))
        assertFalse(TaskScopePolicy.allowsApp("YouTube", "Allow YouTube task", "WhatsApp"))
    }

    @Test fun unknownTargetMustBePresentInApprovedSummary() {
        assertTrue(TaskScopePolicy.allowsApp("", "User asked to open Spotify", "Spotify"))
        assertFalse(TaskScopePolicy.allowsApp("", "User asked to open YouTube", "Spotify"))
    }

    @Test fun wrongOrMissingWindowNeverMatchesExpectedTarget() {
        assertTrue(TaskScopePolicy.isCurrentWindow("com.youtube.android", "com.youtube.android"))
        assertFalse(TaskScopePolicy.isCurrentWindow("com.youtube.android", "com.syna.assistant"))
        assertFalse(TaskScopePolicy.isCurrentWindow("com.youtube.android", null))
    }
}
