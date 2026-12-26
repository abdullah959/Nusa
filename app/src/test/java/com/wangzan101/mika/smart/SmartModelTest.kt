package com.wangzan101.mika.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartModelTest {

    @Test fun upgradingDoesNotSelectASavedCustomProviderOverFree() {
        assertFalse(SmartModelConfig().legacyCustom(true))
        val legacy = SmartModelConfig(SmartModelSource.ChatMain)
        assertFalse(legacy.legacyCustom(false))
        assertTrue(legacy.legacyCustom(true))
    }

    @Test fun defaultPrefersOpenCodeFreeWithBigPickle() {
        val config = SmartModelConfig()
        assertEquals(SmartModelSource.OpenCodeFree, config.source)
        assertEquals("opencode/big-pickle", config.openCodeModelId)
        assertEquals("opencode/big-pickle", config.openCodeModel(null))
    }

    @Test fun sourceParseRoundTripsAndFallsBackToFree() {
        for (source in SmartModelSource.entries) {
            assertEquals(source, SmartModelSource.parse(source.storageValue))
        }
        assertEquals(SmartModelSource.OpenCodeFree, SmartModelSource.parse(null))
        assertEquals(SmartModelSource.OpenCodeFree, SmartModelSource.parse("something-else"))
        assertEquals(SmartModelSource.ChatMain, SmartModelSource.parse(" CHAT_MAIN "))
    }

    @Test fun freeModelCatalogIsWellFormedAndContainsDefault() {
        assertTrue(OpenCodeFreeModels.all.isNotEmpty())
        assertEquals(OpenCodeFreeModels.all.size, OpenCodeFreeModels.all.map { it.id }.toSet().size)
        assertTrue(OpenCodeFreeModels.all.any { it.id == OpenCodeFreeModels.DEFAULT_ID })
        assertTrue(OpenCodeFreeModels.all.all { it.id.startsWith("opencode/") && it.label.isNotBlank() })
        assertTrue(OpenCodeFreeModels.all.any { it.id == "opencode/deepseek-v4.1-flash-free" })
        assertTrue(OpenCodeFreeModels.all.any { it.id == "opencode/nemotron-3.5-lightning-free" })
    }

    @Test fun labelAndNormalizeHandleKnownUnknownAndBlankIds() {
        assertEquals("Big Pickle", OpenCodeFreeModels.label("opencode/big-pickle"))
        assertEquals("opencode/future-model", OpenCodeFreeModels.label("opencode/future-model"))
        assertEquals("Big Pickle", OpenCodeFreeModels.label(null))
        assertEquals(OpenCodeFreeModels.DEFAULT_ID, OpenCodeFreeModels.normalizeId("  "))
        assertEquals("opencode/future-model", OpenCodeFreeModels.normalizeId(" opencode/future-model "))
    }

    @Test fun chatMainSourceResolvesFromChatModelOnly() {
        val config = SmartModelConfig(source = SmartModelSource.ChatMain)
        assertNull(config.openCodeModel(null))
        assertNull(config.openCodeModel("   "))
        // When the runtime maps Nusa's config, it passes the resulting OpenCode id here.
        assertEquals("my-provider/my-model", config.openCodeModel("my-provider/my-model"))
    }

    @Test fun freeSourceUsesSelectedFreeModelEvenWhenChatModelExists() {
        val config = SmartModelConfig(source = SmartModelSource.OpenCodeFree, openCodeModelId = "opencode/iceman-free")
        assertEquals("opencode/iceman-free", config.openCodeModel("my-provider/my-model"))
        assertFalse(config.openCodeModel("my-provider/my-model") == "opencode/big-pickle")
    }

    @Test fun freeCatalogHasNoChinese() {
        val cjk = Regex("[\\u4e00-\\u9fff]")
        assertFalse(OpenCodeFreeModels.all.any { cjk.containsMatchIn(it.label) || cjk.containsMatchIn(it.id) })
    }
}
