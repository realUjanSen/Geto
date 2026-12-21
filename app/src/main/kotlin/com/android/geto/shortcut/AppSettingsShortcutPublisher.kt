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
package com.android.geto.shortcut

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import com.android.geto.activity.shortcut.ShortcutActivity
import com.android.geto.common.ApplicationScope
import com.android.geto.domain.common.dispatcher.Dispatcher
import com.android.geto.domain.common.dispatcher.GetoDispatchers
import com.android.geto.domain.model.AppSetting
import com.android.geto.domain.platform.ShortcutManagerCompatWrapper.Companion.SHORTCUT_EXTRA_COMPONENT_NAME
import com.android.geto.domain.repository.AppSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Publishes a launcher shortcut for every app that has at least one enabled setting.
 * Long-pressing the Geto icon shows these shortcuts. Tapping one runs that app's settings
 * through [ShortcutActivity], the same flow as the run button.
 */
@Singleton
class AppSettingsShortcutPublisher @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettingsRepository: AppSettingsRepository,
    @param:ApplicationScope private val appScope: CoroutineScope,
    @param:Dispatcher(GetoDispatchers.Default) private val defaultDispatcher: CoroutineDispatcher,
) {

    fun start() {
        appScope.launch(defaultDispatcher) {
            appSettingsRepository.appSettingsFlow
                .map { settings -> componentsWithEnabledSettings(settings = settings) }
                .distinctUntilChanged()
                .collect { componentNames -> publish(componentNames = componentNames) }
        }
    }

    private fun componentsWithEnabledSettings(settings: List<AppSetting>): List<String> = settings
        .groupBy { it.componentName }
        .filterValues { group -> group.any { it.enabled } }
        .keys
        .toList()

    private fun publish(componentNames: List<String>) {
        val packageManager = context.packageManager
        val maxCount = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)

        val shortcuts = componentNames.take(maxCount).mapNotNull { componentName ->
            try {
                val component = ComponentName.unflattenFromString(componentName)
                    ?: return@mapNotNull null

                val label = packageManager
                    .getActivityInfo(component, 0)
                    .loadLabel(packageManager)
                    .toString()

                val icon = IconCompat.createWithBitmap(
                    packageManager.getActivityIcon(component).toBitmap(ICON_SIZE_PX, ICON_SIZE_PX),
                )

                ShortcutInfoCompat.Builder(context, componentName)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .setIcon(icon)
                    .setIntent(
                        Intent(context, ShortcutActivity::class.java).apply {
                            action = Intent.ACTION_VIEW
                            putExtra(SHORTCUT_EXTRA_COMPONENT_NAME, componentName)
                        },
                    )
                    .build()
            } catch (_: PackageManager.NameNotFoundException) {
                // The app was uninstalled, so its shortcut is skipped.
                null
            }
        }

        // Replaces the full set. An empty list clears the old shortcuts.
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }

    companion object {
        private const val ICON_SIZE_PX = 192
    }
}
