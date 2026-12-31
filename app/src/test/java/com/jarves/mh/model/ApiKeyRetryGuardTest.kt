package com.jarves.mh.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiKeyRetryGuardTest {
    @Test
    fun progressEventsBlockPromptRerun() {
        assertTrue(runtimeEventImpliesProgress(RuntimeEvent.AssistantDelta("s", "hello")))
        assertTrue(runtimeEventImpliesProgress(RuntimeEvent.ToolStarted("s", "Bash", "ls")))
        assertTrue(runtimeEventImpliesProgress(RuntimeEvent.FilesChanged("s", emptyList())))
        assertTrue(runtimeEventImpliesProgress(RuntimeEvent.PreviewStarted("s", "http://localhost")))
    }

    @Test
    fun reasoningAndLifecycleEventsAreNotProgress() {
        assertFalse(runtimeEventImpliesProgress(RuntimeEvent.SessionStarted("s")))
        assertFalse(runtimeEventImpliesProgress(RuntimeEvent.ReasoningProgress("s", 10)))
        assertFalse(runtimeEventImpliesProgress(RuntimeEvent.AssistantDelta("s", "  ")))
        assertFalse(runtimeEventImpliesProgress(RuntimeEvent.SessionFailed("s", "HTTP 401")))
    }

    @Test
    fun concreteKeyFailuresAreDetected() {
        assertTrue(isApiKeyFailureReason("The provider rejected the saved API key."))
        assertTrue(isApiKeyFailureReason("HTTP 401 Unauthorized"))
        assertTrue(isApiKeyFailureReason("429 Too Many Requests"))
        assertTrue(isApiKeyFailureReason("User not found. Check the API key and provider account."))
        assertTrue(isApiKeyFailureReason("Rate limit reached for this key"))
        assertTrue(isApiKeyFailureReason("insufficient_quota: quota exceeded"))
    }

    @Test
    fun unrelatedErrorsAreNotKeyFailures() {
        assertFalse(isApiKeyFailureReason("The certificate expired yesterday"))
        assertFalse(isApiKeyFailureReason("Disk quota is almost full"))
        assertFalse(isApiKeyFailureReason("Authentication is handled by the login screen"))
        assertFalse(isApiKeyFailureReason("Build failed with exit code 401"))
        assertFalse(isApiKeyFailureReason("The API key field is in Settings"))
    }
}
