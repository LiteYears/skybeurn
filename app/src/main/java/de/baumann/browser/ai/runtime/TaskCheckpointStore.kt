package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Atomic JSON checkpoint store for persistent task state, step timeline,
 * and chat messages across tab navigation and process recreation.
 */
class TaskCheckpointStore(private val storageFile: File) {

    data class PersistedState(
        val task: AgentTask? = null,
        val messages: List<ChatMessage> = emptyList()
    )

    fun save(task: AgentTask?, messages: List<ChatMessage>) {
        runCatching {
            val json = serialize(task, messages.takeLast(80))
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (storageFile.exists()) storageFile.delete()
            tmp.renameTo(storageFile)
        }
    }

    fun load(): PersistedState {
        if (!storageFile.exists()) return PersistedState()
        return runCatching {
            deserialize(storageFile.readText(Charsets.UTF_8))
        }.getOrDefault(PersistedState())
    }

    fun clear() {
        runCatching { if (storageFile.exists()) storageFile.delete() }
    }

    internal fun serialize(task: AgentTask?, messages: List<ChatMessage>): String {
        val root = JSONObject()
        if (task != null) {
            val stepsArr = JSONArray()
            task.steps.forEach { step ->
                val argsObj = JSONObject()
                step.arguments.forEach { (k, v) -> argsObj.put(k, v) }
                stepsArr.put(
                    JSONObject()
                        .put("id", step.id)
                        .put("index", step.index)
                        .put("surface", step.surface.name)
                        .put("actionName", step.actionName)
                        .put("arguments", argsObj)
                        .put("thought", step.thought)
                        .put("resultSummary", step.resultSummary)
                        .put("verificationStatus", step.verificationStatus.name)
                        .put("verificationDetail", step.verificationDetail)
                        .put("timestamp", step.timestamp)
                        .put("durationMs", step.durationMs)
                        .put("retryAttempt", step.retryAttempt)
                )
            }
            root.put(
                "task",
                JSONObject()
                    .put("id", task.id)
                    .put("goal", task.goal)
                    .put("status", task.status.name)
                    .put("createdAt", task.createdAt)
                    .put("updatedAt", task.updatedAt)
                    .put("maxSteps", task.maxSteps)
                    .put("maxRetriesPerStep", task.maxRetriesPerStep)
                    .put("steps", stepsArr)
                    .put("finalSummary", task.finalSummary ?: JSONObject.NULL)
                    .put("lastError", task.lastError ?: JSONObject.NULL)
                    .put("activeUrl", task.activeUrl)
                    .put("activeTitle", task.activeTitle)
            )
        }

        val msgsArr = JSONArray()
        messages.forEach { m ->
            msgsArr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("role", m.role.name)
                    .put("text", m.text)
                    .put("timestamp", m.timestamp)
                    .put("stepId", m.stepId ?: JSONObject.NULL)
            )
        }
        root.put("messages", msgsArr)
        return root.toString()
    }

    internal fun deserialize(rawJson: String): PersistedState {
        val root = JSONObject(rawJson)
        val taskObj = root.optJSONObject("task")
        val task = taskObj?.let { t ->
            val stepsArr = t.optJSONArray("steps") ?: JSONArray()
            val steps = ArrayList<AgentStep>(stepsArr.length())
            for (i in 0 until stepsArr.length()) {
                val s = stepsArr.optJSONObject(i) ?: continue
                val argsObj = s.optJSONObject("arguments") ?: JSONObject()
                val args = linkedMapOf<String, String>()
                argsObj.keys().forEach { k -> args[k] = argsObj.optString(k, "") }
                steps.add(
                    AgentStep(
                        id = s.optString("id"),
                        index = s.optInt("index", i + 1),
                        surface = enumOrDefault(s.optString("surface"), ActionSurface.BROWSER),
                        actionName = s.optString("actionName"),
                        arguments = args,
                        thought = s.optString("thought"),
                        resultSummary = s.optString("resultSummary"),
                        verificationStatus = enumOrDefault(s.optString("verificationStatus"), VerificationStatus.PENDING),
                        verificationDetail = s.optString("verificationDetail"),
                        timestamp = s.optLong("timestamp"),
                        durationMs = s.optLong("durationMs"),
                        retryAttempt = s.optInt("retryAttempt")
                    )
                )
            }
            val loadedStatus = enumOrDefault(t.optString("status"), TaskStatus.IDLE)
            // If process died mid-execution, mark PAUSED so the user can inspect and resume safely.
            val recoveredStatus = if (loadedStatus.isActive) TaskStatus.PAUSED else loadedStatus
            AgentTask(
                id = t.optString("id"),
                goal = t.optString("goal"),
                status = recoveredStatus,
                createdAt = t.optLong("createdAt"),
                updatedAt = t.optLong("updatedAt"),
                maxSteps = t.optInt("maxSteps", 15),
                maxRetriesPerStep = t.optInt("maxRetriesPerStep", 2),
                steps = steps,
                finalSummary = t.optString("finalSummary").takeIf { it.isNotEmpty() && it != "null" },
                lastError = t.optString("lastError").takeIf { it.isNotEmpty() && it != "null" },
                activeUrl = t.optString("activeUrl"),
                activeTitle = t.optString("activeTitle")
            )
        }

        val msgsArr = root.optJSONArray("messages") ?: JSONArray()
        val messages = ArrayList<ChatMessage>(msgsArr.length())
        for (i in 0 until msgsArr.length()) {
            val m = msgsArr.optJSONObject(i) ?: continue
            messages.add(
                ChatMessage(
                    id = m.optString("id"),
                    role = enumOrDefault(m.optString("role"), MessageRole.SYSTEM),
                    text = m.optString("text"),
                    timestamp = m.optLong("timestamp"),
                    stepId = m.optString("stepId").takeIf { it.isNotEmpty() && it != "null" }
                )
            )
        }
        return PersistedState(task = task, messages = messages)
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, fallback: T): T {
        if (name.isNullOrBlank()) return fallback
        return runCatching { enumValueOf<T>(name) }.getOrDefault(fallback)
    }
}
