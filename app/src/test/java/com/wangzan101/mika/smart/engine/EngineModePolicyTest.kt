package com.wangzan101.mika.smart.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineModePolicyTest {
    @Test
    fun planDeniesEditExecutePhoneAndUnknown() {
        assertEquals(EngineDecision.Deny, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Edit))
        assertEquals(EngineDecision.Deny, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Execute))
        assertEquals(EngineDecision.Deny, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Phone))
        assertEquals(EngineDecision.Deny, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Other))
    }

    @Test
    fun planAllowsReadAndNetwork() {
        assertEquals(EngineDecision.Allow, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Read))
        assertEquals(EngineDecision.Allow, EngineModePolicy.decide(EngineMode.Plan, EngineAction.Network))
    }

    @Test
    fun codeAllowsEditAndExecuteButNotPhone() {
        assertEquals(EngineDecision.Allow, EngineModePolicy.decide(EngineMode.Code, EngineAction.Edit))
        assertEquals(EngineDecision.Allow, EngineModePolicy.decide(EngineMode.Code, EngineAction.Execute))
        assertEquals(EngineDecision.Deny, EngineModePolicy.decide(EngineMode.Code, EngineAction.Phone))
    }

    @Test
    fun classifyUsesAcpKindFirst() {
        assertEquals(EngineAction.Edit, EngineModePolicy.classify("edit", "anything"))
        assertEquals(EngineAction.Execute, EngineModePolicy.classify("execute", "anything"))
        assertEquals(EngineAction.Read, EngineModePolicy.classify("search", "anything"))
        assertEquals(EngineAction.Phone, EngineModePolicy.classify(null, "phone_launch_app"))
        assertEquals(EngineAction.Other, EngineModePolicy.classify("mystery", "mystery"))
    }

    @Test
    fun modeParseDefaultsToCode() {
        assertEquals(EngineMode.Plan, EngineMode.parse("plan"))
        assertEquals(EngineMode.Code, EngineMode.parse("code"))
        assertEquals(EngineMode.Code, EngineMode.parse(null))
        assertEquals(EngineMode.Code, EngineMode.parse("smart"))
    }
}
