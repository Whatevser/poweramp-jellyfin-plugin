package com.powerfin.bridge.oem

import com.powerfin.bridge.oem.OemBatterySettingsHelper.OemFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OemBatterySettingsHelperTest {

    @Test
    fun detectsNubiaRedMagicAndChineseOemsAccurately() {
        assertEquals(OemFamily.NUBIA_REDMAGIC, OemBatterySettingsHelper.detectOem("nubia", "nubia", "NX769J"))
        assertEquals(OemFamily.NUBIA_REDMAGIC, OemBatterySettingsHelper.detectOem("ZTE", "REDMAGIC", "NX729J"))
        assertEquals(OemFamily.NUBIA_REDMAGIC, OemBatterySettingsHelper.detectOem("ZTE", "ZTE", "ZTE A2024"))
        assertEquals(OemFamily.XIAOMI, OemBatterySettingsHelper.detectOem("Xiaomi", "Redmi", "23113RKC6C"))
        assertEquals(OemFamily.XIAOMI, OemBatterySettingsHelper.detectOem("Xiaomi", "POCO", "23049PCD8G"))
        assertEquals(OemFamily.HONOR, OemBatterySettingsHelper.detectOem("HONOR", "HONOR", "BVL-AN16"))
        assertEquals(OemFamily.HUAWEI, OemBatterySettingsHelper.detectOem("HUAWEI", "HUAWEI", "ALN-AL00"))
        assertEquals(OemFamily.OPPO_REALME_ONEPLUS, OemBatterySettingsHelper.detectOem("OnePlus", "OnePlus", "PJD110"))
        assertEquals(OemFamily.OPPO_REALME_ONEPLUS, OemBatterySettingsHelper.detectOem("OPPO", "realme", "RMX3800"))
        assertEquals(OemFamily.VIVO_IQOO, OemBatterySettingsHelper.detectOem("vivo", "iQOO", "V2324A"))
        assertEquals(OemFamily.MEIZU, OemBatterySettingsHelper.detectOem("meizu", "meizu", "M468Q"))
        assertEquals(OemFamily.SAMSUNG, OemBatterySettingsHelper.detectOem("samsung", "samsung", "SM-S9280"))
        assertEquals(OemFamily.LENOVO_MOTOROLA, OemBatterySettingsHelper.detectOem("Lenovo", "Lenovo", "TB371FC"))
        assertEquals(OemFamily.GENERIC, OemBatterySettingsHelper.detectOem("Google", "google", "Pixel 9"))
    }

    @Test
    fun allRecognizedOemsHaveCandidatePowerTargets() {
        for (oem in OemFamily.entries) {
            if (oem != OemFamily.GENERIC) {
                assertTrue(
                    "Expected OEM power targets for $oem",
                    OemBatterySettingsHelper.candidateTargetsFor(oem).isNotEmpty()
                )
            }
        }
    }
}
