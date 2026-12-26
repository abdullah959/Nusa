package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.ModelRole
import org.junit.Assert.*
import org.junit.Test

class RoleDependencyTest {
    @Test fun pruningMainClearsFollowerChainsEvenIfBackupsStillExist() {
        val roles = RoleChoices(main = "gone", vision = RoleChoice.SameAsMain,
            visionFallbacks = listOf("backup"), lightFallbacks = listOf("backup"))
        val next = roles.keepOnly(setOf("backup"))
        assertTrue(next.visionFallbacks.isEmpty())
        assertTrue(next.lightFallbacks.isEmpty())
    }

    @Test fun changingMainInvalidatesFollowersOnly() {
        val roles = RoleChoices(main = "old", vision = RoleChoice.Model("eyes"),
            visionFallbacks = listOf("v"), lightFallbacks = listOf("l"),
            reasoningEfforts = ModelRole.entries.associateWith { "high" })
        val next = roles.with(ModelRole.Main, RoleChoice.Model("new"))!!
        assertTrue(next.lightFallbacks.isEmpty())
        assertNull(next.reasoningEfforts[ModelRole.Light])
        assertEquals(listOf("v"), next.visionFallbacks)
        assertTrue(next.with(ModelRole.Vision, RoleChoice.Off)!!.visionFallbacks.isEmpty())
    }
}
