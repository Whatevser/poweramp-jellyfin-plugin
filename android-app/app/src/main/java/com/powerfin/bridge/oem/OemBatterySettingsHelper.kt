package com.powerfin.bridge.oem

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * EXPERIMENTAL / ISOLATED MODULE:
 * Detects the device manufacturer/brand (including Nubia, RedMagic, ZTE, Xiaomi/HyperOS,
 * Huawei, Honor, OPPO/OnePlus/Realme, Vivo/iQOO, Meizu, Samsung CN/Global, Lenovo/ZUI, ASUS,
 * and Transsion) and attempts to open the OEM's app-specific power/autostart/secondary-launch
 * settings menu for Powerfin, falling back cleanly to Android's App Info screen.
 *
 * Designed to stay completely decoupled from core Powerfin code: to remove this experiment,
 * delete this file (and its unit test) and remove the single button hook in MainActivity.kt.
 */
object OemBatterySettingsHelper {

    enum class OemFamily(val displayName: String, val guidance: String) {
        NUBIA_REDMAGIC(
            displayName = "Nubia / RedMagic",
            guidance = "Allow Background running, Auto-start, and Secondary launch (launch other apps) for Powerfin."
        ),
        XIAOMI(
            displayName = "Xiaomi / HyperOS",
            guidance = "Set Battery saver to 'No restrictions' and enable Autostart for Powerfin."
        ),
        HUAWEI(
            displayName = "Huawei",
            guidance = "Disable 'Manage automatically' for Powerfin and allow Auto-launch, Secondary launch, and Run in background."
        ),
        HONOR(
            displayName = "Honor",
            guidance = "Disable 'Manage automatically' for Powerfin and allow Auto-launch, Secondary launch, and Run in background."
        ),
        OPPO_REALME_ONEPLUS(
            displayName = "OPPO / OnePlus / Realme",
            guidance = "Allow background activity, Auto-launch, and Associated/Secondary launch for Powerfin."
        ),
        VIVO_IQOO(
            displayName = "Vivo / iQOO",
            guidance = "Enable 'High background power consumption', Autostart, and Associated startup for Powerfin."
        ),
        MEIZU(
            displayName = "Meizu / Flyme",
            guidance = "Allow Powerfin to keep running in the background and enable Autostart."
        ),
        SAMSUNG(
            displayName = "Samsung",
            guidance = "Set Battery to 'Unrestricted' and ensure Powerfin is not in Sleeping / Deep sleeping apps."
        ),
        ASUS(
            displayName = "ASUS",
            guidance = "Allow Auto-start and disable power-saving restrictions for Powerfin."
        ),
        LENOVO_MOTOROLA(
            displayName = "Lenovo / Motorola",
            guidance = "Allow Auto-start and unrestricted background battery usage for Powerfin."
        ),
        TRANSSION(
            displayName = "Tecno / Infinix",
            guidance = "Enable Auto-start and unrestricted background execution for Powerfin."
        ),
        GENERIC(
            displayName = "Android",
            guidance = "Open Battery -> Unrestricted so Android does not restrict background streaming or caching."
        )
    }

    data class OemTargetSpec(
        val label: String,
        val packageName: String,
        val activityClass: String,
        val passAppPackageExtras: Boolean = false
    )

    data class OemLaunchResult(
        val oem: OemFamily,
        val openedTarget: String,
        val usedFallback: Boolean,
        val message: String
    )

    fun detectCurrentOem(): OemFamily = detectOem(
        manufacturer = Build.MANUFACTURER.orEmpty(),
        brand = Build.BRAND.orEmpty(),
        model = Build.MODEL.orEmpty()
    )

