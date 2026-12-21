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
package com.android.geto.feature.settings

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.android.geto.domain.model.Theme
import com.android.geto.domain.repository.UserDataRepository
import com.android.geto.platform.appupdate.AppUpdater
import com.android.geto.platform.service.SettingsObserverService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.WhileSubscribed
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val userDataRepository: UserDataRepository,
    private val appUpdater: AppUpdater,
) : ViewModel() {
    val settingsUiState = userDataRepository.userData.map(SettingsUiState::Success).stateIn(
        scope = viewModelScope,
        started = WhileSubscribed(5_000),
        initialValue = SettingsUiState.Loading,
    )

    val isServiceRunning = SettingsObserverService.isRunning.stateIn(
        scope = viewModelScope,
        started = WhileSubscribed(5_000),
        initialValue = false,
    )

    private val _updateUiState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val updateUiState: StateFlow<UpdateUiState> = _updateUiState.asStateFlow()

    private var pendingUpdate: AppUpdater.CheckResult.Available? = null

    fun updateTheme(theme: Theme) {
        viewModelScope.launch {
            userDataRepository.updateTheme(theme = theme)
        }
    }

    fun updateDynamicTheme(dynamicTheme: Boolean) {
        viewModelScope.launch {
            userDataRepository.updateDynamicTheme(dynamicTheme = dynamicTheme)
        }
    }

    fun checkForUpdate() {
        viewModelScope.launch {
            _updateUiState.value = UpdateUiState.Checking

            _updateUiState.value = when (val result = appUpdater.checkForUpdate()) {
                is AppUpdater.CheckResult.Available -> {
                    pendingUpdate = result
                    UpdateUiState.Available(tag = result.tag)
                }

                AppUpdater.CheckResult.UpToDate -> UpdateUiState.UpToDate

                is AppUpdater.CheckResult.Failed -> UpdateUiState.Failed(message = result.message)
            }
        }
    }

    fun downloadUpdate() {
        val update = pendingUpdate ?: return

        viewModelScope.launch {
            _updateUiState.value = UpdateUiState.Downloading

            _updateUiState.value = try {
                UpdateUiState.Ready(file = appUpdater.download(update))
            } catch (e: Exception) {
                UpdateUiState.Failed(message = e.message ?: "download failed")
            }
        }
    }

    fun canInstallPackages(): Boolean = appUpdater.canInstallPackages()

    fun installIntent(file: File): Intent = appUpdater.installIntent(file)

    fun unknownSourcesIntent(): Intent = appUpdater.unknownSourcesIntent()
}
