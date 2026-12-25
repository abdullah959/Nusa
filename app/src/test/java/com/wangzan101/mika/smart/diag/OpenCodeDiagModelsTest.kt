package com.wangzan101.mika.smart.diag

import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.smart.runtime.OpenCodeSizes
import com.wangzan101.mika.smart.runtime.OpenCodeVerifyResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WP2 honesty + report tests:
 * - the "Preview — engine not installed yet" label exists and is shown while the engine is absent;
 * - provider auth/limit failures are classified apart from engine failures;
 * - the gate report never carries a secret value;
 * - the prototype-only full `/proc` exposure is recorded as a release blocker with `ls /proc` evidence.
 */
class OpenCodeDiagModelsTest {
    private val stringsFile = File("src/main/res/values/strings_chat.xml")
    private val planFile = File("../docs/design/plans/2026-12-18-opencode-smart-mode.md")

    private fun stringsText(): String {
        assertTrue("strings_chat.xml missing: ${stringsFile.absolutePath}", stringsFile.isFile)
        return stringsFile.readText()
    }

    private fun gateData(
        version: VersionTestResult? = null,
        procListing: JailProcDiag? = null,
        handshake: AcpHandshakeResult? = null,
        session: AcpSessionDiag? = null,
        idle: IdleDiag? = null,
        freePrompt: PromptDiagResult? = null,
        ownPrompt: PromptDiagResult? = null,
        stop: StopDiag? = null,
        verify: OpenCodeVerifyResult? = OpenCodeVerifyResult(ok = false, reason = "runtime binary is missing"),
    ) = OpenCodeGateReportData(
        generatedAtMs = 1_700_000_000_000L,
        appVersion = "1.0.9",
        gitHash = "deadbee",
        device = DeviceDiagInfo("Samsung", "SM-S918B", "14", 34, "arm64-v8a"),
        runtimeChecked = true,
        verify = verify,
        runtimeState = null,
        sizesBaseline = OpenCodeSizes(),
        sizesAfterInstall = null,
        sizesAfterAcpStart = null,
        sizesCurrent = OpenCodeSizes(),
        lastInstall = null,
        lastRemoval = null,
        version = version,
        handshake = handshake,
        rssAfterStartKb = null,
        rssAfterStartProbe = null,
        session = session,
        idle = idle,
        freePrompt = freePrompt,
        ownPrompt = ownPrompt,
        stop = stop,
        providerConfigured = true,
        providerBaseUrl = "https://api.example.test/v1",
        providerModelId = "my-model",
        providerContextTokens = 131_072,
        providerOutputTokens = 512,
        procListing = procListing,
    )

    @Test fun previewLabelExistsAndIsUsedWhileEngineIsAbsent() {
        val text = stringsText()
        assertTrue(
            "preview label string missing",
            text.contains("name=\"opencode_diag_preview_label\"") && text.contains("Preview — engine not installed yet"),
        )
        // Smart mode is gone: no smart-mode strings may remain, and the
        // engine UI must present OpenCode as the main engine instead.
        assertFalse("smart mode strings must be gone", text.contains("name=\"smart_mode_"))
        assertTrue("engine mode note must name the main engine", text.contains("name=\"engine_mode_note\"") && text.contains("OpenCode is the main engine"))
        assertTrue("opencode models footer must name the main engine", text.contains("name=\"opencode_models_footer\"") && text.contains("OpenCode is the main engine"))

        // Engine absent / unverified -> the honesty label is required.
        assertTrue(openCodePreviewLabelNeeded(null))
        assertTrue(openCodePreviewLabelNeeded(OpenCodeVerifyResult(ok = false, reason = "missing")))
        // Verified engine -> no preview label.
        assertFalse(openCodePreviewLabelNeeded(OpenCodeVerifyResult(ok = true, binaryExists = true)))
    }

