package com.wangzan101.mika.chat.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThinkingPillTest {
    @Test fun rowOnlyShowsAdvertisedThinkingChoices() {
        assertNull(engineThinkingLabel(emptyList(), "high"))
        assertEquals("Thinking", engineThinkingLabel(listOf("on", "off"), "high"))
        assertEquals("Thinking · high", engineThinkingLabel(listOf("low", "high"), "high"))
    }
}
