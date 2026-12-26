package com.wangzan101.mika.smart.engine

import com.wangzan101.mika.core.agent.EngineStep
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class EngineFinalTest {
    @Test fun groupingLabelsUseToolKindsAndHonestCounts() {
        val steps = listOf(
            EngineStep("a", "Edit", kind = "edit", detail = "src/A.kt"),
            EngineStep("b", "Shell", kind = "shell"),
            EngineStep("c", "Web", kind = "web_search"),
        )
        assertEquals("Edit File", EngineStepGrouping.displayName(steps[0]))
        assertEquals(3, EngineStepGrouping.groups(steps).sumOf { it.steps.size })
        assertTrue(EngineStepGrouping.summary(steps, false).contains("Changed 1 file"))
        assertTrue(EngineStepGrouping.summary(steps, false).contains("Ran 1 command"))
    }

    @Test fun oldEngineStepJsonUsesAddedDefaults() {
        val step = Json.decodeFromString<EngineStep>("""{"callId":"c","title":"Shell"}""")
        assertEquals("c", step.callId)
        assertFalse(step.failed)
        assertNull(step.toolName)
        assertNull(step.outputPreview)
    }

    @Test fun temporaryConversationNeverPersists() {
        assertFalse(temporaryConversationIsPersistent())
    }

    @Test fun failureClassificationCoversKnownAndUnknownStops() {
        assertEquals("Model declined the request.", turnFailure("refusal", false))
        assertEquals("Engine cancelled the request.", turnFailure("cancelled", true))
        assertNotNull(turnFailure("future-stop-reason", true))
        assertNull(turnFailure("end_turn", true))
    }
}
