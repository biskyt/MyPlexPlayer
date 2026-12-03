package com.biskyt.myplexplayer.ui.player

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Tracks
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.appString
import com.biskyt.myplexplayer.data.programmeTitle
import com.biskyt.myplexplayer.ui.LocalNavigator
import com.biskyt.myplexplayer.ui.common.BoardOption
import com.biskyt.myplexplayer.ui.common.BoardPanel
import com.biskyt.myplexplayer.ui.common.BoardPanelGap
import com.biskyt.myplexplayer.ui.common.BoardPanelSubtitle
import com.biskyt.myplexplayer.ui.common.BoardPanelText
import com.biskyt.myplexplayer.ui.common.BoardPanelTitle
import com.biskyt.myplexplayer.ui.common.ChannelLogo
import com.biskyt.myplexplayer.ui.common.ItemAction
import com.biskyt.myplexplayer.ui.common.ItemActionRow
import com.biskyt.myplexplayer.ui.common.LocalTouch
import com.biskyt.myplexplayer.ui.common.ProgrammeAbout
import com.biskyt.myplexplayer.ui.common.ScheduleList
import com.biskyt.myplexplayer.ui.common.TouchStepButtons
import com.biskyt.myplexplayer.ui.common.displayLanguage
import com.biskyt.myplexplayer.ui.common.focusedAt
import com.biskyt.myplexplayer.ui.common.formatRange
import com.biskyt.myplexplayer.ui.common.optionLabels
import com.biskyt.myplexplayer.ui.common.optionPlace
import com.biskyt.myplexplayer.ui.common.perform
import com.biskyt.myplexplayer.ui.common.rememberFirstFocus
import com.biskyt.myplexplayer.ui.common.rememberOptionFocus
import com.biskyt.myplexplayer.ui.common.rememberSchedule
import com.biskyt.myplexplayer.ui.common.reveal
import com.biskyt.myplexplayer.ui.theme.bd
import kotlinx.coroutines.delay

/** The channel guide beside the video (agreed side-overlay design); ◀ ▶ previews other channels' guides. */
@Composable
fun GuidePanel(vm: PlayerViewModel) {
    val ch = vm.guideChannel ?: return
    BoardPanel(onDismiss = vm::closeGuide, dim = false, scroll = false) {
        // Inside the panel's window: keys reach it there.
        Column(
            Modifier.panelKeys(vm).onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionLeft -> {
                        vm.previewGuide(-1)
                        true
                    }
                    Key.DirectionRight -> {
                        vm.previewGuide(1)
                        true
                    }
                    else -> false
                }
            },
            verticalArrangement = Arrangement.spacedBy(10.bd)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChannelLogo(ch.logoUrl, ch.name, 64.dp, 40.dp)
                Column(Modifier.padding(start = 12.dp)) {
                    BoardPanelTitle(ch.name, small = true)
                    if (!LocalTouch.current) BoardPanelSubtitle(stringResource(R.string.player_guide_hint))
                }
            }
            TouchStepButtons(stringResource(R.string.player_guide_previous), stringResource(R.string.player_guide_next), vm::previewGuide)
            ScheduleList(rememberSchedule(ch.playlistId, ch.streamId), onSelect = { vm.watchGuideChannel() })
        }
    }
}

