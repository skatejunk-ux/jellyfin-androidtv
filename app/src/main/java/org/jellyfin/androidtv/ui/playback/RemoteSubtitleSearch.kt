package org.jellyfin.androidtv.ui.playback

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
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
import java.text.NumberFormat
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
			findLanguage("nl"),
			findLanguage("en"),
			findLanguage(userRepository.currentUser.value?.configuration?.subtitleLanguagePreference),
			findLanguage(Locale.getDefault().language),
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

private val releaseSources = listOf(
	Regex("""(?i)\b(bd|br)?remux\b""") to "BluRay Remux",
	Regex("""(?i)\b(blu-?ray|bdrip|brrip|bd)\b""") to "BluRay",
	Regex("""(?i)\bweb-?dl\b""") to "WEB-DL",
	Regex("""(?i)\bweb-?rip\b""") to "WEBRip",
	Regex("""(?i)\bhdtv\b""") to "HDTV",
	Regex("""(?i)\bhdrip\b""") to "HDRip",
	Regex("""(?i)\b(dvdrip|dvd)\b""") to "DVD",
	Regex("""(?i)\bweb\b""") to "WEB",
)

private val streamingServices = mapOf(
	"AMZN" to "Amazon", "NF" to "Netflix", "DSNP" to "Disney+", "ATVP" to "Apple TV+",
	"HMAX" to "Max", "MAX" to "Max", "HULU" to "Hulu", "PCOK" to "Peacock", "PMTP" to "Paramount+",
	"SKST" to "SkyShowtime", "VDL" to "Videoland",
)

/**
 * Turn a scene release name like "Some.Movie.2023.1080p.AMZN.WEB-DL.DDP5.1.H.264-GROUP.srt"
 * into something readable like "WEB-DL · 1080p · Amazon · GROUP".
 */
private fun prettyReleaseName(raw: String): String {
	val name = raw.trim().replace(Regex("""(?i)\.(srt|ass|ssa|sub|vtt|smi|zip)$"""), "")
	val words = name.replace(Regex("""[._]+"""), " ")
	val tokens = words.split(' ', '-', '[', ']', '(', ')').filter { it.isNotBlank() }

	val parts = buildList {
		Regex("""(?i)\bS(\d{1,2})E(\d{1,3})\b""").find(words)?.let { add("S${it.groupValues[1].padStart(2, '0')}E${it.groupValues[2].padStart(2, '0')}") }
		releaseSources.firstOrNull { (regex, _) -> regex.containsMatchIn(words) }?.let { add(it.second) }
		Regex("""(?i)\b(2160p|1080p|720p|576p|480p|4k|uhd)\b""").find(words)?.let {
			add(when (it.value.lowercase()) { "4k", "uhd" -> "2160p"; else -> it.value.lowercase() })
		}
		tokens.firstNotNullOfOrNull { streamingServices[it.uppercase()].takeIf { _ -> it == it.uppercase() } }?.let { add(it) }
		Regex("""-([A-Za-z0-9]{2,})(\[[^\]]*])?$""").find(name)?.groupValues?.get(1)
			?.takeUnless { it.equals("dl", true) || it.equals("rip", true) }
			?.let { add(it) }
	}

	if (parts.size >= 2) return parts.joinToString(" · ")

	// Not a recognisable release name, show it cleaned up instead
	val cleaned = words.replace(Regex("""\s+"""), " ").trim()
	return if (cleaned.length > 70) cleaned.take(67).trimEnd() + "…" else cleaned
}

