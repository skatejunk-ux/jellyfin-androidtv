package org.jellyfin.androidtv.ui.playback

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.localizationApi
import org.jellyfin.sdk.api.client.extensions.subtitleApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.RemoteSubtitleInfo
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.Locale
import java.util.UUID

private data class SubtitleLanguage(val code: String, val name: String)

/**
 * Whether the current user may search and download subtitles via the server.
 */
fun PlaybackController.canSearchRemoteSubtitles(): Boolean {
	if (isLiveTv || currentlyPlayingItem == null) return false
	val userRepository by fragment.inject<UserRepository>()
	val policy = userRepository.currentUser.value?.policy ?: return false
	return policy.enableSubtitleManagement || policy.isAdministrator
}

/**
 * Let the user pick a language, search subtitles on the server's subtitle providers,
 * download the chosen one and switch playback to it.
 */
fun PlaybackController.searchRemoteSubtitles(context: Context, onFinished: () -> Unit = {}) {
	val api by fragment.inject<ApiClient>()
	val userRepository by fragment.inject<UserRepository>()
	val item = currentlyPlayingItem ?: return onFinished()
	val itemId = item.id
	val mediaSourceId = currentMediaSource?.id

	fragment.lifecycleScope.launch {
		val cultures = runCatching {
			withContext(Dispatchers.IO) { api.localizationApi.getCultures().content }
		}.getOrElse {
			Timber.e(it, "Failed to load cultures")
			emptyList()
		}

		val allLanguages = cultures
			.mapNotNull { culture ->
				val code = culture.threeLetterIsoLanguageName ?: return@mapNotNull null
				// Show the language name in the device language when possible (server names are English)
				val localName = Locale.forLanguageTag(culture.twoLetterIsoLanguageName).let { locale ->
					locale.getDisplayLanguage(Locale.getDefault()).takeIf { it.isNotBlank() && it != culture.twoLetterIsoLanguageName }
				}
				SubtitleLanguage(code, localName?.replaceFirstChar { it.titlecase(Locale.getDefault()) } ?: culture.displayName)
			}
			.distinctBy { it.code }
			.sortedBy { it.name.lowercase() }

		fun findLanguage(code: String?): SubtitleLanguage? {
			if (code.isNullOrBlank()) return null
			val culture = cultures.firstOrNull { c ->
				c.threeLetterIsoLanguageName.equals(code, true) ||
					c.twoLetterIsoLanguageName.equals(code, true) ||
					c.threeLetterIsoLanguageNames.any { it.equals(code, true) }
			} ?: return null
			return allLanguages.firstOrNull { it.code == culture.threeLetterIsoLanguageName }
		}

		val preferred = listOfNotNull(
			findLanguage(userRepository.currentUser.value?.configuration?.subtitleLanguagePreference),
			findLanguage(Locale.getDefault().language),
			findLanguage("eng"),
		).distinctBy { it.code }
			.ifEmpty { listOf(SubtitleLanguage(Locale.getDefault().isO3Language, Locale.getDefault().displayLanguage)) }

		showLanguagePicker(context, preferred, allLanguages, onFinished) { language ->
			search(context, api, itemId, mediaSourceId, language, onFinished)
		}
	}
}

private fun showLanguagePicker(
	context: Context,
	preferred: List<SubtitleLanguage>,
	all: List<SubtitleLanguage>,
	onCancel: () -> Unit,
	onPicked: (SubtitleLanguage) -> Unit,
) {
	val labels = preferred.map { it.name } +
		if (all.isNotEmpty()) listOf(context.getString(R.string.subtitle_search_other_language)) else emptyList()

	var picked = false
	AlertDialog.Builder(context)
		.setTitle(R.string.subtitle_search_language)
		.setItems(labels.toTypedArray()) { _, which ->
			picked = true
			if (which < preferred.size) {
				onPicked(preferred[which])
			} else {
				AlertDialog.Builder(context)
					.setTitle(R.string.subtitle_search_language)
					.setItems(all.map { it.name }.toTypedArray()) { _, index -> onPicked(all[index]) }
					.setOnCancelListener { onCancel() }
					.show()
			}
		}
		.setOnDismissListener { if (!picked) onCancel() }
		.show()
}

private fun progressDialog(context: Context, message: Int) = AlertDialog.Builder(context)
	.setMessage(message)
	.setCancelable(false)
	.show()

