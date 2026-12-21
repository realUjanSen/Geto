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
package com.android.geto.platform.launcherapps

import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.Process.myUserHandle
import android.os.UserHandle
import com.android.geto.domain.common.dispatcher.Dispatcher
import com.android.geto.domain.common.dispatcher.GetoDispatchers.Default
import com.android.geto.domain.model.LauncherAppsActivityInfo
import com.android.geto.domain.platform.LauncherAppsWrapper
import com.android.geto.domain.platform.PackageManagerWrapper
import com.android.geto.platform.drawable.AndroidDrawableWrapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

internal class DefaultLauncherAppsWrapper @Inject constructor(
    @param:Dispatcher(Default) private val defaultDispatcher: CoroutineDispatcher,
    @param:ApplicationContext private val context: Context,
    private val androidDrawableWrapper: AndroidDrawableWrapper,
    private val packageManagerWrapper: PackageManagerWrapper,
) : LauncherAppsWrapper,
    AndroidLauncherAppsWrapper {
    private val launcherApps =
        context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps

    private val cacheDir = File(context.cacheDir, "launcher_apps").apply { mkdirs() }
    private val iconsDir = File(cacheDir, "icons").apply { mkdirs() }
    private val indexFile = File(cacheDir, "index.json")

    override fun getActivityListFlow(): Flow<List<LauncherAppsActivityInfo>> = callbackFlow {
        val refreshMutex = Mutex()

        // Emit the cached list right away so the screen does not wait for a full rebuild.
        var current: List<LauncherAppsActivityInfo> = readCache()
        if (current.isNotEmpty()) trySend(current)

        suspend fun refresh() = refreshMutex.withLock {
            val fresh = buildActivityList(previous = current.associateBy { it.componentName })
            current = fresh
            writeCache(fresh)
            trySend(fresh)
        }

        launch { refresh() }

        val callback = object : LauncherApps.Callback() {

            override fun onPackageAdded(packageName: String?, user: UserHandle?) {
                launch { refresh() }
            }

            override fun onPackageRemoved(packageName: String?, user: UserHandle?) {
                launch { refresh() }
            }

            override fun onPackageChanged(packageName: String?, user: UserHandle?) {
                launch { refresh() }
            }

            override fun onPackagesAvailable(
                packageNames: Array<out String>?,
                user: UserHandle?,
                replacing: Boolean,
            ) {
                launch { refresh() }
            }

            override fun onPackagesUnavailable(
                packageNames: Array<out String>?,
                user: UserHandle?,
                replacing: Boolean,
            ) {
                launch { refresh() }
            }
        }

        launcherApps.registerCallback(
            callback,
            Handler(Looper.getMainLooper()),
        )

        awaitClose {
            launcherApps.unregisterCallback(callback)
        }
    }.distinctUntilChanged().flowOn(defaultDispatcher)

    /**
     * Builds the list from the system. Icons are only encoded again when an app is new
     * or its update time or label changed. Unchanged apps reuse the cached icon.
     */
    private suspend fun buildActivityList(
        previous: Map<String, LauncherAppsActivityInfo>,
    ): List<LauncherAppsActivityInfo> = launcherApps.getActivityList(null, myUserHandle()).map { info ->
        currentCoroutineContext().ensureActive()

        val componentName = info.componentName.flattenToString()
        val packageName = info.applicationInfo.packageName
        val label = info.label.toString()
        val lastUpdateTime = packageManagerWrapper.getLastInstallTime(packageName = packageName)

        val cached = previous[componentName]

        val cachedIcon = cached?.activityIcon
        val icon: ByteArray = if (
            cached != null &&
            cachedIcon != null &&
            cached.lastUpdateTime == lastUpdateTime &&
            cached.activityLabel == label
        ) {
            cachedIcon
        } else {
            androidDrawableWrapper.toByteArray(drawable = info.getIcon(0))
        }

        val iconFile = File(iconsDir, iconFileName(componentName, lastUpdateTime))
        if (!iconFile.exists()) iconFile.writeBytes(icon)

        LauncherAppsActivityInfo(
            componentName = componentName,
            packageName = packageName,
            activityIcon = icon,
            activityLabel = label,
            firstInstallTime = info.firstInstallTime,
            lastUpdateTime = lastUpdateTime,
            isSystem = packageManagerWrapper.isSystem(flags = info.applicationInfo.flags),
        )
    }

    private fun readCache(): List<LauncherAppsActivityInfo> {
        if (!indexFile.exists()) return emptyList()

        return try {
            val array = JSONArray(indexFile.readText())
            List(array.length()) { index ->
                val json = array.getJSONObject(index)
                val componentName = json.getString("componentName")
                val lastUpdateTime = json.getLong("lastUpdateTime")

                LauncherAppsActivityInfo(
                    componentName = componentName,
                    packageName = json.getString("packageName"),
                    activityIcon = File(iconsDir, iconFileName(componentName, lastUpdateTime))
                        .takeIf { it.exists() }
                        ?.readBytes(),
                    activityLabel = json.getString("activityLabel"),
                    firstInstallTime = json.getLong("firstInstallTime"),
                    lastUpdateTime = lastUpdateTime,
                    isSystem = json.getBoolean("isSystem"),
                )
            }
        } catch (_: Exception) {
            // A broken cache is ignored and rebuilt from the system.
            emptyList()
        }
    }

    private fun writeCache(list: List<LauncherAppsActivityInfo>) {
        val array = JSONArray()
        list.forEach { info ->
            array.put(
                JSONObject().apply {
                    put("componentName", info.componentName)
                    put("packageName", info.packageName)
                    put("activityLabel", info.activityLabel)
                    put("firstInstallTime", info.firstInstallTime)
                    put("lastUpdateTime", info.lastUpdateTime)
                    put("isSystem", info.isSystem)
                },
            )
        }

        val tempFile = File(cacheDir, "index.tmp")
        tempFile.writeText(array.toString())
        tempFile.renameTo(indexFile)

        // Remove icons for apps that are no longer installed.
        val keep = list.map { iconFileName(it.componentName, it.lastUpdateTime) }.toSet()
        iconsDir.listFiles()?.forEach { file ->
            if (file.name !in keep) file.delete()
        }
    }

    private fun iconFileName(componentName: String, lastUpdateTime: Long): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(componentName.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "${hash}_$lastUpdateTime.png"
    }

    override fun startMainActivity(componentName: String) {
        try {
            launcherApps.startMainActivity(
                ComponentName.unflattenFromString(componentName),
                myUserHandle(),
                null,
                null,
            )
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }
}
