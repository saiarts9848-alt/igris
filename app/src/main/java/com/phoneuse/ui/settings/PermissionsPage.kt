package com.phoneuse.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.SettingsStore
import com.phoneuse.i18n.tr
import androidx.compose.ui.graphics.vector.ImageVector
import com.phoneuse.ui.theme.BodyText
import com.phoneuse.ui.theme.PuDialog
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * "권한": every permission and access the app uses with its state and a way to grant or take it back, then every
 * stored sign-in, key and token with a remove button each, and "모두 해제".
 */
@Composable
internal fun PermissionsPage(
    settings: SettingsStore,
    http: OkHttpClient,
    resumeTick: Int,
    onAccountChanged: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var permissions by remember { mutableStateOf(Permissions.checkAll(context)) }
    LaunchedEffect(resumeTick, tick) { permissions = Permissions.checkAll(context) }
    val credentials by produceState<List<StoredCredential>?>(null, tick, resumeTick) {
        value = runCatching { loadCredentials(settings) }.getOrDefault(value ?: emptyList())
    }
    var pendingRequest by remember { mutableStateOf<PermissionKey?>(null) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val key = pendingRequest
        pendingRequest = null
        tick++
        if (key != null && result.isNotEmpty() && result.values.none { it }) {
            // Denied with "don't ask again" (or twice): the system no longer shows the dialog; its page still works.
            val activity = context.activity()
            val askable = activity != null && result.keys.any { activity.shouldShowRequestPermissionRationale(it) }
            if (!askable) {
                Toast.makeText(context, tr("Allow it in the app's settings", "앱 설정에서 허용해 주세요"), Toast.LENGTH_SHORT).show()
                Permissions.open(context, key)
            }
        }
    }
    var removing by remember { mutableStateOf<StoredCredential?>(null) }
    var removeAll by remember { mutableStateOf(false) }
    var removingAll by remember { mutableStateOf(false) }

    val grant: (PermissionStatus) -> Unit = { p ->
        val runtime = Permissions.runtime(p.key)
        if (Permissions.control(p.key) == PermissionControl.RUNTIME && runtime.isNotEmpty()) {
            pendingRequest = p.key
            request.launch(runtime.toTypedArray())
        } else Permissions.open(context, p.key)
    }
    val revoke: (PermissionStatus) -> Unit = { p ->
        when (Permissions.control(p.key)) {
            PermissionControl.IN_APP_OFF -> if (Permissions.turnOffAccessibility()) {
                Toast.makeText(context, tr("Accessibility service turned off", "접근성 서비스를 껐어요"), Toast.LENGTH_SHORT).show()
                tick++
            } else Permissions.open(context, p.key)
            else -> {
                Toast.makeText(context, tr("Turn it off on the next screen", "다음 화면에서 꺼 주세요"), Toast.LENGTH_SHORT).show()
                Permissions.open(context, p.key)
            }
        }
    }

    SettingsPage(tr("Permissions", "권한"), onBack, modifier) {
        Note(tr("What OpenPhoneUse may do on this phone, and what it is signed in to. You can take any of it back here.", "OpenPhoneUse가 이 폰에서 할 수 있는 것과 로그인한 곳이에요. 여기서 언제든 해제할 수 있어요."), Modifier.padding(top = 4.dp))

        val (core, features) = permissions.partition { !it.key.optional }
        Section(tr("Phone access", "폰 접근"))
        Group { core.forEachIndexed { i, p -> PermissionRow(p, i == 0, grant, revoke) } }
        Section(tr("Asked for when a feature needs it", "기능을 쓸 때 요청하는 권한"))
        Group {
            features.forEachIndexed { i, p -> PermissionRow(p, i == 0, grant, revoke) }
            NavRow(PuIcons.Gear, tr("All app permissions", "앱 권한 전체 보기"), null, onClick = { Permissions.openAppDetails(context) }, sub = tr("Android's own page for this app", "이 앱의 Android 설정 화면"))
        }

        Section(tr("Connected accounts and keys", "연결된 계정과 키"))
        val list = credentials
        Group {
            when {
                list == null -> SettingRow(null, tr("Loading…", "불러오는 중…"), anchor = "accounts") { Spinner() }
                list.isEmpty() -> SettingRow(PuIcons.Lock, tr("Nothing stored", "저장된 로그인·키 없음"), sub = tr("No sign-ins, API keys or tokens on this phone", "이 폰에 로그인, API 키, 토큰이 없어요"), anchor = "accounts")
                else -> list.forEachIndexed { i, cred ->
                    RowDivider(i == 0)
                    SettingRow(credentialMark(cred), cred.title, sub = cred.detail, subLines = 1, anchor = if (i == 0) "accounts" else null) {
                        ChipButton(tr("Remove", "삭제"), { removing = cred }, kind = ChipKind.DANGER)
                    }
                }
            }
        }
        if (!list.isNullOrEmpty()) {
            Box(Modifier.padding(top = 10.dp)) {
                Group {
                    SettingRow(PuIcons.Trash, tr("Remove all sign-ins and keys", "모든 로그인과 키 해제"), color = c.danger, anchor = "accounts.revokeAll",
                        sub = tr("${list.size} stored", "${list.size}개 저장됨"), onClick = { if (!removingAll) removeAll = true }) { if (removingAll) Spinner() }
                }
            }
        }
        Note(tr("Keys and tokens are stored encrypted with this phone's keystore. Removing a ChatGPT or Google sign-in also asks the provider to end it.", "키와 토큰은 이 폰의 키 저장소로 암호화해 보관해요. ChatGPT·Google 로그인을 지우면 제공자에게도 세션 종료를 요청해요."))
    }

    removing?.let { cred ->
        PuDialog(
            tr("Remove ${cred.title}?", "${cred.title}을(를) 삭제할까요?"),
            { removing = null },
            tr("Remove", "삭제"),
            {
                removing = null
                scope.launch {
                    val ok = removeCredential(settings, http, cred)
                    tick++
                    onAccountChanged()
                    Toast.makeText(context, if (ok) tr("Removed", "삭제했어요") else tr("Removed on this phone; the provider didn't confirm", "이 폰에서는 지웠지만 제공자가 확인하지 않았어요"), Toast.LENGTH_SHORT).show()
                }
            },
            danger = true,
        ) { BodyText(tr("It is deleted from this phone. Features that use it stop working until you connect again.", "이 폰에서 지워져요. 다시 연결할 때까지 이걸 쓰는 기능은 멈춰요.")) }
    }
    if (removeAll) {
        val all = credentials.orEmpty()
        PuDialog(
            tr("Remove all sign-ins and keys?", "모든 로그인과 키를 해제할까요?"),
            { removeAll = false },
            tr("Remove all", "모두 해제"),
            {
                removeAll = false
                removingAll = true
                scope.launch {
                    var failed = 0
                    for (cred in all) if (!removeCredential(settings, http, cred)) failed++
                    removingAll = false
                    tick++
                    onAccountChanged()
                    Toast.makeText(context, if (failed == 0) tr("All removed", "모두 해제했어요") else tr("Removed on this phone; $failed weren't confirmed by the provider", "이 폰에서는 모두 지웠어요. ${failed}개는 제공자가 확인하지 않았어요"), Toast.LENGTH_LONG).show()
                }
            },
            danger = true,
        ) {
            BodyText(tr("These are deleted from this phone, and tasks can't run until you connect an AI again:", "아래 항목이 이 폰에서 지워지고, AI를 다시 연결할 때까지 작업을 할 수 없어요:"))
            Column(Modifier.padding(top = 8.dp)) {
                for (cred in all) Text("· " + cred.title, fontSize = 14.sp, lineHeight = 20.sp, color = c.text2)
            }
        }
    }
}