private fun RemoteSubtitleInfo.label(): String {
	val flags = buildList {
		if (isHashMatch == true) add("✓")
		format?.let { add(it.uppercase()) }
		providerName?.let { add(it) }
		downloadCount?.let { add("↓$it") }
		if (hearingImpaired == true) add("SDH")
		if (forced == true) add("forced")
		if (machineTranslated == true || aiTranslated == true) add("MT")
	}
	return "${name ?: id}\n${flags.joinToString(" · ")}"
}

private fun PlaybackController.search(
	context: Context,
	api: ApiClient,
	itemId: UUID,
	mediaSourceId: String?,
	language: SubtitleLanguage,
	onFinished: () -> Unit,
) {
	val progress = progressDialog(context, R.string.subtitle_search_searching)

	fragment.lifecycleScope.launch {
		val result = runCatching {
			withContext(Dispatchers.IO) {
				api.subtitleApi.searchRemoteSubtitles(itemId, language.code).content
			}
		}
		progress.dismiss()

		val results = result.getOrElse {
			Timber.e(it, "Subtitle search failed")
			Toast.makeText(context, R.string.subtitle_search_failed, Toast.LENGTH_LONG).show()
			return@launch onFinished()
		}.filter { it.id != null }
			.sortedWith(compareByDescending<RemoteSubtitleInfo> { it.isHashMatch == true }.thenByDescending { it.downloadCount ?: 0 })

		if (results.isEmpty()) {
			Toast.makeText(context, context.getString(R.string.subtitle_search_none, language.name), Toast.LENGTH_LONG).show()
			return@launch onFinished()
		}

		var picked = false
		AlertDialog.Builder(context)
			.setTitle(context.getString(R.string.subtitle_search_results, language.name, results.size))
			.setItems(results.map { it.label() }.toTypedArray()) { _, which ->
				picked = true
				download(context, api, itemId, mediaSourceId, results[which], onFinished)
			}
			.setOnDismissListener { if (!picked) onFinished() }
			.show()
	}
}

private suspend fun ApiClient.subtitleStreams(itemId: UUID, mediaSourceId: String?): List<MediaStream> {
	val item = userLibraryApi.getItem(itemId).content
	val streams = item.mediaSources?.firstOrNull { it.id == mediaSourceId }?.mediaStreams
		?: item.mediaStreams
	return streams.orEmpty().filter { it.type == MediaStreamType.SUBTITLE }
}

private fun PlaybackController.download(
	context: Context,
	api: ApiClient,
	itemId: UUID,
	mediaSourceId: String?,
	subtitle: RemoteSubtitleInfo,
	onFinished: () -> Unit,
) {
	val progress = progressDialog(context, R.string.subtitle_search_downloading)

	fragment.lifecycleScope.launch {
		val newStream = runCatching {
			withContext(Dispatchers.IO) {
				val before = api.subtitleStreams(itemId, mediaSourceId)
				val knownPaths = before.mapNotNull { it.path }.toSet()
				val knownIndexes = before.map { it.index }.toSet()

				api.subtitleApi.downloadRemoteSubtitles(itemId, requireNotNull(subtitle.id))

				// The server saves the file and queues a metadata refresh, wait for the new stream to show up
				var found: MediaStream? = null
				repeat(30) {
					if (found != null) return@repeat
					delay(1_000)
					val after = api.subtitleStreams(itemId, mediaSourceId)
					found = after.firstOrNull { it.isExternal && it.path != null && it.path !in knownPaths }
						?: after.firstOrNull { it.index !in knownIndexes }
				}
				found
			}
		}
		progress.dismiss()

		newStream.fold(
			onSuccess = { stream ->
				if (stream == null) {
					Toast.makeText(context, R.string.subtitle_search_saved_not_found, Toast.LENGTH_LONG).show()
				} else {
					Timber.i("Downloaded subtitle is stream ${stream.index}, restarting playback with it")
					Toast.makeText(context, R.string.subtitle_search_done, Toast.LENGTH_SHORT).show()
					restartWithSubtitle(stream.index)
				}
			},
			onFailure = {
				Timber.e(it, "Subtitle download failed")
				Toast.makeText(context, R.string.subtitle_search_download_failed, Toast.LENGTH_LONG).show()
			},
		)
		onFinished()
	}
}

private fun PlaybackController.restartWithSubtitle(index: Int) {
	// Restart the stream so the playback info (and its subtitle list) is fetched again
	refreshCurrentPosition()
	val position = mCurrentPosition
	stop()
	burningSubs = false
	play(position, index)
}