    @Test fun providerAuthAndLimitFailuresAreNotEngineFailures() {
        assertEquals(PromptFailureKind.AUTH_OR_LIMIT, classifyPromptFailure("login required", null))
        assertEquals(PromptFailureKind.AUTH_OR_LIMIT, classifyPromptFailure("401 Unauthorized", null))
        assertEquals(PromptFailureKind.AUTH_OR_LIMIT, classifyPromptFailure("rate limit exceeded", null))
        assertEquals(PromptFailureKind.AUTH_OR_LIMIT, classifyPromptFailure("free limit reached", "{\"reason\":\"quota\"}"))
        assertEquals(PromptFailureKind.AUTH_OR_LIMIT, classifyPromptFailure("invalid api key", null))
        assertEquals(PromptFailureKind.ENGINE, classifyPromptFailure("session/prompt ended with stopReason=error", null))
        assertEquals(PromptFailureKind.ENGINE, classifyPromptFailure("process closed its stdout (exit code 137)", null))
        assertEquals(PromptFailureKind.ENGINE, classifyPromptFailure(null, null))
    }

    @Test fun gateReportMarksMissingMeasurementsAndNeverLeaksTheSecret() {
        val secret = "nusa-fake-secret-DO-NOT-LEAK-98765"
        val data = gateData(
            freePrompt = PromptDiagResult(
                gate = "B1", title = "Free model", model = "opencode/big-pickle", ok = false,
                stopReason = null, elapsedMs = 1200, firstUpdateMs = null, updateCount = 0,
                text = "key $secret rejected", errorText = "login required", failureKind = PromptFailureKind.AUTH_OR_LIMIT,
                permissionRequestsCancelled = 0, malformedLines = 0, sessionId = "s1",
                rssProbeAvailable = false, rssMaxKb = null, rssLastKb = null,
            ),
        )
        val report = OpenCodeGateReport.render(data) { it.replace(secret, "[redacted]") }
        assertFalse("secret leaked into the gate report", report.contains(secret))
        assertTrue(report.contains("[redacted]"))
        assertTrue(report.contains("NOT RUN"))
        assertTrue(report.contains("missing:"))
        assertTrue(report.contains("provider proof failed"))
        assertTrue(report.contains("API key: [present, stored encrypted; value never shown]"))
        assertTrue(report.contains("INCOMPLETE — missing:"))
        assertTrue(report.contains("Gate A automatic completeness:"))
        assertTrue(report.contains("jail ls /proc evidence"))
        // Prototype-only /proc exposure must be an explicit release blocker in the report.
        assertTrue(report.contains("PROTOTYPE-ONLY RELEASE BLOCKER — FULL HOST /proc"))
        assertTrue(report.contains("TODO before Smart release or merge to main"))
        assertTrue(report.contains("Jail ls /proc evidence: NOT RUN"))
    }

    @Test fun gateReportShowsTheProviderLimitsThatWereUsed() {
        // The limits decide `max_completion_tokens`; the report has to show them so a phone run can
        // be read without guessing which numbers OpenCode was given.
        val report = OpenCodeGateReport.render(gateData()) { it }
        assertTrue(report.contains("context=131072"))
        assertTrue(report.contains("output=512"))
    }

