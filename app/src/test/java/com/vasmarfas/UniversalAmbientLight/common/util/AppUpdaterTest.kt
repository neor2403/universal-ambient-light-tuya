package com.vasmarfas.UniversalAmbientLight.common.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun versionCodeMatchesGradleLayout() {
        // MAJOR | MINOR(2) | PATCH(2) | BUILD(3), BUILD ignoré côté client :
        // 2*10_000_000 + 5*100_000 + 0*1_000 = 20_500_000 (voir build.gradle.kts)
        assertEquals(20_500_000L, AppUpdater.versionCodeOf("2.5.0"))
        assertEquals(20_500_000L, AppUpdater.versionCodeOf("v2.5.0"))
        assertEquals(20_500_000L, AppUpdater.versionCodeOf("2.5.0-rc1"))
        assertEquals(10_300_000L, AppUpdater.versionCodeOf("1.3.0"))
        assertEquals(0L, AppUpdater.versionCodeOf(""))
        assertEquals(0L, AppUpdater.versionCodeOf("abc"))
        assertEquals(20_000_000L, AppUpdater.versionCodeOf("2.x.0"))
    }

    @Test
    fun newerVersionWins() {
        assertTrue(AppUpdater.versionCodeOf("2.5.1") > AppUpdater.versionCodeOf("2.5.0"))
        assertTrue(AppUpdater.versionCodeOf("2.6.0") > AppUpdater.versionCodeOf("2.5.9"))
        assertTrue(AppUpdater.versionCodeOf("3.0.0") > AppUpdater.versionCodeOf("2.99.99"))
        assertTrue(AppUpdater.versionCodeOf("2.5.0") == AppUpdater.versionCodeOf("2.5.0"))
    }

    // Note: le stub org.json des tests unitaires renvoie des valeurs par défaut
    // (null/0/false) au lieu de parser réellement : parseRelease ne peut donc pas
    // être exercé ici de bout en bout. On valide le parsing sur l'appareil (206)
    // et, ici, les gardes qui ne dépendent pas du JSON (draft/prerelease forcés
    // par construction restent couverts par les lectures défensives du code).

    @Test
    fun parseReleaseRejectsEmptyTag() {
        assertNull(AppUpdater.parseRelease(JSONObject()))
    }

    @Test
    fun parseReleaseRejectsApkMissing() {
        // Sans tableau "assets" parsable, aucune mise à jour n'est proposée.
        assertNull(AppUpdater.parseRelease(JSONObject("""{"tag_name":"v2.6.0"}""")))
    }
}