@Composable
fun PlayerSheet(sheet: PlaybackViewModel.Sheet, vm: PlaybackViewModel) {
    val engine = vm.engine ?: return
    val nav = LocalNavigator.current
    val close = { vm.sheet = null }
    // More's own options: Picture (what it says now) and Playback info.
    val pictureLabel = stringResource(R.string.player_picture, stringResource(vm.picture.label))
    val infoLabel = stringResource(R.string.player_info)
    // More's options, then its own (Picture, then Playback info).
    val more = sheet == PlaybackViewModel.Sheet.MORE
    val actions = if (more) vm.menuActions() else emptyList()
    val labels = optionLabels(actions) + listOf(null, pictureLabel, infoLabel) // the Playback heading (null), then its options
    val pictureAt = labels.lastIndex - 1
    val infoAt = labels.lastIndex
    // The list opens on the option to focus (the one used last, back from the panel it opened, else the first), so that
    // it is there to take the focus.
    val list = remember(sheet) { LazyListState(if (more) moreRow(focusedAt(labels, vm.moreUsed)) else 0) }
    // As every options panel: the focus follows the option, as options load above it (see OptionFocus.Follow).
    val focus = if (more) {
        val focus = rememberOptionFocus(vm.moreUsed)
        focus.Follow(labels) { list.reveal(moreRow(it)) }
        focus
    } else {
        null
    }
    // Back from a sheet that More opened goes back to More.
    BoardPanel(onDismiss = vm::sheetBack, dim = false, scroll = false) {
        // Again when More opens another sheet in its place (Playback info).
        // More's rows take the focus by its option (see focus above).
        val first = if (more) Modifier else rememberFirstFocus(sheet)
        LazyColumn(Modifier.panelKeys(vm), list, verticalArrangement = Arrangement.spacedBy(BoardPanelGap)) {
            when (sheet) {
                PlaybackViewModel.Sheet.AUDIO -> {
                    item { Header(stringResource(R.string.player_audio), vm.audioLabel) }
                    val options = trackOptions(vm.tracks, C.TRACK_TYPE_AUDIO)
                    items(options) { o ->
                        Choice(o.label, o.selected, if (o == options.first()) first else Modifier) {
                            close()
                            vm.chooseTrack(C.TRACK_TYPE_AUDIO, o.group, o.index, o.label)
                        }
                    }
                    if (options.isEmpty()) item { BoardPanelSubtitle(stringResource(R.string.player_no_audio_tracks)) }
                }
                PlaybackViewModel.Sheet.SUBTITLES -> {
                    item { Header(stringResource(R.string.player_subtitles), null) }
                    val options = trackOptions(vm.tracks, C.TRACK_TYPE_TEXT)
                    item {
                        Choice(stringResource(R.string.common_subtitles_off), options.none { it.selected }, first) {
                            engine.selectTrack(C.TRACK_TYPE_TEXT, null, 0)
                            close()
                            vm.flash(appString(R.string.player_subtitles_off))
                        }
                    }
                    items(options) { o ->
                        Choice(o.label, o.selected) {
                            close()
                            vm.chooseTrack(C.TRACK_TYPE_TEXT, o.group, o.index, o.label)
                        }
                    }
                }
                PlaybackViewModel.Sheet.MORE -> {
                    val focus = checkNotNull(focus)
                    item { Header(vm.menuTitle() ?: stringResource(R.string.player_more), null) }
                    // Drawn as every options panel draws them (the series page's): headings, help lines, icons, links.
                    itemsIndexed(actions) { i, a ->
                        focus.ActionRow(labels, i, a) {
                            vm.moreUsed = optionPlace(labels, i)
                            // A screen pushed over the player stops it while it's covered.
                            a.perform(nav, close, vm::beforeLeaving)
                        }
                    }
                    // The player's own options, under their own heading (the owner, 2026-11-24).
                    item { ItemActionRow(ItemAction.Heading(stringResource(R.string.player_playback_heading))) {} }
                    item {
                        // What it flashes once pressed: the next mode.
                        val next = vm.picture.next
                        val nextLabel = stringResource(R.string.player_picture, stringResource(next.label))
                        focus.Row(labels, pictureAt) { requester, _ ->
                            Choice(pictureLabel, false, requester) {
                                vm.picture = next
                                vm.flash(nextLabel)
                            }
                        }
                    }
                    item {
                        focus.Row(labels, infoAt) { requester, _ ->
                            Choice(infoLabel, false, requester) {
                                vm.moreUsed = optionPlace(labels, infoAt)
                                vm.sheet = PlaybackViewModel.Sheet.INFO
                            }
                        }
                    }
                }
                PlaybackViewModel.Sheet.INFO -> {
                    item { Header(stringResource(R.string.player_info), null) }
                    // Focusable, so the remote's keys (Back, play/pause) reach the panel.
                    item {
                        // Read again each second: the dropped frames count isn't state. The download speed is counted
                        // only while the panel is open.
                        val rate = vm.engine?.downloadRate
                        // The panel's window is on the player's display.
                        val display = LocalView.current.display
                        val screen = remember(display) { display?.let(::ScreenInfo) }
                        val second by produceState(0, rate) {
                            rate?.start()
                            try {
                                while (true) {
                                    delay(1_000)
                                    value = value + 1
                                }
                            } finally {
                                rate?.stop()
                            }
                        }
                        Column(first.focusable(), verticalArrangement = Arrangement.spacedBy(6.bd)) {
                            second.let { vm.info(screen) }.forEach { BoardPanelText(it) }
                        }
                    }
                }
                PlaybackViewModel.Sheet.ABOUT -> vm.about?.let { p ->
                    item { Header(programmeTitle(p.title), formatRange(p.startMs, p.stopMs)) }
                    // Focusable, so the remote's keys (Back, play/pause) reach the panel.
                    item { Column(first.focusable()) { ProgrammeAbout(p, maxLines = 18) } }
                }
            }
        }
    }
}

/** The row of More's list that shows entry [option] of its labels: the title is the row above them. */
private fun moreRow(option: Int): Int = if (option <= 0) 0 else 1 + option

@Composable
private fun Header(title: String, subtitle: String?) {
    Column(Modifier.padding(bottom = 6.bd)) {
        BoardPanelTitle(title)
        if (!subtitle.isNullOrEmpty()) BoardPanelSubtitle(subtitle)
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
    BoardOption(label, modifier = modifier, selected = selected, onClick = onClick)

private data class TrackOption(val label: String, val group: Tracks.Group, val index: Int, val selected: Boolean)

private fun trackOptions(tracks: Tracks, type: Int): List<TrackOption> = tracks.groups.filter { it.type == type }.flatMap { g ->
    (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
        val f = g.getTrackFormat(i)
        val lang = f.language?.let(::displayLanguage)
        val parts = listOfNotNull(
            f.label ?: lang ?: appString(R.string.player_track_number, i + 1),
            if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) appString(R.string.player_track_forced) else null,
            f.channelCount.takeIf { type == C.TRACK_TYPE_AUDIO && it > 2 }?.let { appString(R.string.player_track_channels, it) }
        )
        TrackOption(parts.joinToString(" · "), g, i, g.isTrackSelected(i))
    }
}
