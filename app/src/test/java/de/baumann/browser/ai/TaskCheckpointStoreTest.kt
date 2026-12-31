package de.baumann.browser.ai

import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class TaskCheckpointStoreTest {

    @Test
    fun roundTrip_preservesStepsAndRecoversActiveTaskAsPaused() {
        val tmp = File.createTempFile("skybrowser_ckpt_", ".json")
        tmp.deleteOnExit()
        val store = TaskCheckpointStore(tmp)

        val task = AgentTask(
            goal = "Search Wikipedia for Kotlin",
            status = TaskStatus.RUNNING,
            maxSteps = 12,
            steps = listOf(
                AgentStep(
                    index = 1,
                    surface = ActionSurface.BROWSER,
                    actionName = "NAVIGATE",
                    arguments = mapOf("url" to "https://wikipedia.org"),
                    resultSummary = "Loaded wikipedia.org",
                    verificationStatus = VerificationStatus.VERIFIED,
                    verificationDetail = "Active URL matches host",
                    durationMs = 420L
                )
            )
        )
        val messages = listOf(
            ChatMessage(role = MessageRole.USER, text = "Search Wikipedia for Kotlin"),
            ChatMessage(role = MessageRole.AGENT, text = "Navigating to Wikipedia...")
        )

        store.save(task, messages)
        val loaded = store.load()

        assertNotNull(loaded.task)
        assertEquals(TaskStatus.PAUSED, loaded.task!!.status)
        assertEquals("Search Wikipedia for Kotlin", loaded.task!!.goal)
        assertEquals(1, loaded.task!!.steps.size)
        assertEquals(VerificationStatus.VERIFIED, loaded.task!!.steps[0].verificationStatus)
        assertEquals(2, loaded.messages.size)
    }
}
