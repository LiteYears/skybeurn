package de.baumann.browser.ai.shizuku

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.DeviceActionExecutor
import de.baumann.browser.ai.DeviceCapability
import de.baumann.browser.ai.DeviceCapabilityPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Concrete executor for typed, allow-listed Android device capabilities.
 *
 * Security invariants:
 * - Never exposes arbitrary shell command execution or deprecated process APIs.
 * - Verifies live Shizuku Binder access and UID privilege level without assuming root.
 * - Uses Android public system APIs scoped strictly to allow-listed operations.
 */
class ShizukuDeviceAgent(
    private val context: Context,
    private val shizuku: ShizukuConnection
) : DeviceActionExecutor {

    override suspend fun execute(action: AgentAction.Device): ActionResult =
        withContext(Dispatchers.IO) {
            if (!shizuku.hasGrantedAccess()) {
                return@withContext ActionResult.NeedsShizukuPermission
            }
            when (action.capability) {
                DeviceCapability.LIST_LAUNCHABLE_APPS -> listLaunchableApps()
                DeviceCapability.GET_PACKAGE_DETAILS -> getPackageDetails(action.arguments["package"].orEmpty())
                DeviceCapability.OPEN_INSTALLED_APP -> openInstalledApp(action.arguments["package"].orEmpty())
                DeviceCapability.READ_DEVICE_SETTINGS -> readDeviceSettings(action.arguments["key"])
                DeviceCapability.GET_DEVICE_INFO -> getDeviceInfo()
                DeviceCapability.CHANGE_APPROVED_SETTING -> changeApprovedSetting(
                    key = action.arguments["key"].orEmpty(),
                    value = action.arguments["value"].orEmpty()
                )
            }
        }

    private fun listLaunchableApps(): ActionResult {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

        val apps = resolved
            .map { info ->
                val label = info.loadLabel(pm)?.toString().orEmpty().ifBlank { info.activityInfo.packageName }
                label to info.activityInfo.packageName
            }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }

        val preview = apps.take(40).joinToString("; ") { "${it.first} (${it.second})" }
        val extra = if (apps.size > 40) " ... (+${apps.size - 40} more)" else ""
        return ActionResult.Success(
            summary = "Found ${apps.size} launchable apps: $preview$extra",
            data = mapOf(
                "count" to apps.size.toString(),
                "privilege" to shizuku.privilegeLevel().name
            )
        )
    }

    private fun getPackageDetails(packageName: String): ActionResult {
        val pm = context.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
        }.getOrNull() ?: return ActionResult.Failed("Package '$packageName' not found or not visible")

        val appInfo = info.applicationInfo
        val label = appInfo?.let { pm.getApplicationLabel(it)?.toString() }.orEmpty().ifBlank { packageName }
        val versionName = info.versionName ?: "unknown"
        val versionCode = info.longVersionCode
        val enabled = appInfo?.enabled ?: false

        return ActionResult.Success(
            summary = "$label ($packageName) v$versionName (code=$versionCode, enabled=$enabled)",
            data = mapOf(
                "package" to packageName,
                "label" to label,
                "versionName" to versionName,
                "versionCode" to versionCode.toString(),
                "enabled" to enabled.toString()
            )
        )
    }

    private fun openInstalledApp(packageName: String): ActionResult {
        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(packageName)
            ?: return ActionResult.Failed("App '$packageName' has no launchable activity or is not installed")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            ActionResult.Success(
                summary = "Launched app '$packageName'",
                data = mapOf("package" to packageName, "launched" to "true")
            )
        }.getOrElse { err ->
            ActionResult.Failed("Failed to launch '$packageName': ${err.message ?: "unknown error"}")
        }
    }

    private fun readDeviceSettings(requestedKey: String?): ActionResult {
        val keys = if (!requestedKey.isNullOrBlank()) {
            listOf(requestedKey.trim())
        } else {
            DeviceCapabilityPolicy.readableSettingsAllowList.toList().sorted()
        }
        val values = linkedMapOf<String, String>()
        val cr = context.contentResolver
        keys.forEach { key ->
            val v = when (key) {
                "screen_brightness",
                "screen_off_timeout",
                "accelerometer_rotation",
                "font_scale" -> Settings.System.getString(cr, key)
                "stay_on_while_plugged_in",
                "animator_duration_scale",
                "airplane_mode_on",
                "wifi_on" -> Settings.Global.getString(cr, key)
                else -> null
            }
            values[key] = v ?: "unavailable"
        }
        val summary = values.entries.joinToString(", ") { "${it.key}=${it.value}" }
        return ActionResult.Success(
            summary = "Device settings: $summary",
            data = values
        )
    }

    private fun getDeviceInfo(): ActionResult {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val networkType = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }

        val uid = shizuku.uid()
        val privilege = shizuku.privilegeLevel().name
        val summary = "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | " +
            "Battery $batteryPct%${if (charging) " (charging)" else ""} | Net: $networkType | Shizuku: $privilege (uid=$uid)"

        return ActionResult.Success(
            summary = summary,
            data = mapOf(
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
                "androidVersion" to Build.VERSION.RELEASE,
                "sdkInt" to Build.VERSION.SDK_INT.toString(),
                "batteryPercent" to batteryPct.toString(),
                "charging" to charging.toString(),
                "network" to networkType,
                "shizukuUid" to uid.toString(),
                "shizukuPrivilege" to privilege
            )
        )
    }

    private fun changeApprovedSetting(key: String, value: String): ActionResult {
        if (!Settings.System.canWrite(context)) {
            return ActionResult.Failed(
                "Android 'Modify system settings' permission is not granted to SkyBrowser yet. " +
                    "Enable it in System Settings -> Apps -> SkyBrowser -> Modify system settings (UID=${shizuku.uid()})."
            )
        }
        val cr = context.contentResolver
        return runCatching {
            val written = when (key) {
                "screen_brightness" -> Settings.System.putInt(cr, key, value.toInt())
                "screen_off_timeout" -> Settings.System.putInt(cr, key, value.toLong().toInt())
                "accelerometer_rotation" -> Settings.System.putInt(cr, key, value.toInt())
                "font_scale" -> Settings.System.putFloat(cr, key, value.toFloat())
                else -> false
            }
            if (written) {
                val readBack = Settings.System.getString(cr, key).orEmpty()
                ActionResult.Success(
                    summary = "Updated '$key' to '$readBack' (verified)",
                    data = mapOf("key" to key, "requested" to value, "actual" to readBack)
                )
            } else {
                ActionResult.Failed("System rejected update for setting '$key'")
            }
        }.getOrElse { err ->
            ActionResult.Failed("Could not update '$key': ${err.message ?: "security exception"}")
        }
    }
}
