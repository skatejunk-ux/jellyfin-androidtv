package org.jellyfin.androidtv.ui.playback.overlay.action

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.playback.PlaybackController
import org.jellyfin.androidtv.ui.playback.overlay.CustomPlaybackTransportControlGlue
import org.jellyfin.androidtv.ui.playback.overlay.VideoPlayerAdapter
import org.jellyfin.androidtv.ui.playback.canSearchRemoteSubtitles
import org.jellyfin.androidtv.ui.playback.deletableSubtitles
import org.jellyfin.androidtv.ui.playback.deleteSubtitle
import org.jellyfin.androidtv.ui.playback.searchRemoteSubtitles
import org.jellyfin.androidtv.ui.playback.setSubtitleIndex
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber

class ClosedCaptionsAction(
	context: Context,
	customPlaybackTransportControlGlue: CustomPlaybackTransportControlGlue,
) : CustomAction(context, customPlaybackTransportControlGlue) {
	private var popup: PopupMenu? = null

	init {
		initializeWithIcon(R.drawable.ic_select_subtitle)
	}

	override fun handleClickAction(
		playbackController: PlaybackController,
		videoPlayerAdapter: VideoPlayerAdapter,
		context: Context,
		view: View,
	) {
		if (playbackController.currentStreamInfo == null) {
			Timber.w("StreamInfo null trying to obtain subtitles")
			Toast.makeText(context, "Unable to obtain subtitle info", Toast.LENGTH_LONG).show()
			return
		}

		videoPlayerAdapter.leanbackOverlayFragment.setFading(false)
		removePopup()
		popup = PopupMenu(context, view, Gravity.END).apply {
			with(menu) {
				var order = 0
				add(0, -1, order++, context.getString(R.string.lbl_none)).apply {
					isChecked = playbackController.subtitleStreamIndex == -1
				}

				for (sub in playbackController.currentMediaSource.mediaStreams.orEmpty()) {
					if (sub.type != MediaStreamType.SUBTITLE) continue

					add(0, sub.index, order++, sub.displayTitle).apply {
						isChecked = sub.index == playbackController.subtitleStreamIndex
					}
				}

				setGroupCheckable(0, true, false)

				if (playbackController.canSearchRemoteSubtitles()) {
					add(1, SEARCH_ITEM_ID, order++, context.getString(R.string.subtitle_search))
				}

				if (playbackController.deletableSubtitles().isNotEmpty()) {
					add(1, DELETE_ITEM_ID, order++, context.getString(R.string.subtitle_delete))
				}
			}
			var searching = false
			setOnDismissListener {
				if (!searching) videoPlayerAdapter.leanbackOverlayFragment.setFading(true)
				popup = null
			}
			setOnMenuItemClickListener { item ->
				if (item.itemId == SEARCH_ITEM_ID) {
					searching = true
					playbackController.searchRemoteSubtitles(playbackController.fragment.requireContext()) {
						videoPlayerAdapter.leanbackOverlayFragment.setFading(true)
					}
				} else if (item.itemId == DELETE_ITEM_ID) {
					searching = true
					playbackController.deleteSubtitle(playbackController.fragment.requireContext()) {
						videoPlayerAdapter.leanbackOverlayFragment.setFading(true)
					}
				} else {
					playbackController.setSubtitleIndex(item.itemId)
				}
				true
			}
		}
		popup?.show()
	}

	private companion object {
		const val SEARCH_ITEM_ID = -2
		const val DELETE_ITEM_ID = -3
	}

	fun removePopup() {
		popup?.dismiss()
	}
}