@Composable
private fun PermissionRow(p: PermissionStatus, first: Boolean, onGrant: (PermissionStatus) -> Unit, onRevoke: (PermissionStatus) -> Unit) {
    val c = pu
    RowDivider(first)
    Column {
        // Only Accessibility is needed to run tasks; everything else is optional.
        val required = p.key == PermissionKey.ACCESSIBILITY
        SettingRow(
            when {
                p.granted -> PuIcons.Check
                required -> PuIcons.Alert
                else -> PuIcons.Ring
            },
            p.title,
            sub = (when {
                p.granted -> tr("Allowed · ", "허용됨 · ")
                required -> tr("Needed · ", "필요 · ")
                else -> tr("Optional · ", "선택 · ")
            }) + p.purpose,
            subLines = 2, anchor = "perm.${p.key.name}",
        ) {
            if (p.granted) ChipButton(tr("Turn off", "해제"), { onRevoke(p) })
            else ChipButton(tr("Allow", "허용"), { onGrant(p) }, kind = ChipKind.PRIMARY)
        }
        val hint = p.hint
        if (hint != null && (!p.granted || p.key == PermissionKey.ASSISTANT)) {
            Text(
                hint,
                Modifier
                    .padding(start = 48.dp, end = 12.dp, bottom = 10.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.surface)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                fontSize = 12.5.sp, lineHeight = 18.sp, color = c.text2,
            )
        }
    }
}

/** The dot before a value: allowed, or still needed. */
@Composable
internal fun StatusDot(on: Boolean) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(if (on) pu.success else pu.accentText))
}

/** What kind of thing this is, as a plain icon: no brand marks. */
private fun credentialMark(cred: StoredCredential): ImageVector = when (cred) {
    is StoredCredential.Plan, is StoredCredential.Key, is StoredCredential.GroqVoice -> PuIcons.Lock
    is StoredCredential.Server -> PuIcons.Globe
    is StoredCredential.Google -> PuIcons.Person
    is StoredCredential.Mcp -> PuIcons.Plug
}
