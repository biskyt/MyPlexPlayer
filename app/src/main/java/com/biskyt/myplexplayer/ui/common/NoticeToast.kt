package com.biskyt.myplexplayer.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.biskyt.myplexplayer.container
import com.biskyt.myplexplayer.data.Notices
import com.biskyt.myplexplayer.ui.Navigator
import com.biskyt.myplexplayer.ui.isPlayback
import com.biskyt.myplexplayer.ui.theme.Palette
import kotlinx.coroutines.delay

/** How long a notice stays in the corner. */
private const val NOTICE_SHOWN_MS = 8_000L

/**
 * Something that didn't work ([Notices]: a favourite channel Plex didn't take), in red, in the bottom-left corner of
 * every screen but playback (which says it itself), for a while. It never takes focus.
 */
@Composable
fun NoticeToast(nav: Navigator, modifier: Modifier = Modifier, notices: Notices = LocalContext.current.container.notices) {
    val notice = notices.current.collectAsState().value ?: return
    LaunchedEffect(notice) {
        delay(NOTICE_SHOWN_MS)
        notices.dismiss(notice)
    }
    if (!nav.current.screen.isPlayback) CornerBox(notice.title, notice.detail, modifier)
}

/** A [title] in red and its [detail], in a box with a red border. */
@Composable
private fun CornerBox(title: String, detail: String?, modifier: Modifier) {
    val shape = RoundedCornerShape(14.dp)
    val colour = Palette.danger
    Column(
        // Clear of a phone's navigation bar: the screen around it keeps clear of it (see AppRoot).
        modifier.widthIn(max = 380.dp).fillMaxWidth().clip(shape).background(Palette.surfaceHigh).border(2.dp, colour, shape)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = colour, maxLines = 1, overflow = TextOverflow.Ellipsis)
        detail?.let { Muted(it) }
    }
}