    internal fun detectOem(manufacturer: String, brand: String, model: String): OemFamily {
        val mfg = manufacturer.trim().lowercase()
        val br = brand.trim().lowercase()
        val mdl = model.trim().lowercase()
        val combined = "$mfg $br $mdl"

        return when {
            "nubia" in combined || "redmagic" in combined || "red magic" in combined ||
                mfg == "zte" || br == "zte" || mdl.startsWith("nx7") || mdl.startsWith("nx6") ->
                OemFamily.NUBIA_REDMAGIC

            "xiaomi" in combined || "redmi" in combined || "poco" in combined || "blackshark" in combined ->
                OemFamily.XIAOMI

            "honor" in combined || "hihonor" in combined ->
                OemFamily.HONOR

            "huawei" in combined ->
                OemFamily.HUAWEI

            "oppo" in combined || "realme" in combined || "oneplus" in combined ->
                OemFamily.OPPO_REALME_ONEPLUS

            "vivo" in combined || "iqoo" in combined ->
                OemFamily.VIVO_IQOO

            "meizu" in combined ->
                OemFamily.MEIZU

            "samsung" in combined ->
                OemFamily.SAMSUNG

            "asus" in combined ->
                OemFamily.ASUS

            "lenovo" in combined || "motorola" in combined || "zuk" in combined ->
                OemFamily.LENOVO_MOTOROLA

            "tecno" in combined || "infinix" in combined || "itel" in combined || "transsion" in combined ->
                OemFamily.TRANSSION

            else -> OemFamily.GENERIC
        }
    }

