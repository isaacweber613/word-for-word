package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsBackupTest {
    @Test fun everyTypeSurvivesExportAndImport() {
        val values = mapOf(
            "api_key" to "sk-or-v1-test",
            "verbatim" to true,
            "shortcut_hold_ms" to 500L,
            "acc_setup_phase" to 2,
            "some_float" to 1.5f,
            "known_placeholders" to setOf("a|Message", "b|Search"),
        )
        assertEquals(values, SettingsBackup.parse(SettingsBackup.export(values)))
    }

    @Test fun otherFilesAreRejected() {
        assertNull(SettingsBackup.parse("""{"settings":{}}"""))
        assertNull(SettingsBackup.parse("not json"))
    }

    @Test fun importKeepsWhatBelongsToThisPhone() {
        val prefs = MemoryPrefs(mutableMapOf(
            "api_key" to "old", "device_token" to "mine", "acc_disclosure_agreed" to true, "yiddish_install" to "my-install"))
        SettingsBackup.apply(prefs, mapOf(
            "api_key" to "new", "verbatim" to true, "device_token" to "other phone's", YiddishServer.CONSENT to true,
            "acc_disclosure_agreed" to true, "yiddish_install" to "other-install"))
        assertEquals(mapOf("api_key" to "new", "verbatim" to true, "device_token" to "mine",
            "acc_disclosure_agreed" to true, "yiddish_install" to "my-install"), prefs.all)
    }

    @Test fun importNeverBringsAnotherPhonesAgreementsOrToken() {
        val prefs = MemoryPrefs(mutableMapOf("api_key" to "old"))
        SettingsBackup.apply(prefs, mapOf("api_key" to "new", "device_token" to "other phone's",
            "acc_disclosure_agreed" to true, YiddishServer.CONSENT to true, "yiddish_install" to "other-install"))
        assertEquals(mapOf<String, Any?>("api_key" to "new"), prefs.all)
    }
}
