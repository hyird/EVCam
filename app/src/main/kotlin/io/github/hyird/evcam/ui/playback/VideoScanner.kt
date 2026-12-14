package io.github.hyird.evcam.ui.playback

import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import java.io.File

internal sealed interface PlaybackRow
internal class DateHeader(val label: String) : PlaybackRow

internal class VideoGroup(
    val entry: PlaybackListEntry,
    val isPhoto: Boolean,
) : PlaybackRow {
    val file = File(entry.path)
    // The native scanner validates the timestamp. Keep it in the recording's
    // wall clock even when playback occurs in another time zone.
    val displayDate = with(entry.key) { "${take(4)}年${substring(4, 6)}月${substring(6, 8)}日" }
    val displayTime = with(entry.key) { "${substring(9, 11)}:${substring(11, 13)}:${substring(13, 15)}" }
}

/** Build the entire immutable grid off main. The adapter only swaps lists. */
internal class PlaybackRows(val entries: List<PlaybackListEntry>, photos: Boolean) {
    val items: List<PlaybackRow> = buildList(entries.size) {
        var lastDate = ""
        for (entry in entries) {
            val group = VideoGroup(entry, photos)
            if (group.displayDate != lastDate) {
                lastDate = group.displayDate
                add(DateHeader(lastDate))
            }
            add(group)
        }
    }
}
