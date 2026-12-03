@file:OptIn(UnstableApi::class)

package com.biskyt.myplexplayer.ui.player

import android.content.Context
import android.text.format.Formatter
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.biskyt.myplexplayer.AppText
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.appString
import com.biskyt.myplexplayer.player.ScreenMode
import com.biskyt.myplexplayer.player.channelLayout
import com.biskyt.myplexplayer.player.currentScreenMode
import com.biskyt.myplexplayer.player.decodedName
import com.biskyt.myplexplayer.player.encodedName
import com.biskyt.myplexplayer.player.sameSize
import com.biskyt.myplexplayer.player.screenModes
import com.biskyt.myplexplayer.player.selectedFormat
import com.biskyt.myplexplayer.ui.common.displayLanguage
import com.biskyt.myplexplayer.ui.vod.bitrate
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * What the Playback info panel lists, a line each: the playback format ([how]: Plex only), the [file] (see
 * [fileLine]), the picture and its
 * [decoder], the sound and where it goes ([audioOutput]), the download speed now and on average ([recentBps],
 * [averageBps], in bits a second; "not known yet" until then), frames [dropped] and the [screen]'s mode (see
 * [ScreenInfo]).
 */
@Suppress("LongParameterList") // one for each line it may list
fun playbackInfo(
    tracks: Tracks,
    how: String?,
    file: String?,
    decoder: String?,
    audioOutput: String,
    dropped: Int?,
    recentBps: Long? = null,
    averageBps: Long? = null,
    screen: String? = null,
): List<String> = listOfNotNull(
    how?.let { appString(R.string.player_info_playback, it) },
    file,
    selectedFormat(tracks, C.TRACK_TYPE_VIDEO)?.let { appString(R.string.player_info_video, video(it)) }
        ?: appString(R.string.player_video_unknown),
    decoder?.let { appString(R.string.player_info_decoder, it) },
    selectedFormat(tracks, C.TRACK_TYPE_AUDIO)?.let { appString(R.string.player_info_audio, audio(it)) },
    audioOutput.takeIf { it.isNotEmpty() }?.let { appString(R.string.player_audio_output, it) },
    appString(R.string.player_info_download, recentBps?.let(::bps) ?: appString(R.string.player_info_unknown)),
    appString(R.string.player_info_download_average, averageBps?.let(::bps) ?: appString(R.string.player_info_unknown)),
    dropped?.let { appString(R.string.player_info_dropped, it) },
    screen,
)

/**
 * The Screen line of Playback info: "Screen: 1920×1080 at 50 Hz. Rates at this size: 23.98, 24, 25, 50, 59.94, 60 Hz."
 * It shows if the TV offers the rates that frame-rate matching needs (see MatchFrameRate). It shows also while that
 * setting is off.
 *
 * The modes that the display offers are read once, when the panel opens. After that, each [line] reads only the mode
 * in use, because the panel is read again each second.
 */
class ScreenInfo(private val display: Display) {
    private val modes = display.screenModes()
    private val rates = modes.ratesAtThisSize

    fun line(): String {
        val now = display.currentScreenMode()
        // At another size (not normal while a stream plays), the rates at that size.
        return screenLine(now, if (now.sameSize(modes.current)) rates else modes.copy(current = now).ratesAtThisSize)
    }

    private fun screenLine(current: ScreenMode, rates: List<Float>): String = appString(
        R.string.player_info_screen,
        "${current.width}×${current.height}",
        hz(current.refreshRate),
        rates.joinToString(", ", transform = ::hz)
    )

    private fun hz(rate: Float) = HZ.format(rate.toDouble())

    private companion object {
        /** "59.94", "50": made once, as the panel reads the line each second (on the main thread only). */
        val HZ = DecimalFormat("0.##", DecimalFormatSymbols(Locale.ROOT))
    }
}

private fun bps(bits: Long) = bitrate((bits / BPS_PER_KBPS).toInt())

/** "File: 6.2 GB · 9.4 Mbit/s": the file's [sizeBytes] and its average bit rate ([kbps]); null when neither is known. */
fun fileLine(context: Context, sizeBytes: Long?, kbps: Int?): String? = listOfNotNull(
    sizeBytes?.takeIf {
        it > 0
    }?.let { Formatter.formatFileSize(AppText.inLanguage(context), it) },
    kbps?.takeIf { it > 0 }?.let(::bitrate)
)
    .takeIf { it.isNotEmpty() }
    ?.let { appString(R.string.player_info_file, it.joinToString(" · ")) }

/** "3840×2160 · HEVC · Dolby Vision · 23.976 fps". */
internal fun video(f: Format): String = listOfNotNull(
    pictureSize(f.width, f.height),
    codec(f),
    dynamicRange(f),
    frameRate(f.frameRate),
).joinToString(" · ")

/** "3840×2160", if both are known: here and in a film's Technical info, so the two read alike. */
fun pictureSize(width: Int, height: Int): String? = "$width×$height".takeIf { width > 0 && height > 0 }

/** "23.976 fps", "25 fps", if known: here and in a film's Technical info. */
fun frameRate(fps: Float): String? = fps.takeIf { it > 0 }?.let { "%.3f".format(Locale.ROOT, it).trimEnd('0').trimEnd('.') + " fps" }

/** "Dolby Digital Plus · 6ch · English". */
internal fun audio(f: Format): String = listOfNotNull(
    encodedName(f.sampleMimeType) ?: decodedName(f.sampleMimeType) ?: codec(f),
    // "Stereo" for two, a count otherwise (mono is "1ch").
    f.channelCount.takeIf { it > 0 }?.let { if (it == 2) channelLayout(it) else appString(R.string.player_track_channels, it) },
    f.language?.takeIf { it != C.LANGUAGE_UNDETERMINED }?.let(::displayLanguage),
).joinToString(" · ")

/**
 * The codec's usual name, else its MIME subtype; for Dolby Vision, the codec it's built on (its codecs string: dvhe/dvh1
 * HEVC, dvav/dva1 AVC, dav1 AV1).
 */
private fun codec(f: Format): String? {
    val codecs = f.codecs.orEmpty()
    return when (f.sampleMimeType) {
        MimeTypes.VIDEO_DOLBY_VISION -> when {
            codecs.startsWith("dvh") -> "HEVC"
            codecs.startsWith("dva") -> "AVC"
            codecs.startsWith("dav1") -> "AV1"
            else -> null
        }
        MimeTypes.VIDEO_H264 -> "AVC"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.AUDIO_RAW -> "PCM"
        else -> f.sampleMimeType?.substringAfter('/')?.uppercase(Locale.ROOT)
    }
}

/** The picture's high dynamic range, if it has one (brand names, the same in every language). */
private fun dynamicRange(f: Format): String? = when {
    f.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ->
        // With its profile, from the codecs string ("dvhe.08.06": 8).
        listOfNotNull("Dolby Vision", f.codecs?.split('.')?.getOrNull(1)?.toIntOrNull()?.toString()).joinToString(" ")
    f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
    f.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
    else -> null
}

/** "Buffered ahead: 12 s", for the panel's last line (from MyTVPlayer 1.8.9's Stream info). */
fun bufferLine(bufferedMs: Long): String = appString(R.string.player_info_buffer, bufferedMs / MS_PER_S)

private const val MS_PER_S = 1000L

private const val BPS_PER_KBPS = 1000
