package com.tablemaster25.app

import com.tablemaster25.app.domain.model.SpokenNumberParser
import com.tablemaster25.app.unlock.AppMonitorService
import org.junit.Assert.*
import org.junit.Test

class SpokenNumberParserAndUnlockSafetyTest {

    @Test
    fun spokenQuestionFormatsCorrectly() {
        assertEquals(
            "What is twenty three multiplied by seven?",
            SpokenNumberParser.formatQuestionForSpeech(23, 7)
        )
    }

    @Test
    fun parsesSpokenWordsAndDigits() {
        assertEquals(161, SpokenNumberParser.parseSpokenAnswer("one hundred sixty-one"))
        assertEquals(161, SpokenNumberParser.parseSpokenAnswer("161"))
        assertEquals(144, SpokenNumberParser.parseSpokenAnswer("a hundred and forty four"))
        assertEquals(48, SpokenNumberParser.parseSpokenAnswer("forty eight"))
        assertEquals(200, SpokenNumberParser.parseSpokenAnswer("two hundred"))
        assertNull(SpokenNumberParser.parseSpokenAnswer("hello robot"))
    }

    @Test
    fun appMonitorNeverBlocksEmergencyOrSystemPackages() {
        val self = "com.tablemaster25.app"
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage("com.android.dialer", self))
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage("com.google.android.dialer", self))
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage("com.android.server.telecom", self))
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage("com.android.settings", self))
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage("com.android.systemui", self))
        assertTrue(AppMonitorService.isSystemOrEmergencyPackage(self, self))
        assertFalse(AppMonitorService.isSystemOrEmergencyPackage("com.google.android.youtube", self))
    }
}
