package dev.hyperears.settings

import java.util.HashSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleSettingsTest {
    @Test
    fun vendorApplicationIntegrationIsOptIn() {
        val defaults = ModuleSettings()

        assertEquals(MoreSettingsTarget.SYSTEM_SETTINGS, defaults.moreSettingsTarget)
        assertFalse(defaults.yieldToVendorControlApp)
        assertTrue(defaults.disabledAdapterIds.isEmpty())
    }

    @Test
    fun connectionPresentationDefaultsToSmartAndPreservesExistingSelections() {
        assertEquals(HeadsetConnectionPresentation.SMART, ModuleSettings().headsetConnectionPresentation)
        assertFalse(ModuleSettings().headsetDetailNotification)
        assertEquals(HeadsetConnectionPresentation.SMART, HeadsetConnectionPresentation.fromStoredValue(null))
        assertEquals(HeadsetConnectionPresentation.SMART, HeadsetConnectionPresentation.fromStoredValue("unknown"))
        for (stored in listOf("OFF", "SYSTEM_HINT", "BATTERY_POPUP", "SMART")) {
            assertEquals(stored, HeadsetConnectionPresentation.fromStoredValue(stored).name)
        }
    }

    @Test
    fun statusBarHeadsetIconIsOptInAndSurvivesRoundTrip() {
        assertFalse(ModuleSettings().statusBarHeadsetIcon)

        val storage = TestSharedPreferences()
        ModuleSettingsStore.save(storage, null, ModuleSettings(statusBarHeadsetIcon = true))
        assertTrue(ModuleSettingsStore.read(storage).statusBarHeadsetIcon)

        ModuleSettingsStore.save(storage, null, ModuleSettings())
        assertFalse(ModuleSettingsStore.read(storage).statusBarHeadsetIcon)
    }

    @Test
    fun statusBarIconDelayDefaultsTo3000IsClampedAndSurvivesRoundTrip() {
        assertEquals(3000, ModuleSettings().statusBarIconDelayMs)
        assertEquals(ModuleSettings.MIN_STATUS_ICON_DELAY_MS,
            ModuleSettings.clampStatusBarIconDelayMs(-1))
        assertEquals(ModuleSettings.MAX_STATUS_ICON_DELAY_MS,
            ModuleSettings.clampStatusBarIconDelayMs(999_999))
        assertEquals(5000, ModuleSettings.clampStatusBarIconDelayMs(5000))
        assertEquals(5000, ModuleSettings.clampStatusBarIconDelayMs(7000))

        val storage = TestSharedPreferences()
        ModuleSettingsStore.save(storage, null, ModuleSettings(statusBarIconDelayMs = 4500))
        assertEquals(4500, ModuleSettingsStore.read(storage).statusBarIconDelayMs)
    }

    @Test
    fun moreSettingsTargetRejectsUnknownStoredValues() {
        assertEquals(
            MoreSettingsTarget.VENDOR_APP,
            MoreSettingsTarget.fromStoredValue("VENDOR_APP"),
        )
        assertEquals(null, MoreSettingsTarget.fromStoredValue("vendor"))
        assertEquals(null, MoreSettingsTarget.fromStoredValue(null))
    }

    @Test
    fun legacyVendorBooleanMigratesToTheClosestNavigationTarget() {
        assertEquals(
            MoreSettingsTarget.VENDOR_APP,
            resolveMoreSettingsTarget(storedValue = null, legacyPreferVendorApp = true),
        )
        assertEquals(
            MoreSettingsTarget.SYSTEM_SETTINGS,
            resolveMoreSettingsTarget(storedValue = null, legacyPreferVendorApp = false),
        )
        assertEquals(
            MoreSettingsTarget.HYPEREARS,
            resolveMoreSettingsTarget(
                storedValue = "HYPEREARS",
                legacyPreferVendorApp = true,
            ),
        )
    }

    @Test
    fun remotePreferenceSetsAlwaysUseAPlatformCollection() {
        val empty = emptySet<String>().toRemotePreferencesSet()
        val populated = setOf("vivo-family", "vivo-tws-air3-pro").toRemotePreferencesSet()

        assertEquals(HashSet::class.java, empty.javaClass)
        assertEquals(HashSet::class.java, populated.javaClass)
        assertTrue(empty.isEmpty())
        assertEquals(setOf("vivo-family", "vivo-tws-air3-pro"), populated)
    }
}