    internal fun candidateTargetsFor(oem: OemFamily): List<OemTargetSpec> = when (oem) {
        OemFamily.NUBIA_REDMAGIC -> listOf(
            // App-specific power detail activities on Nubia / RedMagic / ZTE MyOS (if exported)
            OemTargetSpec("Nubia App Power", "cn.nubia.neopower", "cn.nubia.neopower.AppPowerDetailActivity", passAppPackageExtras = true),
            OemTargetSpec("ZTE App Power", "com.zte.heartyservice", "com.zte.heartyservice.setting.AppPowerDetailActivity", passAppPackageExtras = true),
            // ZTE / RedMagic OS / MyOS background, autostart & secondary-launch managers
            OemTargetSpec("RedMagic/ZTE Auto-Run", "com.zte.heartyservice", "com.zte.heartyservice.autorun.AppAutoRunManager", passAppPackageExtras = true),
            OemTargetSpec("RedMagic/ZTE Background Protection", "com.zte.heartyservice", "com.zte.heartyservice.setting.ClearAppSettingsActivity", passAppPackageExtras = true),
            // Nubia UI Security Center paths (CN & Global builds)
            OemTargetSpec("Nubia Self-Start", "cn.nubia.security2", "cn.nubia.security.appmanage.selfstart.ui.SelfStartActivity", passAppPackageExtras = true),
            OemTargetSpec("Nubia Auto-Start", "cn.nubia.security2", "cn.nubia.security.appmanage.ui.AutoStartActivity", passAppPackageExtras = true),
            OemTargetSpec("Nubia Power Manager", "cn.nubia.security2", "cn.nubia.security.powermanage.ui.PowerManageActivity", passAppPackageExtras = true),
            OemTargetSpec("Nubia NeoPower", "cn.nubia.neopower", "cn.nubia.neopower.PowerManageActivity", passAppPackageExtras = true),
            // Modern Android 12-15 per-app Battery page in System Settings (hosts 3 toggles on newer MyOS/RedMagic OS)
            OemTargetSpec("App Battery Settings", "com.android.settings", "com.android.settings.Settings\$AppBatterySettingsActivity", passAppPackageExtras = true)
        )

        OemFamily.XIAOMI -> listOf(
            // App-specific MIUI / HyperOS battery saver configuration for Powerfin
            OemTargetSpec("MIUI/HyperOS App Battery", "com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity", passAppPackageExtras = true),
            OemTargetSpec("MIUI/HyperOS Autostart", "com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity", passAppPackageExtras = true),
            OemTargetSpec("MIUI/HyperOS Power Settings", "com.miui.securitycenter", "com.miui.powercenter.PowerSettings")
        )

        OemFamily.HONOR -> listOf(
            OemTargetSpec("Honor App Launch", "com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity", passAppPackageExtras = true),
            OemTargetSpec("Honor Power Manager", "com.hihonor.systemmanager", "com.hihonor.systemmanager.power.ui.HwPowerManagerActivity"),
            OemTargetSpec("Honor Protected Apps", "com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity"),
            // Legacy Honor devices built on Huawei system manager
            OemTargetSpec("App Launch (Legacy)", "com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        )

        OemFamily.HUAWEI -> listOf(
            OemTargetSpec("Huawei App Launch", "com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity", passAppPackageExtras = true),
            OemTargetSpec("Huawei Startup Control", "com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            OemTargetSpec("Huawei Protected Apps", "com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
        )

        OemFamily.OPPO_REALME_ONEPLUS -> listOf(
            OemTargetSpec("ColorOS/Oplus App Power", "com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerControlActivity", passAppPackageExtras = true),
            OemTargetSpec("ColorOS App Power", "com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerControlActivity", passAppPackageExtras = true),
            OemTargetSpec("ColorOS/Oplus Startup", "com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            OemTargetSpec("ColorOS Startup", "com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            OemTargetSpec("ColorOS Startup (Alt)", "com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            OemTargetSpec("OnePlus Chain Launch", "com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
        )

        OemFamily.VIVO_IQOO -> listOf(
            OemTargetSpec("OriginOS Background Power", "com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity", passAppPackageExtras = true),
            OemTargetSpec("Vivo Background Startup", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity", passAppPackageExtras = true),
            OemTargetSpec("iQOO Background Startup", "com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            OemTargetSpec("iQOO Whitelist", "com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        )

        OemFamily.MEIZU -> listOf(
            OemTargetSpec("Flyme App Power", "com.meizu.safe", "com.meizu.safe.powerui.AppPowerManagerActivity", passAppPackageExtras = true),
            OemTargetSpec("Flyme Smart Background", "com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity", passAppPackageExtras = true)
        )

        OemFamily.SAMSUNG -> listOf(
            OemTargetSpec("Samsung Battery (CN)", "com.samsung.android.sm_cn", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            OemTargetSpec("Samsung Battery", "com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            OemTargetSpec("Samsung Battery (Alt)", "com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")
        )

        OemFamily.ASUS -> listOf(
            OemTargetSpec("ASUS Auto-Start", "com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
            OemTargetSpec("ASUS Power Saver", "com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings")
        )

        OemFamily.LENOVO_MOTOROLA -> listOf(
            OemTargetSpec("ZUI Auto-Start", "com.zui.safecenter", "com.lenovo.performancecenter.performance.BootSpeedActivity"),
            OemTargetSpec("Lenovo Power", "com.lenovo.powersetting", "com.lenovo.powersetting.ui.Settings\$HighPowerApplicationsActivity")
        )

        OemFamily.TRANSSION -> listOf(
            OemTargetSpec("Phone Master Auto-Start", "com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity")
        )

        OemFamily.GENERIC -> emptyList()
    }

    /**
     * Tries the detected OEM's app-specific / power management screens in priority order.
     * Note: On Android 11+, we attempt startActivity() directly inside try/catch rather than
     * gating on resolveActivity(), because package visibility hides OEM system packages from
     * resolveActivity() even when the activity is exported and launchable.
     * Always falls back safely to Powerfin's Android App Info screen.
     */
    fun openAppPowerSettings(context: Context): OemLaunchResult {
        val oem = detectCurrentOem()
        val appPkg = context.packageName
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault("Powerfin")

        for (target in candidateTargetsFor(oem)) {
            val intent = Intent().apply {
                component = ComponentName(target.packageName, target.activityClass)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (target.passAppPackageExtras) {
                    putExtra("package_name", appPkg)
                    putExtra("package_label", appLabel)
                    putExtra("packageName", appPkg)
                    putExtra("app_package", appPkg)
                    putExtra("extra_pkgname", appPkg)
                    putExtra(Intent.EXTRA_PACKAGE_NAME, appPkg)
                }
            }

            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)

            if (launched) {
                return OemLaunchResult(
                    oem = oem,
                    openedTarget = target.label,
                    usedFallback = false,
                    message = "Opened ${target.label} (${oem.displayName}). ${oem.guidance}"
                )
            }
        }

        // Safe per-app fallback: Android's App Info screen for Powerfin (Battery / Power menu is 1 tap away)
        val appDetailsOpened = runCatching {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", appPkg, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(detailsIntent)
            true
        }.getOrDefault(false)

        if (appDetailsOpened) {
            return OemLaunchResult(
                oem = oem,
                openedTarget = "Powerfin App Info",
                usedFallback = true,
                message = "Opened Powerfin App Info (${oem.displayName} direct shortcut unavailable on this ROM). Open Battery/Power: ${oem.guidance}"
            )
        }

        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        return OemLaunchResult(
            oem = oem,
            openedTarget = "Battery Optimization Settings",
            usedFallback = true,
            message = "Opened system Battery settings. ${oem.guidance}"
        )
    }
}
