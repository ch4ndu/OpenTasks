package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.usecase.settings.ObserveUiExperienceUseCase
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.model.TextSizePreference
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.domain.usecase.settings.ObserveTextSizePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveThemePreferenceUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

data class AppearanceUiState(
    val uiExperience: UiExperience? = null,
    val themePreference: ThemeMode = ThemeMode.SYSTEM,
    val textSizePreference: TextSizePreference = TextSizePreference.SMALL,
)

class AppearanceViewModel(
    observeUiExperience: ObserveUiExperienceUseCase,
    observeThemePreference: ObserveThemePreferenceUseCase,
    observeTextSizePreference: ObserveTextSizePreferenceUseCase,
) : ViewModel() {

    private var lastExperience: UiExperience? = null

    // Theme and size never delay the experience gate or reset when collection restarts.
    val uiState: StateFlow<AppearanceUiState> = combine(
        observeUiExperience()
            .onEach { lastExperience = it }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(lastExperience ?: UiExperience.CLASSIC)
            },
        observeThemePreference()
            .onStart { emit(currentAppearance().themePreference) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(currentAppearance().themePreference)
            },
        observeTextSizePreference()
            .onStart { emit(currentAppearance().textSizePreference) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(currentAppearance().textSizePreference)
            },
        ::AppearanceUiState,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppearanceUiState())

    private fun currentAppearance() = uiState.value
}
