/*
 *
 *   Copyright 2023 Einstein Blanco
 *
 *   Licensed under the GNU General Public License v3.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       https://www.gnu.org/licenses/gpl-3.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *
 */
package com.android.geto.platform.appupdate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.android.geto.domain.common.dispatcher.Dispatcher
import com.android.geto.domain.common.dispatcher.GetoDispatchers
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Checks the latest GitHub release, downloads its APK, and starts the system installer.
 * A release counts as newer when it was published after this app was last installed or updated.
 */
@Singleton
class AppUpdater @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:Dispatcher(GetoDispatchers.IO) private val ioDispatcher: CoroutineDispatcher,
) {

    sealed interface CheckResult {
        data class Available(
            val tag: String,
            val apkName: String,
            val downloadUrl: String,
        ) : CheckResult

        data object UpToDate : CheckResult

        data class Failed(val message: String) : CheckResult
    }

    suspend fun checkForUpdate(): CheckResult = withContext(ioDispatcher) {
        try {
            val release = getJson(LATEST_RELEASE_URL)

            val publishedAt = parseIsoTime(release.getString("published_at"))
            val installedAt = context.packageManager
                .getPackageInfo(context.packageName, 0)
                .lastUpdateTime

            val assets = release.getJSONArray("assets")
            val apk = (0 until assets.length())
                .map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?: return@withContext CheckResult.Failed("the latest release has no APK")

            if (publishedAt > installedAt) {
                CheckResult.Available(
                    tag = release.getString("tag_name"),
                    apkName = apk.getString("name"),
                    downloadUrl = apk.getString("browser_download_url"),
                )
            } else {
                CheckResult.UpToDate
            }
        } catch (e: Exception) {
            CheckResult.Failed(e.message ?: "unknown error")
        }
    }

    suspend fun download(update: CheckResult.Available): File = withContext(ioDispatcher) {
        val dir = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }

        val file = File(dir, update.apkName)

        val connection = URL(update.downloadUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("download responded with ${connection.responseCode}")
            }

            connection.inputStream.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }

        file
    }

    fun canInstallPackages(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
        context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesIntent(): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun installIntent(apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)

        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun getJson(url: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("GitHub responded with ${connection.responseCode}")
            }

            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun parseIsoTime(value: String): Long = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .parse(value)?.time ?: throw IOException("bad date: $value")

    companion object {
        private const val LATEST_RELEASE_URL = "https://api.github.com/repos/realUjanSen/Geto/releases/latest"
        private const val UPDATE_DIR = "updates"
    }
}
