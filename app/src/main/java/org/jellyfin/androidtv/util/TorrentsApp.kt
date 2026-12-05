package org.jellyfin.androidtv.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import org.jellyfin.androidtv.R
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber

/**
 * Link to the separate "Torrents" TV app (nl.thuis.qbittorrenttv), a remote for qBittorrent on the home PC.
 * It is opened with deep links:
 * qbittorrenttv://title/{movie|tv}/{tmdbId}, qbittorrenttv://search/{text}, qbittorrenttv://downloads
 */
object TorrentsApp {
	const val PACKAGE = "nl.thuis.qbittorrenttv"
	private const val SCHEME = "qbittorrenttv"

	@JvmStatic
	fun isInstalled(context: Context): Boolean = try {
		context.packageManager.getPackageInfo(PACKAGE, 0)
		true
	} catch (_: PackageManager.NameNotFoundException) {
		false
	}

	@JvmStatic
	fun openTitle(context: Context, isSeries: Boolean, tmdbId: String) =
		open(context, Uri.parse("$SCHEME://title/${if (isSeries) "tv" else "movie"}/${Uri.encode(tmdbId)}"))

	@JvmStatic
	fun openSearch(context: Context, query: String) =
		open(context, Uri.parse("$SCHEME://search/${Uri.encode(query.trim())}"))

	@JvmStatic
	fun openDownloads(context: Context) = open(context, Uri.parse("$SCHEME://downloads"))

	/** TMDB id of a movie or series item, if the server knows it. */
	@JvmStatic
	fun tmdbId(item: BaseItemDto?): String? = item?.providerIds
		?.entries
		?.firstOrNull { it.key.equals("Tmdb", ignoreCase = true) }
		?.value
		?.takeIf { it.isNotBlank() }

	/** Movie or series: title page in Torrents; otherwise (or without TMDB id) a search on the name. */
	@JvmStatic
	fun openItem(context: Context, item: BaseItemDto, fallbackName: String? = null) {
		val isSeries = item.type == BaseItemKind.SERIES
		val id = tmdbId(item)
		if (id != null && (isSeries || item.type == BaseItemKind.MOVIE)) openTitle(context, isSeries, id)
		else openSearch(context, fallbackName ?: item.seriesName ?: item.name.orEmpty())
	}

	private fun open(context: Context, uri: Uri) {
		val intent = Intent(Intent.ACTION_VIEW, uri)
			.setPackage(PACKAGE)
			.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		try {
			context.startActivity(intent)
		} catch (err: ActivityNotFoundException) {
			Timber.w(err, "Torrents app not available")
			Toast.makeText(context, R.string.torrents_not_installed, Toast.LENGTH_LONG).show()
		}
	}
}