    @Test fun gateReportRecordsJailProcListingAndTreatsItAsGateEvidence() {
        val secret = "nusa-fake-secret-IN-PROC-LISTING-98765"
        val listing = JailProcDiag(
            command = "/bin/ls -1 /proc",
            exitCode = 0,
            elapsedMs = 42,
            output = "1\n2\nself\n$secret\nversion",
            stderrTail = "",
            timedOut = false,
        )
        val okReport = OpenCodeGateReport.render(gateData(procListing = listing)) { it.replace(secret, "[redacted]") }
        assertTrue(okReport.contains("Jail ls /proc evidence: OK · exit=0 timedOut=false elapsed=42 ms · cmd=/bin/ls -1 /proc"))
        assertTrue(okReport.contains("visible entries (redacted, bounded): 1 2 self [redacted] version"))
        assertFalse("secret leaked from /proc listing", okReport.contains(secret))
        val okMissing = okReport.substringAfter("Gate A automatic completeness:").lineSequence().first()
        assertFalse("a recorded /proc listing must not be missing", okMissing.contains("jail ls /proc evidence"))

        val failedReport = OpenCodeGateReport.render(
            gateData(procListing = listing.copy(exitCode = 1, output = "")),
        ) { it.replace(secret, "[redacted]") }
        assertTrue(failedReport.contains("Jail ls /proc evidence: FAILED · exit=1"))
        val failedMissing = failedReport.substringAfter("Gate A automatic completeness:").lineSequence().first()
        assertTrue("a failed /proc listing must count as missing Gate A evidence", failedMissing.contains("jail ls /proc evidence"))
    }

    @Test fun freeRotationOrderUsesLiveModelsOnly() {
        // Live session/new list from the 1.0.11 device report (tidepool absent, custom present).
        val live = listOf(
            "nusa-custom/qwen/qwen3.8-27b", "opencode/big-pickle",
            "opencode/deepseek-v4.1-flash-free", "opencode/flint-v1.1-free",
            "opencode/hy4-flash-free", "opencode/iceman-free", "opencode/mimo-v2.6-flash-free",
            "opencode/muse-ember-1.1-free", "opencode/nemotron-3.5-lightning-free",
            "opencode/nemotron-3.5-super-vl-free", "opencode/subq-savant-1.4-free",
        )
        assertEquals(
            listOf(
                "opencode/muse-ember-1.1-free", "opencode/deepseek-v4.1-flash-free",
                "opencode/flint-v1.1-free", "opencode/hy4-flash-free", "opencode/iceman-free",
                "opencode/mimo-v2.6-flash-free", "opencode/nemotron-3.5-lightning-free",
                "opencode/nemotron-3.5-super-vl-free", "opencode/subq-savant-1.4-free",
            ),
            freeModelRotationOrder(live),
        )
        // A model OpenCode no longer lists is never tried from the stale catalog.
        assertFalse(freeModelRotationOrder(live).contains("opencode/tidepool-alpha-free"))
        assertFalse(freeModelRotationOrder(live).contains("opencode/big-pickle"))
        assertTrue(freeModelRotationOrder(listOf("opencode/big-pickle")).isEmpty())
    }

    /**
     * The 1.0.12 device report showed tidepool tried in rotation although session/new did not
     * list it. The report's own `catalogPresent/absent` and the rotation order must be built from
     * the same live list, so a catalog id OpenCode stopped serving can never be attempted.
     */
    @Test fun rotationNeverTriesAnIdThatSessionNewDidNotList() {
        val live = listOf(
            "nusa-custom/qwen/qwen3.8-27b", "opencode/big-pickle",
            "opencode/deepseek-v4.1-flash-free", "opencode/flint-v1.1-free",
            "opencode/hy4-flash-free", "opencode/iceman-free", "opencode/mimo-v2.6-flash-free",
            "opencode/muse-ember-1.1-free", "opencode/nemotron-3.5-lightning-free",
            "opencode/nemotron-3.5-super-vl-free", "opencode/subq-savant-1.4-free",
        )
        val order = freeModelRotationOrder(live)
        // tidepool was removed from the catalog on 2026-12-19 because OpenCode stopped serving it;
        // the picker and the report must not offer it any more.
        assertFalse("tidepool must be gone from the catalog", OpenCodeFreeModels.all.any { it.id == "opencode/tidepool-alpha-free" })
        assertFalse("rotation must not contain tidepool", order.contains("opencode/tidepool-alpha-free"))
        // Nothing rotation could produce may fall outside the live list it was built from.
        for (model in order) assertTrue("rotation produced a model the live list lacks: $model", model in live)
        assertEquals(order.distinct(), order)
    }

