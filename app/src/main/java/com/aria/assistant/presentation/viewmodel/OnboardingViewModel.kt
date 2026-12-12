package com.aria.assistant.presentation.viewmodel

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aria.assistant.domain.model.VoiceConfig
import com.aria.assistant.domain.repository.SettingsRepository
import com.aria.assistant.engine.AriaLogger
import com.aria.assistant.engine.LlmEngine
import com.aria.assistant.engine.ModelCompatibility
import com.aria.assistant.engine.ModelDownloadManager
import com.aria.assistant.translation.TranslationStatus
import com.aria.assistant.translation.UiLanguage
import com.aria.assistant.translation.UiTranslationManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class OnboardingDownloadState(
    val progress: Float = 0f,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long = 0,
    val isDownloading: Boolean = false,
    val isInitializing: Boolean = false,
    val isReady: Boolean = false,
    val error: String? = null,
    /** Non-null on low-end devices: disclaimer that must be accepted before any load. */
    val lowEndWarning: String? = null,
    /** True after the user declined the low-end disclaimer. */
    val lowEndDeclined: Boolean = false
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val downloadManager: ModelDownloadManager,
    private val llmEngine: LlmEngine,
    private val translationManager: UiTranslationManager
) : ViewModel() {

    private val _downloadState = MutableStateFlow(OnboardingDownloadState())
    val downloadState: StateFlow<OnboardingDownloadState> = _downloadState.asStateFlow()

    private val _voiceConfig = MutableStateFlow(VoiceConfig())
    val voiceConfig: StateFlow<VoiceConfig> = _voiceConfig.asStateFlow()
    val supportedUiLanguages: List<UiLanguage> = translationManager.supportedLanguages
    val translationStatus: StateFlow<TranslationStatus> = translationManager.status

    companion object {
        private const val MODEL_E2B_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
        private const val MODEL_E2B_FILENAME = "gemma-4-E2B-it.litertlm"
        private const val MODEL_E4B_URL = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"
        private const val MODEL_E4B_FILENAME = "gemma-4-E4B-it.litertlm"
    }

    private fun modelUrlFor(model: String): Pair<String, String> {
        return if (model == "E4B") MODEL_E4B_URL to MODEL_E4B_FILENAME
        else MODEL_E2B_URL to MODEL_E2B_FILENAME
    }

    init {
        viewModelScope.launch {
            settingsRepository.getVoiceConfig().collect { _voiceConfig.value = it }
        }
        viewModelScope.launch {
            downloadManager.state.collect { state ->
                when (state) {
                    is ModelDownloadManager.DownloadState.Idle -> {}
                    is ModelDownloadManager.DownloadState.Downloading -> {
                        _downloadState.value = _downloadState.value.copy(
                            isDownloading = true,
                            error = null,
                            progress = state.progress,
                            bytesDownloaded = state.bytesLoaded,
                            totalBytes = state.totalBytes
                        )
                    }
                    is ModelDownloadManager.DownloadState.Complete -> {
                        _downloadState.value = _downloadState.value.copy(
                            isDownloading = false,
                            progress = 1f
                        )
                        AriaLogger.d("OnboardingVM", "Model downloaded, assessing device before engine init...")
                        initializeOrWarn(state.modelPath)
                    }
                    is ModelDownloadManager.DownloadState.Error -> {
                        _downloadState.value = _downloadState.value.copy(
                            isDownloading = false,
                            error = state.message
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            llmEngine.isReady.collect { ready ->
                if (ready) {
                    _downloadState.value = _downloadState.value.copy(
                        isInitializing = false,
                        isReady = true
                    )
                }
            }
        }
        viewModelScope.launch {
            llmEngine.lastError.collect { error ->
                // Without this, a failed initialize() left isInitializing=true
                // forever — the user sat on a spinner (or, when the failure was
                // a native Error, the process died) with no explanation.
                if (error != null && !llmEngine.isReady.value) {
                    _downloadState.value = _downloadState.value.copy(
                        isDownloading = false,
                        isInitializing = false,
                        error = error.message
                    )
                }
            }
        }
    }

    /** Model path held back while the low-end disclaimer is on screen. */
    private var pendingLowEndModelPath: String? = null

    /**
     * Routes a downloaded/cached model to the engine according to the
     * preflight RAM assessment: SUPPORTED loads immediately, UNSUPPORTED
     * loads into the engine's own gate (which sets lastError without
     * attempting a native load), and LOW_END waits for the user to accept
     * the best-effort disclaimer first — no load is attempted before that.
     */
    private fun initializeOrWarn(modelPath: String) {
        val assessment = llmEngine.assessCompatibility(modelPath)
        AriaLogger.d(
            "OnboardingVM",
            "Compatibility: tier=${assessment.tier} totalRam=${assessment.totalRamBytes} modelBytes=${assessment.modelBytes}"
        )
        if (assessment.tier == ModelCompatibility.Tier.LOW_END) {
            pendingLowEndModelPath = modelPath
            _downloadState.value = _downloadState.value.copy(
                isDownloading = false,
                isInitializing = false,
                progress = 1f,
                error = null,
                lowEndWarning = ModelCompatibility.lowEndWarningMessage(
                    assessment.modelBytes, assessment.totalRamBytes
                ),
                lowEndDeclined = false
            )
        } else {
            _downloadState.value = _downloadState.value.copy(
                isInitializing = true,
                progress = 1f,
                error = null
            )
            viewModelScope.launch { llmEngine.initialize(modelPath) }
        }
    }

    /** User accepted the low-end disclaimer: attempt the best-effort load. */
    fun confirmLowEndAttempt() {
        val modelPath = pendingLowEndModelPath ?: return
        _downloadState.value = _downloadState.value.copy(
            lowEndWarning = null,
            lowEndDeclined = false,
            isInitializing = true,
            error = null
        )
        viewModelScope.launch { llmEngine.initialize(modelPath) }
    }

    /** User declined the low-end disclaimer: stay on onboarding, no load. */
    fun dismissLowEndWarning() {
        _downloadState.value = _downloadState.value.copy(
            lowEndWarning = null,
            lowEndDeclined = true,
            isInitializing = false
        )
    }

    fun startModelDownload() {
        if (_downloadState.value.isDownloading || _downloadState.value.isReady) return
        val (url, filename) = modelUrlFor("E2B")
        val cached = downloadManager.getCachedModelPath(filename)
        if (cached != null) {
            AriaLogger.d("OnboardingVM", "Model already cached, assessing before init")
            _downloadState.value = _downloadState.value.copy(progress = 1f, error = null)
            initializeOrWarn(cached)
        } else {
            AriaLogger.d("OnboardingVM", "Starting model download")
            _downloadState.value = _downloadState.value.copy(
                isDownloading = true,
                error = null,
                lowEndWarning = null,
                lowEndDeclined = false
            )
            viewModelScope.launch { downloadManager.downloadModel(url, filename) }
        }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            settingsRepository.setOnboardingComplete(true)
        }
    }

    fun updateUiLanguage(languageTag: String) {
        if (_voiceConfig.value.uiLanguage == languageTag) return
        viewModelScope.launch {
            try {
                translationManager.prepareLanguage(languageTag)
                settingsRepository.updateVoiceConfig(
                    _voiceConfig.value.copy(uiLanguage = languageTag)
                )
            } catch (_: Exception) {
                // The download error is exposed through translationStatus for the UI.
            }
        }
    }

    fun requestBatteryOptimizationExemption(context: Context) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
        }
    }
}
