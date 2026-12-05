package org.jellyfin.androidtv.ui.settings.screen

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.navigation.focus.focusKey
import org.jellyfin.androidtv.ui.settings.Routes
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.koin.compose.koinInject
import timber.log.Timber

@Composable
fun SettingsMainScreen() {
	val router = LocalRouter.current
	val context = LocalContext.current
	val scope = rememberCoroutineScope()
	val api = koinInject<ApiClient>()
	val userRepository = koinInject<UserRepository>()
	val currentUser by userRepository.currentUser.collectAsState()
	val isAdministrator = currentUser?.policy?.isAdministrator == true

	SettingsColumn {
		item {
			ListSection(
				overlineContent = { Text(stringResource(R.string.app_name).uppercase()) },
				headingContent = { Text(stringResource(R.string.settings)) },
				captionContent = { Text(stringResource(R.string.settings_description)) },
			)
		}

		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_users), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_login)) },
				onClick = { router.push(Routes.AUTHENTICATION) },
				modifier = Modifier.focusKey(Routes.AUTHENTICATION),
			)
		}

		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_adjust), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_customization)) },
				onClick = { router.push(Routes.CUSTOMIZATION) },
				modifier = Modifier.focusKey(Routes.CUSTOMIZATION),
			)
		}

		// TODO: Temporarily added to root - should be accessed via customization screen instead
		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_photos), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_screensaver)) },
				onClick = { router.push(Routes.CUSTOMIZATION_SCREENSAVER) },
				modifier = Modifier.focusKey(Routes.CUSTOMIZATION_SCREENSAVER),
			)
		}

		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_next), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_playback)) },
				onClick = { router.push(Routes.PLAYBACK) },
				modifier = Modifier.focusKey(Routes.PLAYBACK),
			)
		}

		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_error), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_telemetry_category)) },
				onClick = { router.push(Routes.TELEMETRY) },
				modifier = Modifier.focusKey(Routes.TELEMETRY),
			)

		}

		if (isAdministrator) {
			item {
				ListSection(headingContent = { Text(stringResource(R.string.server_admin)) })
			}

			item {
				ListButton(
					leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
					headingContent = { Text(stringResource(R.string.server_scan_libraries)) },
					onClick = {
						runServerAction(scope, context, R.string.server_scan_libraries_started) {
							api.libraryApi.refreshLibrary()
						}
					},
				)
			}

			item {
				ListButton(
					leadingContent = { Icon(painterResource(R.drawable.ic_loop), contentDescription = null) },
					headingContent = { Text(stringResource(R.string.server_restart)) },
					onClick = {
						AlertDialog.Builder(context)
							.setMessage(R.string.server_restart_confirm)
							.setNegativeButton(R.string.lbl_no, null)
							.setPositiveButton(R.string.lbl_yes) { _, _ ->
								runServerAction(scope, context, R.string.server_restart_started) {
									api.systemApi.restartApplication()
								}
							}
							.show()
					},
				)
			}
		}

		item {
			ListButton(
				leadingContent = { Icon(painterResource(R.drawable.ic_jellyfin), contentDescription = null) },
				headingContent = { Text(stringResource(R.string.pref_about_title)) },
				onClick = { router.push(Routes.ABOUT) },
				modifier = Modifier.focusKey(Routes.ABOUT),
			)
		}
	}
}

private fun runServerAction(
	scope: CoroutineScope,
	context: Context,
	successMessage: Int,
	action: suspend () -> Unit,
) = scope.launch {
	runCatching { withContext(Dispatchers.IO) { action() } }
		.onSuccess { Toast.makeText(context, successMessage, Toast.LENGTH_SHORT).show() }
		.onFailure {
			Timber.e(it, "Server action failed")
			Toast.makeText(context, R.string.server_action_failed, Toast.LENGTH_LONG).show()
		}
}
