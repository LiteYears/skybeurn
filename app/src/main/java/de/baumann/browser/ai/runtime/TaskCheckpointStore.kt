package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.model.BudgetCounters
import de.baumann.browser.ai.model.EvidenceRecord
import de.baumann.browser.ai.model.ExtractedFact
import de.baumann.browser.ai.model.FailedOperationRecord
import de.baumann.browser.ai.model.ProductRecord
import de.baumann.browser.ai.model.ProductSpecField
import de.baumann.browser.ai.model.ResearchConstraints
import de.baumann.browser.ai.model.ResearchPhase
import de.baumann.browser.ai.model.TaskExecutionLedger
import de.baumann.browser.ai.model.VisitedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Atomic JSON checkpoint store for persistent task state, step timeline,
 * chat messages, and structured task execution ledger across process recreation.
 */
class TaskCheckpointStore(private val storageFile: File) {

    data class PersistedState(
        val task: AgentTask? = null,
        val messages: List<ChatMessage> = emptyList(),
        val ledger: TaskExecutionLedger? = null
    )

    fun save(task: AgentTask?, messages: List<ChatMessage>, ledger: TaskExecutionLedger? = null) {
        runCatching {
            val json = serialize(task, messages.takeLast(80), ledger)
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

    internal fun serialize(
        task: AgentTask?,
        messages: List<ChatMessage>,
        ledger: TaskExecutionLedger? = null
    ): String {
        val root = JSONObject()
        if (task != null) {
            val stepsArr = JSONArray()
            task.steps.forEach { step ->
                val safeArgs = de.baumann.browser.ai.security.CredentialRedactor.redactActionArgs(step.arguments)
                val argsObj = JSONObject()
                safeArgs.forEach { (k, v) -> argsObj.put(k, v) }
                stepsArr.put(
                    JSONObject()
                        .put("id", step.id)
                        .put("index", step.index)
                        .put("surface", step.surface.name)
                        .put("actionName", step.actionName)
                        .put("arguments", argsObj)
                        .put("thought", de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(step.thought))
                        .put("resultSummary", de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(step.resultSummary))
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
                    .put("goal", de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(task.goal))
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
                    .put("text", de.baumann.browser.ai.security.CredentialRedactor.redactInlineSecrets(m.text))
                    .put("timestamp", m.timestamp)
                    .put("stepId", m.stepId ?: JSONObject.NULL)
            )
        }
        root.put("messages", msgsArr)

        if (ledger != null) {
            root.put("ledger", serializeLedger(ledger))
        }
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

        val ledger = root.optJSONObject("ledger")?.let { deserializeLedger(it) }
        return PersistedState(task = task, messages = messages, ledger = ledger)
    }

    private fun serializeLedger(ledger: TaskExecutionLedger): JSONObject {
        val sourcesArr = JSONArray()
        ledger.visitedSources.forEach { src ->
            sourcesArr.put(
                JSONObject()
                    .put("url", src.url)
                    .put("host", src.host)
                    .put("title", src.title)
                    .put("tabIndex", src.tabIndex)
                    .put("contentInspected", src.contentInspected)
                    .put("extractionCount", src.extractionCount)
                    .put("lastInspectedAt", src.lastInspectedAt)
                    .put("isOfficialManufacturer", src.isOfficialManufacturer)
                    .put("blockedReason", src.blockedReason)
                    .put("freshnessNote", src.freshnessNote)
            )
        }

        val tabMapObj = JSONObject()
        ledger.tabSourceMap.forEach { (tabIdx, url) -> tabMapObj.put(tabIdx.toString(), url) }

        val factsArr = JSONArray()
        ledger.extractedFacts.forEach { f ->
            factsArr.put(
                JSONObject()
                    .put("id", f.id)
                    .put("key", f.key)
                    .put("value", f.value)
                    .put("sourceUrl", f.sourceUrl)
                    .put("evidenceText", f.evidenceText)
                    .put("verificationStatus", f.verificationStatus.name)
                    .put("recordedAt", f.recordedAt)
            )
        }

        val productsArr = JSONArray()
        ledger.productRecords.forEach { p ->
            productsArr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("price", serializeSpec(p.price))
                    .put("processor", serializeSpec(p.processor))
                    .put("ram", serializeSpec(p.ram))
                    .put("storage", serializeSpec(p.storage))
                    .put("battery", serializeSpec(p.battery))
                    .put("display", serializeSpec(p.display))
                    .put("officialSourceUrl", p.officialSourceUrl)
                    .put("notes", p.notes)
                    .put("constraintStatus", p.constraintStatus)
                    .put("rejectedReason", p.rejectedReason)
            )
        }

        val failedArr = JSONArray()
        ledger.failedOperations.forEach { fo ->
            failedArr.put(
                JSONObject()
                    .put("actionSignature", fo.actionSignature)
                    .put("actionName", fo.actionName)
                    .put("reason", fo.reason)
                    .put("recoveryAttempts", fo.recoveryAttempts)
                    .put("lastFailedAt", fo.lastFailedAt)
                    .put("resolved", fo.resolved)
            )
        }

        val identicalObj = JSONObject()
        ledger.budgetCounters.identicalActionCounts.forEach { (k, v) -> identicalObj.put(k, v) }
        val budgetObj = JSONObject()
            .put("totalBrowserOperations", ledger.budgetCounters.totalBrowserOperations)
            .put("consecutiveFailedNavigations", ledger.budgetCounters.consecutiveFailedNavigations)
            .put("unproductiveWaits", ledger.budgetCounters.unproductiveWaits)
            .put("repeatedExtractionCount", ledger.budgetCounters.repeatedExtractionCount)
            .put("identicalActionCounts", identicalObj)
            .put("activeViolations", JSONArray(ledger.budgetCounters.activeViolations))

        val deadUrlsObj = JSONObject()
        ledger.deadUrls.forEach { (url, reason) -> deadUrlsObj.put(url, reason) }

        val evidenceArr = JSONArray()
        ledger.evidenceRecords.forEach { ev ->
            evidenceArr.put(
                JSONObject()
                    .put("id", ev.id)
                    .put("sourceUrl", ev.sourceUrl)
                    .put("host", ev.host)
                    .put("query", ev.query)
                    .put("sectionAnchor", ev.sectionAnchor)
                    .put("snippet", ev.snippet)
                    .put("recordedAt", ev.recordedAt)
            )
        }

        val constraintsObj = JSONObject()
            .put("currencySymbol", ledger.constraints.currencySymbol)
            .put("requiredCategory", ledger.constraints.requiredCategory)
            .put("excludeFoldables", ledger.constraints.excludeFoldables)
            .put("minProductCount", ledger.constraints.minProductCount)
        ledger.constraints.maxPrice?.let { constraintsObj.put("maxPrice", it) }
        ledger.constraints.targetYear?.let { constraintsObj.put("targetYear", it) }

        return JSONObject()
            .put("mainObjective", ledger.mainObjective)
            .put("isMultiSiteResearch", ledger.isMultiSiteResearch)
            .put("subtasks", JSONArray(ledger.subtasks))
            .put("completedSubtasks", JSONArray(ledger.completedSubtasks))
            .put("visitedSources", sourcesArr)
            .put("tabSourceMap", tabMapObj)
            .put("extractedFacts", factsArr)
            .put("evidenceRecords", evidenceArr)
            .put("productRecords", productsArr)
            .put("missingInfo", JSONArray(ledger.missingInfo))
            .put("failedOperations", failedArr)
            .put("deadUrls", deadUrlsObj)
            .put("candidateUrls", JSONArray(ledger.candidateUrls))
            .put("nextDirective", ledger.nextDirective)
            .put("constraints", constraintsObj)
            .put("researchPhase", ledger.researchPhase.name)
            .put("completedPhases", JSONArray(ledger.completedPhases.map { it.name }))
            .put("budgetCounters", budgetObj)
            .put("updatedAt", ledger.updatedAt)
    }

    private fun deserializeLedger(obj: JSONObject): TaskExecutionLedger {
        fun readStringList(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { arr.optString(it, "") }.filter { it.isNotEmpty() }
        }

        val sourcesArr = obj.optJSONArray("visitedSources") ?: JSONArray()
        val visitedSources = ArrayList<VisitedSource>(sourcesArr.length())
        for (i in 0 until sourcesArr.length()) {
            val s = sourcesArr.optJSONObject(i) ?: continue
            visitedSources.add(
                VisitedSource(
                    url = s.optString("url"),
                    host = s.optString("host"),
                    title = s.optString("title"),
                    tabIndex = s.optInt("tabIndex", -1),
                    contentInspected = s.optBoolean("contentInspected", false),
                    extractionCount = s.optInt("extractionCount", 0),
                    lastInspectedAt = s.optLong("lastInspectedAt", 0L),
                    isOfficialManufacturer = s.optBoolean("isOfficialManufacturer", false),
                    blockedReason = s.optString("blockedReason"),
                    freshnessNote = s.optString("freshnessNote")
                )
            )
        }

        val tabMap = linkedMapOf<Int, String>()
        obj.optJSONObject("tabSourceMap")?.let { tm ->
            tm.keys().forEach { k ->
                k.toIntOrNull()?.let { idx -> tabMap[idx] = tm.optString(k, "") }
            }
        }

        val factsArr = obj.optJSONArray("extractedFacts") ?: JSONArray()
        val facts = ArrayList<ExtractedFact>(factsArr.length())
        for (i in 0 until factsArr.length()) {
            val f = factsArr.optJSONObject(i) ?: continue
            facts.add(
                ExtractedFact(
                    id = f.optString("id"),
                    key = f.optString("key"),
                    value = f.optString("value"),
                    sourceUrl = f.optString("sourceUrl"),
                    evidenceText = f.optString("evidenceText"),
                    verificationStatus = enumOrDefault(f.optString("verificationStatus"), VerificationStatus.UNVERIFIED),
                    recordedAt = f.optLong("recordedAt", 0L)
                )
            )
        }

        val productsArr = obj.optJSONArray("productRecords") ?: JSONArray()
        val products = ArrayList<ProductRecord>(productsArr.length())
        for (i in 0 until productsArr.length()) {
            val p = productsArr.optJSONObject(i) ?: continue
            products.add(
                ProductRecord(
                    name = p.optString("name"),
                    price = deserializeSpec(p.optJSONObject("price")),
                    processor = deserializeSpec(p.optJSONObject("processor")),
                    ram = deserializeSpec(p.optJSONObject("ram")),
                    storage = deserializeSpec(p.optJSONObject("storage")),
                    battery = deserializeSpec(p.optJSONObject("battery")),
                    display = deserializeSpec(p.optJSONObject("display")),
                    officialSourceUrl = p.optString("officialSourceUrl"),
                    notes = p.optString("notes"),
                    constraintStatus = p.optString("constraintStatus", "OK").ifBlank { "OK" },
                    rejectedReason = p.optString("rejectedReason")
                )
            )
        }

        val failedArr = obj.optJSONArray("failedOperations") ?: JSONArray()
        val failedOps = ArrayList<FailedOperationRecord>(failedArr.length())
        for (i in 0 until failedArr.length()) {
            val fo = failedArr.optJSONObject(i) ?: continue
            failedOps.add(
                FailedOperationRecord(
                    actionSignature = fo.optString("actionSignature"),
                    actionName = fo.optString("actionName"),
                    reason = fo.optString("reason"),
                    recoveryAttempts = fo.optInt("recoveryAttempts", 1),
                    lastFailedAt = fo.optLong("lastFailedAt", 0L),
                    resolved = fo.optBoolean("resolved", false)
                )
            )
        }

        val completedPhasesArr = obj.optJSONArray("completedPhases") ?: JSONArray()
        val completedPhases = ArrayList<ResearchPhase>(completedPhasesArr.length())
        for (i in 0 until completedPhasesArr.length()) {
            val name = completedPhasesArr.optString(i, "")
            if (name.isNotBlank()) {
                runCatching { enumValueOf<ResearchPhase>(name) }.getOrNull()?.let { completedPhases.add(it) }
            }
        }

        val budgetObj = obj.optJSONObject("budgetCounters")
        val identicalCounts = linkedMapOf<String, Int>()
        budgetObj?.optJSONObject("identicalActionCounts")?.let { ic ->
            ic.keys().forEach { k -> identicalCounts[k] = ic.optInt(k, 0) }
        }
        val violationsArr = budgetObj?.optJSONArray("activeViolations") ?: JSONArray()
        val violations = List(violationsArr.length()) { violationsArr.optString(it, "") }.filter { it.isNotEmpty() }
        val budgetCounters = BudgetCounters(
            totalBrowserOperations = budgetObj?.optInt("totalBrowserOperations", 0) ?: 0,
            consecutiveFailedNavigations = budgetObj?.optInt("consecutiveFailedNavigations", 0) ?: 0,
            unproductiveWaits = budgetObj?.optInt("unproductiveWaits", 0) ?: 0,
            repeatedExtractionCount = budgetObj?.optInt("repeatedExtractionCount", 0) ?: 0,
            identicalActionCounts = identicalCounts,
            activeViolations = violations
        )

        val deadUrls = linkedMapOf<String, String>()
        obj.optJSONObject("deadUrls")?.let { du ->
            du.keys().forEach { k -> deadUrls[k] = du.optString(k, "LOAD_ERROR") }
        }

        val evidenceArr = obj.optJSONArray("evidenceRecords") ?: JSONArray()
        val evidenceRecords = ArrayList<EvidenceRecord>(evidenceArr.length())
        for (i in 0 until evidenceArr.length()) {
            val ev = evidenceArr.optJSONObject(i) ?: continue
            evidenceRecords.add(
                EvidenceRecord(
                    id = ev.optString("id"),
                    sourceUrl = ev.optString("sourceUrl"),
                    host = ev.optString("host"),
                    query = ev.optString("query"),
                    sectionAnchor = ev.optString("sectionAnchor"),
                    snippet = ev.optString("snippet"),
                    recordedAt = ev.optLong("recordedAt", 0L)
                )
            )
        }

        val constraintsObj = obj.optJSONObject("constraints")
        val constraints = if (constraintsObj != null) {
            ResearchConstraints(
                maxPrice = if (constraintsObj.has("maxPrice") && !constraintsObj.isNull("maxPrice")) constraintsObj.optDouble("maxPrice") else null,
                currencySymbol = constraintsObj.optString("currencySymbol", "$").ifBlank { "$" },
                targetYear = if (constraintsObj.has("targetYear") && !constraintsObj.isNull("targetYear")) constraintsObj.optInt("targetYear") else null,
                requiredCategory = constraintsObj.optString("requiredCategory"),
                excludeFoldables = constraintsObj.optBoolean("excludeFoldables", false),
                minProductCount = constraintsObj.optInt("minProductCount", 1).coerceAtLeast(1)
            )
        } else {
            ResearchConstraints()
        }

        return TaskExecutionLedger(
            mainObjective = obj.optString("mainObjective"),
            isMultiSiteResearch = obj.optBoolean("isMultiSiteResearch", false),
            subtasks = readStringList("subtasks"),
            completedSubtasks = readStringList("completedSubtasks"),
            visitedSources = visitedSources,
            tabSourceMap = tabMap,
            extractedFacts = facts,
            evidenceRecords = evidenceRecords,
            productRecords = products,
            missingInfo = readStringList("missingInfo"),
            failedOperations = failedOps,
            deadUrls = deadUrls,
            candidateUrls = readStringList("candidateUrls"),
            nextDirective = obj.optString("nextDirective"),
            constraints = constraints,
            researchPhase = enumOrDefault(obj.optString("researchPhase"), ResearchPhase.PHASE_A_SEARCH),
            completedPhases = completedPhases,
            budgetCounters = budgetCounters,
            updatedAt = obj.optLong("updatedAt", 0L)
        )
    }

    private fun serializeSpec(spec: ProductSpecField): JSONObject = JSONObject()
        .put("value", spec.value)
        .put("sourceUrl", spec.sourceUrl)
        .put("evidenceText", spec.evidenceText)
        .put("verificationStatus", spec.verificationStatus.name)

    private fun deserializeSpec(obj: JSONObject?): ProductSpecField {
        if (obj == null) return ProductSpecField()
        return ProductSpecField(
            value = obj.optString("value"),
            sourceUrl = obj.optString("sourceUrl"),
            evidenceText = obj.optString("evidenceText"),
            verificationStatus = enumOrDefault(obj.optString("verificationStatus"), VerificationStatus.PENDING)
        )
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, fallback: T): T {
        if (name.isNullOrBlank()) return fallback
        return runCatching { enumValueOf<T>(name) }.getOrDefault(fallback)
    }
}
