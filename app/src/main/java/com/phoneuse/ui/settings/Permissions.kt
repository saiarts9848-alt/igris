package com.phoneuse.ui.settings

import android.Manifest
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import com.phoneuse.i18n.tr
import com.phoneuse.phone.PhoneUseNotificationListener
import com.phoneuse.service.PhoneUseAccessibilityService

/**
 * Everything the app may be allowed on the phone. The first six are special accesses granted on a system screen;
 * the rest are runtime permissions the app asks for when a feature first needs them ([optional]: missing is fine).
 */
enum class PermissionKey(val optional: Boolean = false) {
    ACCESSIBILITY, ALL_FILES, NOTIFICATIONS, NOTIFICATION_ACCESS, ASSISTANT, BATTERY,
    MICROPHONE(true), LOCATION(true), CALENDAR(true), PHOTOS(true), NEARBY(true), DND(true),
}

data class PermissionStatus(
    val key: PermissionKey,
    val title: String,
    /** Why the app needs it. */
    val purpose: String,
    val granted: Boolean,
    /** Extra guidance shown while not granted (or always, for the assistant row). */
    val hint: String?,
)

/** How a permission is turned on and off. */
enum class PermissionControl {
    /** The app can switch it off itself (the accessibility service). */
    IN_APP_OFF,
    /** Asked for with the system's permission dialog; turned off in the app's system settings page. */
    RUNTIME,
    /** Both ways go through a system settings screen. */
    SYSTEM_PAGE,
}

/** The permission list of the settings screen: what is granted, and where to grant or take it back. */
object Permissions {
    /** The special accesses (the ones counted as "needed" on the main page). */
    fun check(context: Context): List<PermissionStatus> = PermissionKey.entries.filterNot { it.optional }.map { status(context, it) }

    /** Every permission and access, optional ones included. */
    fun checkAll(context: Context): List<PermissionStatus> = PermissionKey.entries.filter { applies(it) }.map { status(context, it) }

    /** Nearby devices exists from Android 12. */
    private fun applies(key: PermissionKey): Boolean = key != PermissionKey.NEARBY || Build.VERSION.SDK_INT >= 31