private fun RemoteSubtitleInfo.label(context: Context): CharSequence {
	val title = prettyReleaseName(name ?: id.orEmpty())
	val details = buildList {
		if (isHashMatch == true) add(context.getString(R.string.subtitle_search_hash_match))
		format?.let { add(it.uppercase()) }
		downloadCount?.let { add(context.getString(R.string.subtitle_search_downloads, NumberFormat.getIntegerInstance().format(it))) }
		if (hearingImpaired == true) add(context.getString(R.string.subtitle_search_hearing_impaired))
		if (forced == true) add(context.getString(R.string.subtitle_search_forced))
		if (machineTranslated == true || aiTranslated == true) add(context.getString(R.string.subtitle_search_machine_translated))
		providerName?.let { add(it) }
	}.joinToString(" · ")

	return SpannableStringBuilder()
		.append(title, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
		.append('\n')
		.append(details, RelativeSizeSpan(0.8f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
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
			.setItems(results.map { it.label(context) }.toTypedArray()) { _, which ->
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
				api.downloadRemoteSubtitleAndAwait(itemId, mediaSourceId, requireNotNull(subtitle.id))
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

/**
 * Download a remote subtitle on the server and wait until the new stream shows up.
 * Returns the new stream, or null when the server has not picked it up in time.
 */
private suspend fun ApiClient.downloadRemoteSubtitleAndAwait(
	itemId: UUID,
	mediaSourceId: String?,
	subtitleId: String,
): MediaStream? {
	val before = subtitleStreams(itemId, mediaSourceId)
	val knownPaths = before.mapNotNull { it.path }.toSet()
	val knownIndexes = before.map { it.index }.toSet()

	subtitleApi.downloadRemoteSubtitles(itemId, subtitleId)

	// The server saves the file and queues a metadata refresh, wait for the new stream to show up
	var found: MediaStream? = null
	repeat(30) {
		if (found != null) return@repeat
		delay(1_000)
		val after = subtitleStreams(itemId, mediaSourceId)
		found = after.firstOrNull { it.isExternal && it.path != null && it.path !in knownPaths }
			?: after.firstOrNull { it.index !in knownIndexes }
	}
	return found
}

// Items already checked for automatic subtitle download in this app session, so a restart does not search again
private val autoSubtitleCheckedItems = mutableSetOf<UUID>()
private val wantedSubtitleLanguages = listOf("nld" to setOf("nld", "dut", "nl"), "eng" to setOf("eng", "en"))

/**
 * Called when a video starts. If the item has no Dutch or English subtitle, search for one
 * (Dutch first, then English), download the best match and switch playback to it.
 */
fun PlaybackController.autoDownloadMissingSubtitles() {
	if (!canSearchRemoteSubtitles()) return
	val itemId = currentlyPlayingItem?.id ?: return
	if (!autoSubtitleCheckedItems.add(itemId)) return

	val mediaSourceId = currentMediaSource?.id
	val streams = currentMediaSource?.mediaStreams.orEmpty().filter { it.type == MediaStreamType.SUBTITLE }
	val hasWanted = streams.any { stream ->
		val language = stream.language?.lowercase() ?: return@any false
		wantedSubtitleLanguages.any { (_, codes) -> language in codes }
	}
	if (hasWanted) return

	val api by fragment.inject<ApiClient>()
	val startIndex = subtitleStreamIndex

	fragment.lifecycleScope.launch {
		for ((code, _) in wantedSubtitleLanguages) {
			val best = runCatching {
				withContext(Dispatchers.IO) { api.subtitleApi.searchRemoteSubtitles(itemId, code).content }
			}.onFailure {
				Timber.e(it, "Automatic subtitle search failed for %s", code)
			}.getOrNull()
				?.filter { it.id != null }
				?.maxWithOrNull(
					compareBy<RemoteSubtitleInfo> { it.isHashMatch == true }.thenBy { it.downloadCount ?: 0 },
				)
			if (best == null) {
				Timber.i("No automatic subtitle found for %s", code)
				continue
			}

			val stream = runCatching {
				withContext(Dispatchers.IO) {
					api.downloadRemoteSubtitleAndAwait(itemId, mediaSourceId, requireNotNull(best.id))
				}
			}.onFailure {
				Timber.e(it, "Automatic subtitle download failed for %s", code)
			}.getOrNull() ?: continue

			// Only switch when the item is still playing and the user did not pick another subtitle meanwhile
			if (currentlyPlayingItem?.id != itemId || subtitleStreamIndex != startIndex) return@launch
			Timber.i("Automatically downloaded %s subtitle as stream %d, restarting playback with it", code, stream.index)
			Toast.makeText(fragment.requireContext(), R.string.subtitle_search_done, Toast.LENGTH_SHORT).show()
			restartWithSubtitle(stream.index)
			return@launch
		}
	}
}

/**
 * External subtitle files of the current item that can be deleted from the server.
 */
fun PlaybackController.deletableSubtitles(): List<MediaStream> =
	if (!canSearchRemoteSubtitles()) emptyList()
	else currentMediaSource?.mediaStreams.orEmpty()
		.filter { it.type == MediaStreamType.SUBTITLE && it.isExternal && it.path != null }

/**
 * Let the user pick an external subtitle file and delete it from the server.
 */
fun PlaybackController.deleteSubtitle(context: Context, onFinished: () -> Unit = {}) {
	val api by fragment.inject<ApiClient>()
	val itemId = currentlyPlayingItem?.id ?: return onFinished()
	val streams = deletableSubtitles()
	if (streams.isEmpty()) {
		Toast.makeText(context, R.string.subtitle_delete_none, Toast.LENGTH_LONG).show()
		return onFinished()
	}

	var picked = false
	AlertDialog.Builder(context)
		.setTitle(R.string.subtitle_delete)
		.setItems(streams.map { it.displayTitle ?: it.path!!.fileName() }.toTypedArray()) { _, which ->
			picked = true
			val stream = streams[which]
			var confirmed = false
			AlertDialog.Builder(context)
				.setMessage(context.getString(R.string.subtitle_delete_confirm, stream.path!!.fileName()))
				.setNegativeButton(R.string.lbl_no, null)
				.setPositiveButton(R.string.lbl_yes) { _, _ ->
					confirmed = true
					fragment.lifecycleScope.launch {
						runCatching {
							withContext(Dispatchers.IO) { api.subtitleApi.deleteSubtitle(itemId, stream.index) }
						}.onSuccess {
							Toast.makeText(context, R.string.subtitle_delete_done, Toast.LENGTH_SHORT).show()
							// Restart so the subtitle list is fetched again; keep the current subtitle unless it was deleted
							val current = subtitleStreamIndex
							restartWithSubtitle(if (current == stream.index) -1 else current)
						}.onFailure {
							Timber.e(it, "Failed to delete subtitle")
							Toast.makeText(context, R.string.subtitle_delete_failed, Toast.LENGTH_LONG).show()
						}
						onFinished()
					}
				}
				.setOnDismissListener { if (!confirmed) onFinished() }
				.show()
		}
		.setOnDismissListener { if (!picked) onFinished() }
		.show()
}

private fun String.fileName() = substringAfterLast('/').substringAfterLast('\\')