    @Test fun rotationOrderDropsGoneCatalogIdsButKeepsLiveUnknownFreeModels() {
        val live = listOf(
            "opencode/brand-new-free",   // not in the app catalog, but OpenCode serves it today
        )
        assertEquals(listOf("opencode/brand-new-free"), freeModelRotationOrder(live))
    }

    @Test fun rotationContinuesPastLimitAndEmptyReplyOnly() {
        fun result(ok: Boolean, text: String, kind: PromptFailureKind) = PromptDiagResult(
            gate = "B1", title = "Free model", model = "opencode/x-free", ok = ok,
            stopReason = if (ok) "end_turn" else null, elapsedMs = 10, firstUpdateMs = null,
            updateCount = 0, text = text, errorText = null, failureKind = kind,
            permissionRequestsCancelled = 0, malformedLines = 0, sessionId = "s",
            rssProbeAvailable = false, rssMaxKb = null, rssLastKb = null,
        )
        assertTrue(shouldRotateFreeModel(result(false, "", PromptFailureKind.AUTH_OR_LIMIT)))
        assertTrue(shouldRotateFreeModel(result(true, "", PromptFailureKind.NONE)))
        assertFalse(shouldRotateFreeModel(result(true, "NUSA_OPENCODE_OK", PromptFailureKind.NONE)))
        assertFalse(shouldRotateFreeModel(result(false, "", PromptFailureKind.ENGINE)))
        assertEquals(
            PromptFailureKind.AUTH_OR_LIMIT,
            classifyPromptFailure("session/prompt failed", "{\"errorName\":\"provider.free-limit\",\"status\":429,\"retryAfterMs\":4029000}"),
        )
    }

    @Test fun gateReportShowsEveryB1AttemptAndCleanLeftoverLabel() {
        val attempts = listOf(
            PromptAttemptDiag("opencode/muse-ember-1.1-free", false, 700, "", "429 provider.free-limit retryAfterMs=1000", PromptFailureKind.AUTH_OR_LIMIT),
            PromptAttemptDiag("opencode/deepseek-v4.1-flash-free", true, 900, "NUSA_OPENCODE_OK", null, PromptFailureKind.NONE),
        )
        val free = PromptDiagResult(
            gate = "B1", title = "Free model", model = "opencode/deepseek-v4.1-flash-free", ok = true,
            stopReason = "end_turn", elapsedMs = 900, firstUpdateMs = 5, updateCount = 2,
            text = "NUSA_OPENCODE_OK", errorText = null, failureKind = PromptFailureKind.NONE,
            permissionRequestsCancelled = 0, malformedLines = 0, sessionId = "s1",
            rssProbeAvailable = true, rssMaxKb = 1000, rssLastKb = 900, attempts = attempts,
        )
        val stop = StopDiag(true, 0, true, false, 100, true, 0, true, "none")
        val report = OpenCodeGateReport.render(gateData(freePrompt = free, stop = stop)) { it }
        assertTrue(report.contains("GATE B1 — FREE MODEL ROTATION"))
        assertTrue(report.contains("attempts (2, in rotation order)"))
        assertTrue(report.contains("opencode/muse-ember-1.1-free: FAILED (AUTH_OR_LIMIT)"))
        assertTrue(report.contains("opencode/deepseek-v4.1-flash-free: REAL TEXT"))
        assertTrue(report.contains("leftover=NONE"))
        assertFalse(report.contains("leftover=YES"))
    }

    @Test fun planRecordsPrototypeProcReleaseBlocker() {
        assertTrue("plan doc missing: ${planFile.absolutePath}", planFile.isFile)
        val text = planFile.readText()
        assertTrue(text.contains("PROTOTYPE-ONLY RELEASE BLOCKER"))
        assertTrue(text.contains("minimal synthetic `/proc` allowlist"))
        assertTrue(text.contains("merge to `main`"))
        assertTrue(text.contains("ls -1 /proc"))
    }
}
