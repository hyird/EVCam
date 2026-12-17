package io.github.hyird.evcam.ui.playback

import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Transport { PREPARING, PLAYING, PAUSED, COMPLETED, FAILED, PHOTO }

/** Reopening even the same recording creates a different callback owner. */
internal class PlaybackSession(val identity: PlaybackIdentity)
internal class DeleteConfirmation(val session: PlaybackSession)
internal class PlaybackNotice(val text: String)

internal data class PlaybackPlayer(
    val group: VideoGroup,
    val session: PlaybackSession = PlaybackSession(group.entry.identity),
    val transport: Transport = if (group.isPhoto) Transport.PHOTO else Transport.PREPARING,
    val resumePosition: Int = 0,
)

internal data class PlaybackState(
    val mode: PlaybackMode = PlaybackMode.NORMAL,
    val rows: PlaybackRows? = null,
    val refreshing: Boolean = false,
    val player: PlaybackPlayer? = null,
    val confirmation: DeleteConfirmation? = null,
    val edit: PlaybackEdit? = null,
    val notice: PlaybackNotice? = null,
)

/** Main-thread owner. Views render snapshots; neither a dialog nor a player callback resolves a path. */
internal class PlaybackScreen {
    private val mutable = MutableStateFlow(PlaybackState())
    val state = mutable.asStateFlow()
    private var current: PlaybackState
        get() = mutable.value
        set(value) { mutable.value = value }

    fun switchMode(mode: PlaybackMode) {
        if (mode != current.mode) current = PlaybackState(mode)
    }

    fun refresh() {
        current = PlaybackState(current.mode, current.rows, refreshing = true)
    }

    fun loaded(mode: PlaybackMode, rows: PlaybackRows?) {
        if (mode != current.mode) return
        if (rows == null) {
            current = current.copy(refreshing = false, notice = PlaybackNotice("读取失败，请稍后重试"))
            return
        }
        if (rows === current.rows && !current.refreshing) return
        val player = current.player?.let { previous ->
            val row = rows.items.firstOrNull { it is VideoGroup && it.entry.identity == previous.session.identity }
            (row as? VideoGroup)?.let { previous.copy(group = it) }
        }
        current = current.copy(
            rows = rows, refreshing = false, player = player,
            confirmation = current.confirmation?.takeIf { player != null && !player.group.entry.locked },
        )
    }

    fun select(group: VideoGroup) {
        if (current.player != null || current.rows?.items?.contains(group) != true) return
        current = current.copy(player = PlaybackPlayer(group), edit = null, notice = null)
    }

    fun back(): Boolean {
        if (current.player == null) return false
        current = current.copy(player = null, confirmation = null, edit = null)
        return true
    }

    fun toggle(session: PlaybackSession) {
        val player = current.player?.takeIf { it.session === session } ?: return
        if (current.confirmation != null) return
        val next = when (player.transport) {
            Transport.PREPARING, Transport.PLAYING -> player.copy(transport = Transport.PAUSED)
            Transport.PAUSED, Transport.COMPLETED -> player.copy(transport = Transport.PLAYING)
            Transport.FAILED -> PlaybackPlayer(player.group)
            Transport.PHOTO -> return
        }
        current = current.copy(player = next)
    }

    fun pause() {
        val player = current.player ?: return
        if (player.transport == Transport.PREPARING || player.transport == Transport.PLAYING) {
            current = current.copy(player = player.copy(transport = Transport.PAUSED))
        }
    }

    fun stop(position: Int) {
        pause()
        val player = current.player ?: return
        // The released VideoView and dismissed dialog may still post callbacks.
        current = current.copy(
            player = player.copy(session = PlaybackSession(player.session.identity), resumePosition = position),
            confirmation = null,
        )
    }

    fun prepared(session: PlaybackSession) {
        val player = current.player?.takeIf { it.session === session } ?: return
        if (player.transport == Transport.PREPARING) current = current.copy(player = player.copy(transport = Transport.PLAYING))
    }

    fun completed(session: PlaybackSession) {
        val player = current.player?.takeIf { it.session === session && it.transport == Transport.PLAYING } ?: return
        current = current.copy(player = player.copy(transport = Transport.COMPLETED))
    }

    fun failed(session: PlaybackSession) {
        val player = current.player?.takeIf { it.session === session } ?: return
        val message = if (player.group.isPhoto) "图片加载失败" else "视频无法播放或文件未完成: ${player.group.file.name}"
        current = current.copy(player = player.copy(transport = Transport.FAILED), notice = PlaybackNotice(message))
    }

    private fun editable(session: PlaybackSession): PlaybackPlayer? = current.player?.takeIf {
        it.session === session && !it.group.isPhoto && current.edit == null && current.confirmation == null
    }

    fun askDelete(session: PlaybackSession) {
        if (editable(session)?.group?.entry?.locked != false) return
        pause()
        current = current.copy(confirmation = DeleteConfirmation(session))
    }

    fun cancelDelete(request: DeleteConfirmation) {
        if (current.confirmation === request) current = current.copy(confirmation = null)
    }

    fun confirmDelete(request: DeleteConfirmation): PlaybackEdit.Delete? {
        if (current.confirmation !== request || current.player?.session !== request.session) return null
        val edit = PlaybackEdit.Delete(request.session.identity)
        current = current.copy(confirmation = null, edit = edit)
        return edit
    }

    fun toggleLock(session: PlaybackSession): PlaybackEdit.SetLocked? {
        val player = editable(session) ?: return null
        val edit = PlaybackEdit.SetLocked(session.identity, !player.group.entry.locked)
        current = current.copy(edit = edit)
        return edit
    }

    fun snapshot(session: PlaybackSession, position: Int): PlaybackEdit.Snapshot? {
        if (editable(session) == null) return null
        val edit = PlaybackEdit.Snapshot(session.identity, position)
        current = current.copy(edit = edit)
        return edit
    }

    fun finished(edit: PlaybackEdit, result: PlaybackEditResult) {
        if (current.edit !== edit) return
        val message = when (result) {
            PlaybackEditResult.STALE -> "录像已更换，请重新选择"
            PlaybackEditResult.MISSING -> "录像已不存在"
            PlaybackEditResult.LOCKED -> "录像已锁定，请先解锁"
            PlaybackEditResult.IO -> "操作失败，请检查存储设备"
            PlaybackEditResult.APPLIED -> when (edit) {
                is PlaybackEdit.Delete -> "已删除"
                is PlaybackEdit.SetLocked -> if (edit.locked) "已锁定，循环录像不会覆盖此视频" else "已解锁，此视频可被循环覆盖"
                is PlaybackEdit.Snapshot -> "截图已保存到图片"
            }
        }
        val close = result == PlaybackEditResult.STALE || result == PlaybackEditResult.MISSING ||
            (result == PlaybackEditResult.APPLIED && edit is PlaybackEdit.Delete)
        current = current.copy(edit = null, player = if (close) null else current.player, notice = PlaybackNotice(message))
    }

    fun shown(notice: PlaybackNotice) {
        if (current.notice === notice) current = current.copy(notice = null)
    }
}