    fun control(key: PermissionKey): PermissionControl = when (key) {
        PermissionKey.ACCESSIBILITY -> PermissionControl.IN_APP_OFF
        PermissionKey.MICROPHONE, PermissionKey.LOCATION, PermissionKey.CALENDAR, PermissionKey.PHOTOS, PermissionKey.NEARBY -> PermissionControl.RUNTIME
        PermissionKey.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) PermissionControl.RUNTIME else PermissionControl.SYSTEM_PAGE
        else -> PermissionControl.SYSTEM_PAGE
    }

    /** The runtime permissions [key] asks for; empty for the special accesses. */
    fun runtime(key: PermissionKey): List<String> = when (key) {
        PermissionKey.MICROPHONE -> listOf(Manifest.permission.RECORD_AUDIO)
        PermissionKey.LOCATION -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        PermissionKey.CALENDAR -> listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        PermissionKey.PHOTOS -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES) else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        PermissionKey.NEARBY -> if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()
        PermissionKey.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        else -> emptyList()
    }

    private fun granted(context: Context, permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun status(context: Context, key: PermissionKey): PermissionStatus = when (key) {
        PermissionKey.ACCESSIBILITY -> PermissionStatus(
            key, tr("Accessibility service", "접근성 서비스"), tr("Reads the screen and taps for you", "화면을 읽고 대신 눌러요"), accessibilityOn(context),
            tr("If Igris is greyed out in the list: Settings › Apps › Igris › top-right ⋮ › Allow restricted settings, then turn it on again.", "목록에서 Igris가 회색으로 막혀 있으면: 설정 › 애플리케이션 › Igris › 오른쪽 위 ⋮ › ‘제한된 설정 허용’ 후 다시 켜 주세요."),
        )
        PermissionKey.ALL_FILES -> PermissionStatus(
            key, tr("All files access", "모든 파일 접근"), tr("Tidies your Downloads and Photos folders", "다운로드·사진 폴더를 정리해요"), Environment.isExternalStorageManager(), null,
        )
        PermissionKey.NOTIFICATIONS -> PermissionStatus(
            key, tr("Notifications", "알림"), tr("Tells you the result even when the app is closed", "앱을 닫아도 작업 결과를 알려줘요"),
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true, null,
        )
        PermissionKey.NOTIFICATION_ACCESS -> PermissionStatus(
            key, tr("Notification access", "알림 읽기"), tr("Groups incoming notifications into replies, money and parcels", "받은 알림을 답장·돈·택배로 묶어 요약해요"), PhoneUseNotificationListener.enabled(context),
            tr("Notification text stays on your phone for 7 days and goes to the model only when you ask for a summary.", "알림 내용은 폰 안에만 7일 동안 두고, 요약을 부탁할 때만 모델에 보내요."),
        )
        PermissionKey.ASSISTANT -> PermissionStatus(
            key, tr("Default digital assistant", "기본 디지털 어시스턴트"), tr("Call it with the side button", "측면 버튼으로 바로 불러요"), assistantHeld(context),
            tr("Galaxy: Settings › Advanced features › Side key › Press and hold › choose Wake digital assistant to call it with the side button.", "갤럭시: 설정 › 유용한 기능 › 측면 버튼 › 길게 누르기 › ‘디지털 어시스턴트 깨우기’를 고르면 측면 버튼으로 불러요."),
        )
        PermissionKey.BATTERY -> PermissionStatus(
            key, tr("Battery optimization exemption", "배터리 최적화 예외"), tr("Long tasks won't be cut off midway", "긴 작업이 중간에 끊기지 않아요"),
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true,
            null,
        )
        PermissionKey.MICROPHONE -> PermissionStatus(
            key, tr("Microphone", "마이크"), tr("Voice input, Skydive and Live", "음성 입력, Skydive, Live"), granted(context, Manifest.permission.RECORD_AUDIO), null,
        )
        PermissionKey.LOCATION -> {
            val fine = granted(context, Manifest.permission.ACCESS_FINE_LOCATION) || granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
            val always = granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            PermissionStatus(
                key, tr("Location", "위치"),
                if (fine && always) tr("Where you are, and place routines (all the time)", "현재 위치와 장소 루틴 (항상 허용)") else tr("Where you are, and place routines", "현재 위치와 장소 루틴"),
                fine, null,
            )
        }
        PermissionKey.CALENDAR -> PermissionStatus(
            key, tr("Calendar", "캘린더"), tr("Reads and adds events, routines before an event", "일정 확인·추가, 일정 전 루틴"),
            granted(context, Manifest.permission.READ_CALENDAR), null,
        )
        PermissionKey.PHOTOS -> PermissionStatus(
            key, tr("Photos", "사진"), tr("Finds and tidies photos when you ask", "부탁하면 사진을 찾고 정리해요"),
            runtime(key).any { granted(context, it) } || (Build.VERSION.SDK_INT >= 34 && granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)), null,
        )
        PermissionKey.NEARBY -> PermissionStatus(
            key, tr("Nearby devices", "근처 기기"), tr("Routines when your car or earbuds connect", "차·이어폰이 연결될 때 루틴"),
            Build.VERSION.SDK_INT < 31 || granted(context, Manifest.permission.BLUETOOTH_CONNECT), null,
        )
        PermissionKey.DND -> PermissionStatus(
            key, tr("Do Not Disturb access", "방해 금지 접근"), tr("Switches the phone to silent when you ask", "부탁하면 무음으로 바꿔요"),
            context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true, null,
        )
    }

    private fun accessibilityOn(context: Context): Boolean {
        if (PhoneUseAccessibilityService.connected.value) return true
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(context, PhoneUseAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun assistantHeld(context: Context): Boolean {
        val rm = context.getSystemService(RoleManager::class.java) ?: return false
        return rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
    }

    /**
     * Switches the accessibility service off from inside the app (Android lets a service end itself); false when
     * it is not running, and the system screen has to be used instead.
     */
    fun turnOffAccessibility(): Boolean {
        val service = PhoneUseAccessibilityService.instance ?: return false
        return runCatching { service.disableSelf() }.isSuccess
    }

    /** The app's own page in system settings, where every runtime permission can be turned off. */
    fun openAppDetails(context: Context) {
        val pkg = Uri.parse("package:${context.packageName}")
        launch(context, listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)))
    }

    /** Opens the system screen for [key]; the first intent that resolves wins. */
    fun open(context: Context, key: PermissionKey) {
        val pkg = Uri.parse("package:${context.packageName}")
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        val candidates = when (key) {
            PermissionKey.ACCESSIBILITY -> listOf(
                // The app's own switch page where the system has one (Android 11+ on most phones), else the list.
                Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(
                    "android.intent.extra.COMPONENT_NAME",
                    ComponentName(context, PhoneUseAccessibilityService::class.java).flattenToString(),
                ),
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            )
            PermissionKey.ALL_FILES -> listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            )
            PermissionKey.NOTIFICATIONS -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                details,
            )
            PermissionKey.NOTIFICATION_ACCESS -> listOf(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(context, PhoneUseNotificationListener::class.java).flattenToString(),
                ),
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            )
            PermissionKey.ASSISTANT -> listOf(
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            )
            PermissionKey.BATTERY -> listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
            PermissionKey.DND -> listOf(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            PermissionKey.MICROPHONE, PermissionKey.LOCATION, PermissionKey.CALENDAR, PermissionKey.PHOTOS, PermissionKey.NEARBY -> listOf(details)
        }
        launch(context, candidates + details)
    }

    private fun launch(context: Context, candidates: List<Intent>) {
        for (intent in candidates) {
            try {
                if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
        Toast.makeText(context, tr("Couldn't open the settings screen", "설정 화면을 열 수 없어요"), Toast.LENGTH_SHORT).show()
    }
}
