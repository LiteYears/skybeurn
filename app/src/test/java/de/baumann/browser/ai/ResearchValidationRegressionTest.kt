package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AiProviderClient
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ExtractionOutcome
import de.baumann.browser.ai.model.ProductRecord
import de.baumann.browser.ai.model.ProductSpecField
import de.baumann.browser.ai.model.ResearchConstraints
import de.baumann.browser.ai.model.ResearchPhase
import de.baumann.browser.ai.model.TaskExecutionLedger
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.research.ResearchOrchestrator
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ResearchValidationRegressionTest {

    @Test
    fun parseConstraints_distinguishesWebsiteCountFromProductCount() {
        val siteOnly = ResearchOrchestrator.parseConstraints(
            "Compare best Android smartphones under $300 in 2026 across 4 websites"
        )
        assertEquals(300.0, siteOnly.maxPrice)
        assertEquals("$", siteOnly.currencySymbol)
        assertEquals(2026, siteOnly.targetYear)
        assertEquals("android", siteOnly.requiredCategory)
        assertTrue(siteOnly.excludeFoldables)
        assertEquals(1, siteOnly.minProductCount)

        val fourPhones = ResearchOrchestrator.parseConstraints(
            "Compare 4 Android smartphones under €250 in 2026 across 4 websites"
        )
        assertEquals(250.0, fourPhones.maxPrice)
        assertEquals("€", fourPhones.currencySymbol)
        assertEquals(4, fourPhones.minProductCount)
    }

    @Test
    fun productConstraints_rejectFlagshipFoldableAndNonAndroidWhileAcceptingBudgetAndroid() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")

        orchestrator.recordContentInspected("https://www.samsung.com/us/smartphones/galaxy-a26/", "Galaxy A26", 0)
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy S26 Ultra",
            fieldName = "price",
            value = "$1,299",
            sourceUrl = "https://www.samsung.com/us/smartphones/galaxy-s26-ultra/",
            evidenceText = "Galaxy S26 Ultra starts at $1,299.",
            requestedVerified = true
        )
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy Z Fold 6",
            fieldName = "battery",
            value = "4400 mAh",
            sourceUrl = "https://www.samsung.com/us/smartphones/galaxy-z-fold6/",
            evidenceText = "4400 mAh battery.",
            requestedVerified = true
        )
        orchestrator.recordProductSpec(
            productName = "iPhone 16",
            fieldName = "price",
            value = "$299",
            sourceUrl = "https://www.samsung.com/us/smartphones/galaxy-a26/",
            evidenceText = "Special deal $299.",
            requestedVerified = true
        )
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy A26",
            fieldName = "price",
            value = "$299",
            sourceUrl = "https://www.samsung.com/us/smartphones/galaxy-a26/",
            evidenceText = "Galaxy A26 is priced at $299.",
            requestedVerified = true
        )

        val rejected = orchestrator.ledger.rejectedProducts
        assertEquals(3, rejected.size)
        assertTrue(rejected.any { it.name == "Samsung Galaxy S26 Ultra" && it.constraintStatus == "VIOLATES_MAX_PRICE" })
        assertTrue(rejected.any { it.name == "Samsung Galaxy Z Fold 6" && it.constraintStatus == "WRONG_CATEGORY" })
        assertTrue(rejected.any { it.name == "iPhone 16" && it.constraintStatus == "WRONG_CATEGORY" })

        val qualifying = orchestrator.ledger.qualifyingProducts
        assertEquals(1, qualifying.size)
        assertEquals("Samsung Galaxy A26", qualifying.first().name)
        assertEquals("OK", qualifying.first().constraintStatus)

        val report = orchestrator.generateComparisonReport()
        assertTrue(report.contains("Rejected (Failed Constraints)"))
        assertTrue(report.contains("Samsung Galaxy S26 Ultra"))
    }

    @Test
    fun sourceWarnings_flagsEditorialScopeMismatchOnGeneralBestPhoneList() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")

        orchestrator.recordSourceVisited(
            url = "https://www.tomsguide.com/best-picks/best-android-phones",
            title = "Best Android phones 2026 tested and reviewed",
            tabIndex = 0
        )
        orchestrator.recordSourceVisited(
            url = "https://www.techradar.com/best/best-budget-android-phones",
            title = "Best budget Android phones under $300 in 2026",
            tabIndex = 1
        )

        val toms = orchestrator.ledger.visitedSources.first { it.host == "tomsguide.com" }
        val radar = orchestrator.ledger.visitedSources.first { it.host == "techradar.com" }
        assertTrue(toms.freshnessNote.contains("SCOPE_MISMATCH:not-budget"))
        assertFalse(radar.freshnessNote.contains("SCOPE_MISMATCH"))
    }

    @Test
    fun completionAudit_blocksZeroProductsMissingBudgetVerificationAndMissingOfficialSource() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")

        val hosts = listOf(
            "https://techadvisor.com/budget-phones",
            "https://techradar.com/best-cheap-phones",
            "https://androidcentral.com/budget-android",
            "https://cnet.com/tech/mobile/best-budget-phone/"
        )
        hosts.forEachIndexed { idx, url ->
            orchestrator.recordContentInspected(url, "Budget review $idx", idx)
        }

        // Case 1: 4 distinct sources inspected, but 0 products registered.
        val zeroAudit = orchestrator.auditCompletionReadiness()
        assertFalse(zeroAudit.passed)
        assertTrue(zeroAudit.missingSummary.contains("products=0"))
        assertEquals(ResearchPhase.PHASE_D_IDENTIFY_GAPS, orchestrator.ledger.researchPhase)

        // Case 2: Only a rejected flagship added -> still 0 qualifying products.
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy S26 Ultra",
            fieldName = "price",
            value = "$1,299",
            sourceUrl = "https://techradar.com/best-cheap-phones",
            evidenceText = "Galaxy S26 Ultra costs $1,299.",
            requestedVerified = true
        )
        val flagshipOnlyAudit = orchestrator.auditCompletionReadiness()
        assertFalse(flagshipOnlyAudit.passed)
        assertEquals(0, flagshipOnlyAudit.qualifyingProductCount)
        assertEquals(1, flagshipOnlyAudit.rejectedProductCount)

        // Case 3: Qualifying product added, but price unverified & no official manufacturer source.
        orchestrator.recordProductSpec(
            productName = "Motorola Moto G Power",
            fieldName = "price",
            value = "$279",
            sourceUrl = "https://techradar.com/best-cheap-phones",
            evidenceText = "Starts at $279 unlocked.",
            requestedVerified = false
        )
        val unverifiedAudit = orchestrator.auditCompletionReadiness()
        assertFalse(unverifiedAudit.passed)
        assertTrue(unverifiedAudit.missingReasons.any { it.contains("verified price") })
        assertTrue(unverifiedAudit.missingReasons.any { it.contains("official manufacturer") })

        // Case 4: Verify price and remaining specs against official manufacturer source -> passes.
        val officialUrl = "https://www.motorola.com/us/smartphones-moto-g-power"
        orchestrator.recordContentInspected(officialUrl, "Moto G Power Official", 4)
        mapOf(
            "price" to "$279",
            "processor" to "Dimensity 6300",
            "ram" to "8 GB",
            "storage" to "128 GB",
            "battery" to "5000 mAh",
            "display" to "6.7-inch 120Hz"
        ).forEach { (field, value) ->
            orchestrator.recordProductSpec(
                productName = "Motorola Moto G Power",
                fieldName = field,
                value = value,
                sourceUrl = officialUrl,
                evidenceText = "Moto G Power $field: $value.",
                requestedVerified = true
            )
        }
        val finalAudit = orchestrator.auditCompletionReadiness()
        assertTrue("Expected passing audit, got: ${finalAudit.missingSummary}", finalAudit.passed)
        assertEquals(1, finalAudit.verifiedUnderBudgetCount)
        assertEquals(ResearchPhase.PHASE_G_REPORT, orchestrator.ledger.researchPhase)
    }

    @Test
    fun sourceGate_distinguishesNewContentDuplicateQueryAndDuplicateContent() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        val url = "https://www.techradar.com/best/best-budget-android-phones"

        // Four distinct field queries returning distinct content must all be allowed on TechRadar.
        val fields = listOf(
            "Motorola battery" to "Motorola Moto G Power packs a 5000 mAh battery rated for two days.",
            "Motorola processor" to "Dimensity 6300 chipset powers the phone smoothly for daily apps.",
            "Samsung display" to "Samsung Galaxy A26 features a crisp 6.7-inch Super AMOLED display.",
            "OnePlus pricing" to "OnePlus Nord N30 launches at $249 unlocked in the US."
        )
        fields.forEach { (query, excerpt) ->
            val gate = orchestrator.checkExtractionAllowed(url, query)
            assertTrue("Expected gate allowed for '$query', got: ${gate.reason}", gate.allowed)
            val outcome = orchestrator.recordExtractionAttemptDetailed(url, query, excerpt)
            assertEquals(ExtractionOutcome.NEW_CONTENT, outcome)
            orchestrator.recordContentInspected(url, "TechRadar Budget Phones", 0)
        }

        // Same query returning NEW content is classified as DUPLICATE_QUERY (not DUPLICATE_CONTENT).
        val dupQueryOutcome = orchestrator.recordExtractionAttemptDetailed(
            url,
            "Samsung display",
            "Updated refresh rate specs: 120Hz peak brightness 1000 nits."
        )
        assertEquals(ExtractionOutcome.DUPLICATE_QUERY, dupQueryOutcome)

        // Identical excerpt repeated twice is classified as DUPLICATE_CONTENT and blocked.
        val repeatText = "Motorola Moto G Power packs a 5000 mAh battery rated for two days."
        assertEquals(ExtractionOutcome.DUPLICATE_CONTENT, orchestrator.recordExtractionAttemptDetailed(url, "battery check 1", repeatText))
        assertEquals(ExtractionOutcome.DUPLICATE_CONTENT, orchestrator.recordExtractionAttemptDetailed(url, "battery check 2", repeatText))

        val blockedGate = orchestrator.checkExtractionAllowed(url, "something totally different")
        assertFalse(blockedGate.allowed)
        assertTrue(blockedGate.reason.contains("identical duplicate content"))
    }

    @Test
    fun sourceGate_paginationOffsetsDoNotCollideAsDuplicateQueries() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        val url = "https://www.techradar.com/best/best-budget-android-phones"

        assertEquals(ExtractionOutcome.NEW_CONTENT, orchestrator.recordExtractionAttemptDetailed(url, "page:0", "Chunk one of budget phone review with Motorola details."))
        assertEquals(ExtractionOutcome.NEW_CONTENT, orchestrator.recordExtractionAttemptDetailed(url, "page:8000", "Chunk two of budget phone review with Samsung details."))
        assertEquals(ExtractionOutcome.NEW_CONTENT, orchestrator.recordExtractionAttemptDetailed(url, "page:16000", "Chunk three of budget phone review with OnePlus details."))
    }

    @Test
    fun formatHttpErrorStatic_distinguishesProviderAuth403FromBrowserFailures() {
        val msg403 = AiProviderClient.formatHttpErrorStatic(403, "Authorization failed for model")
        assertTrue(msg403.contains("Provider Authorization Error (HTTP 403)"))
        assertTrue(msg403.contains("not a browser failure"))

        val msg401 = AiProviderClient.formatHttpErrorStatic(401, "Invalid API key")
        assertTrue(msg401.contains("Provider Authorization Error (HTTP 401)"))
    }

    @Test
    fun taskCheckpointStore_roundTripsConstraintsAndRejectedProducts() {
        val tmp = File.createTempFile("skybrowser_constraints_", ".json")
        tmp.deleteOnExit()
        val store = TaskCheckpointStore(tmp)

        val ledger = TaskExecutionLedger(
            mainObjective = "Compare best Android smartphones under $300 in 2026",
            isMultiSiteResearch = true,
            constraints = ResearchConstraints(
                maxPrice = 300.0,
                currencySymbol = "$",
                targetYear = 2026,
                requiredCategory = "android",
                excludeFoldables = true,
                minProductCount = 4
            ),
            productRecords = listOf(
                ProductRecord(
                    name = "Samsung Galaxy S26 Ultra",
                    price = ProductSpecField("$1,299", "https://samsung.com", "Costs $1,299", VerificationStatus.VERIFIED),
                    constraintStatus = "VIOLATES_MAX_PRICE",
                    rejectedReason = "Price $1299 exceeds max $300"
                )
            )
        )
        store.save(AgentTask(goal = ledger.mainObjective, status = TaskStatus.PAUSED), emptyList(), ledger)

        val loaded = store.load().ledger
        assertNotNull(loaded)
        assertEquals(300.0, loaded!!.constraints.maxPrice)
        assertEquals("$", loaded.constraints.currencySymbol)
        assertEquals(2026, loaded.constraints.targetYear)
        assertEquals("android", loaded.constraints.requiredCategory)
        assertTrue(loaded.constraints.excludeFoldables)
        assertEquals(4, loaded.constraints.minProductCount)
        assertEquals(1, loaded.productRecords.size)
        assertEquals("VIOLATES_MAX_PRICE", loaded.productRecords.first().constraintStatus)
        assertEquals("Price $1299 exceeds max $300", loaded.productRecords.first().rejectedReason)
    }
}
