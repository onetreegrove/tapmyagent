package com.tapmyagent.android.ui.ratelimits

import com.tapmyagent.android.data.remote.AccountFeatureMapper
import com.tapmyagent.android.domain.EngineCapabilities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DesktopQuotaTest {
    private val snapshot = AccountFeatureMapper.desktopQuota(Json.parseToJsonElement("""
        {"updatedAt":1798525433,"rateLimitsByLimitId":{
          "agy:Gemini Models":{"limitName":"Gemini Models",
            "primary":{"usedPercent":10.32,"windowDurationMins":10080,"resetsAt":1798543485},
            "secondary":{"usedPercent":6.57,"windowDurationMins":300}},
          "agy:Claude and GPT models":{"limitName":"Claude and GPT models",
            "primary":{"usedPercent":0,"windowDurationMins":10080}}},
         "history":{"dailyUsageBuckets":[{"startDate":"2026-12-29","tokens":42}],"partial":true}}
    """).jsonObject)

    @Test fun weeklyRingAndWindowOrderAreIndependentOfCodex() {
        assertNull(snapshot.limits.codexWindows())
        val gemini = snapshot.limits.desktopGroups().first()
        assertEquals(listOf("周限额", "5 小时"), gemini.all.map { it.label })
        assertEquals("周", gemini.featured.indicatorLabel)
        assertEquals(89.68, gemini.featured.window.remainingPercent(), .001)
        assertEquals(1798543485L, gemini.featured.window.resetsAt)
        assertNull(snapshot.limits.resetCredits)
    }

    @Test fun choosesCurrentFamilyAndAllowsExplicitOverride() {
        val groups = snapshot.limits.desktopGroups()
        assertEquals("Gemini", groups.selectGroup(null, "flash_lite")?.groupLabel)
        assertEquals("Claude / GPT", groups.selectGroup(null, "claude-sonnet")?.groupLabel)
        assertEquals("Gemini", groups.selectGroup(groups.first().limit.id, "gpt")?.groupLabel)
        assertEquals("Claude / GPT", groups.selectGroup("removed", "gpt")?.groupLabel)
        assertNull(groups.last().featured.window.resetsAt)
    }

    @Test fun onlyPresentBucketsAreShown() {
        val q = AccountFeatureMapper.desktopQuota(Json.parseToJsonElement("""
          {"updatedAt":101,"rateLimitsByLimitId":{"agy:x":{"limitName":"x","secondary":{"usedPercent":100,"windowDurationMins":300}}}}
        """).jsonObject)
        val group = q.limits.desktopGroups().single()
        assertEquals("5 小时", group.featured.label)
        assertEquals(0.0, group.featured.window.remainingPercent(), .001)
        assertNull(q.usage)
        assertEquals(42L, snapshot.usage?.dailyBuckets?.single()?.tokens)
        assertTrue(snapshot.partial)
        assertEquals(1798525433L, snapshot.updatedAt)
    }

    @Test fun quotaOnlyDoesNotEnableAccountManagement() {
        val caps = EngineCapabilities(setOf("desktop.quota"))
        assertTrue(caps.showsQuota)
        assertTrue(caps.supportsRequest("desktop/quota"))
        assertFalse(caps.account)
        assertFalse(caps.supportsRequest("account/read"))
        assertFalse(EngineCapabilities().supportsRequest("desktop/quota"))
    }
}
