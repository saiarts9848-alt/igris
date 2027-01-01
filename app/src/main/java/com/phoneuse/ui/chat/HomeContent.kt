package com.phoneuse.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.ui.theme.IconTile
import com.phoneuse.ui.theme.Panel
import com.phoneuse.ui.theme.PanelDivider
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu

/** What still has to be set up before the agent can work; null entries are done. */
data class SetupNeeds(val account: Boolean = false, val accessibility: Boolean = false) {
    val any: Boolean get() = account || accessibility
}

/** A new chat before its first message: the agent (drawn by [AgentPresence]), one line, and what is left to set up. */
@Composable
fun HomeContent(
    setup: SetupNeeds,
    onSetupAccount: () -> Unit,
    onSetupAccessibility: () -> Unit,
    /** Where the agent ends, from the top of this pane. */
    below: Dp,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = below + 22.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Igris",
            fontSize = 15.sp,
            lineHeight = 20.sp,
            letterSpacing = 1.2.sp,
            fontWeight = FontWeight.Bold,
            color = pu.accentText,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            tr("What should I do for you?", "무엇을 해 드릴까요?"),
            Modifier.semantics { heading() },
            fontSize = 27.sp,
            lineHeight = 36.sp,
            letterSpacing = (-0.7).sp,
            fontWeight = FontWeight.Bold,
            color = pu.text,
            textAlign = TextAlign.Center,
        )
        if (setup.any) {
            Spacer(Modifier.height(28.dp))
            Panel(Modifier.widthIn(max = 420.dp)) {
                Text(
                    tr("Before we start", "시작하기 전에"),
                    Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
                    fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = pu.textSub,
                )
                if (setup.account) SetupRow(PuIcons.Spark, tr("Connect your AI account", "AI 계정 연결하기"), tr("Gemini API key or another provider", "Gemini API 키 또는 다른 제공자"), onSetupAccount)
                if (setup.account && setup.accessibility) PanelDivider(start = 68.dp)
                if (setup.accessibility) SetupRow(PuIcons.Hand, tr("Let me use the screen", "화면 조작 허용하기"), tr("Turn on the accessibility service", "접근성 서비스를 켜 주세요"), onSetupAccessibility)
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun SetupRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, c.accentText, c.accentSoft)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            Text(sub, fontSize = 13.5.sp, lineHeight = 19.sp, color = c.textSub)
        }
        Icon(PuIcons.ChevronRight, null, tint = c.textSub, modifier = Modifier.size(18.dp))
    }
}
