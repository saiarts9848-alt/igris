package com.phoneuse.ui.notes

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.notes.IgrisNote
import com.phoneuse.notes.IgrisNotesStore
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuSans
import com.phoneuse.ui.theme.ScreenBar
import com.phoneuse.ui.theme.TabTitle
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object NotesIcons {
    val Outline: ImageVector by lazy {
        ImageVector.Builder("NotesOutline", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = PathFillType.EvenOdd,
            ) {
                moveTo(6f, 3f)
                horizontalLineTo(15f)
                lineTo(19f, 7f)
                verticalLineTo(20f)
                arcTo(1.5f, 1.5f, 0f, false, true, 17.5f, 21.5f)
                horizontalLineTo(6.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 5f, 20f)
                verticalLineTo(4.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6.5f, 3f)
                close()
                moveTo(7f, 5f)
                verticalLineTo(19.5f)
                horizontalLineTo(17f)
                verticalLineTo(8.5f)
                horizontalLineTo(13.5f)
                verticalLineTo(5f)
                close()
                moveTo(8.5f, 11f)
                horizontalLineTo(15.5f)
                verticalLineTo(12.5f)
                horizontalLineTo(8.5f)
                close()
                moveTo(8.5f, 14.5f)
                horizontalLineTo(15.5f)
                verticalLineTo(16f)
                horizontalLineTo(8.5f)
                close()
            }
        }.build()
    }

    val Filled: ImageVector by lazy {
        ImageVector.Builder("NotesFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = SolidColor(Color.Black)) {
                moveTo(6.5f, 3f)
                horizontalLineTo(14.5f)
                lineTo(19f, 7.5f)
                verticalLineTo(19.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 17.5f, 21f)
                horizontalLineTo(6.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 5f, 19.5f)
                verticalLineTo(4.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 6.5f, 3f)
                close()
            }
        }.build()
    }
}

@Composable
fun NotesScreen(
    store: IgrisNotesStore,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val revision by store.revision.collectAsState()
    val notes by produceState(initialValue = emptyList<IgrisNote>(), revision) {
        value = withContext(Dispatchers.IO) { store.listNotes() }
    }
    var expandedId by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxSize()) {
        if (onBack != null) {
            ScreenBar(tr("Notes", "노트"), onBack)
        } else {
            TabTitle(tr("Notes", "노트"))
        }

        if (notes.isEmpty()) {
            Box(
                Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = tr("No Igris Notes yet", "저장된 Igris 노트가 없어요"),
                        fontFamily = PuSans,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.ink,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = tr(
                            "Say \"Hey Igris, research <topic> and make notes\" to save verified summaries here.",
                            "\"Igris, <주제> 조사해서 노트 저장해줘\"라고 말하면 여기에 저장돼요.",
                        ),
                        fontFamily = PuSans,
                        fontSize = 13.sp,
                        color = c.muted,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(notes, key = { it.id }) { note ->
                    val expanded = expandedId == note.id
                    NoteCard(
                        note = note,
                        expanded = expanded,
                        onToggle = { expandedId = if (expanded) null else note.id },
                        onDelete = { store.deleteNote(note.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun NoteCard(
    note: IgrisNote,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
) {
    val c = pu
    val dateLabel = remember(note.createdAtMs) {
        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(note.createdAtMs))
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surface)
            .clickable(onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = note.title,
                    fontFamily = PuSans,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.ink,
                    maxLines = if (expanded) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$dateLabel · ${note.sourceUrls.size} ${tr("sources", "출처")}",
                    fontFamily = PuSans,
                    fontSize = 12.sp,
                    color = c.muted,
                )
            }
            IconBtn(
                onClick = onDelete,
                contentDescription = tr("Delete note", "노트 삭제"),
            ) {
                Icon(
                    PuIcons.Close,
                    contentDescription = null,
                    tint = c.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = note.summary,
            fontFamily = PuSans,
            fontSize = 13.5.sp,
            lineHeight = 19.sp,
            color = c.ink,
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (expanded && note.verifiedFacts.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = tr("Verified facts", "확인된 사실"),
                fontFamily = PuSans,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.muted,
            )
            Spacer(Modifier.height(4.dp))
            note.verifiedFacts.forEach { fact ->
                Text(
                    text = "• $fact",
                    fontFamily = PuSans,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = c.ink,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
        if (expanded && note.sourceUrls.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = tr("Sources", "출처"),
                fontFamily = PuSans,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.muted,
            )
            Spacer(Modifier.height(4.dp))
            note.sourceUrls.forEach { url ->
                Text(
                    text = url,
                    fontFamily = PuSans,
                    fontSize = 11.5.sp,
                    color = c.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
