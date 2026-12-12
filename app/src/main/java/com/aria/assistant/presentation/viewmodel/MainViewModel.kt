package com.aria.assistant.presentation.viewmodel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aria.assistant.ads.AdManager
import com.aria.assistant.billing.FeatureGate
import com.aria.assistant.data.model.ConversationMessage
import com.aria.assistant.data.quality.QualityFeedback
import com.aria.assistant.data.quality.QualityFeedbackClient
import com.aria.assistant.data.review.ReviewSignal
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.tasks.await
import com.aria.assistant.domain.model.AriaState
import com.aria.assistant.domain.repository.ConversationRepository
import com.aria.assistant.engine.AriaLogger
import com.aria.assistant.engine.AriaStateManager
import com.aria.assistant.engine.AriaTTS
import com.aria.assistant.engine.IntentRouter
import com.aria.assistant.engine.LlmEngine
import com.aria.assistant.engine.ModelCompatibility
import com.aria.assistant.engine.ModelDownloadManager
import com.aria.assistant.engine.VoiceModelManager
import com.aria.assistant.engine.WhisperSTT
import com.aria.assistant.service.AriaServiceController
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class DownloadInfo(
    val gemmaProgress: Float = 0f,
    val whisperProgress: Float = 0f,
    val voiceProgress: Float = 0f,
    val totalProgress: Float = 0f
)

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val conversationRepository: ConversationRepository,
    private val downloadManager: ModelDownloadManager,
    private val llmEngine: LlmEngine,
    private val intentRouter: IntentRouter,
    private val voiceModelManager: VoiceModelManager,
    private val ariaTTS: AriaTTS,
    private val serviceController: AriaServiceController,
    private val stateManager: AriaStateManager,
    private val adManager: AdManager,
    private val featureGate: FeatureGate,
    private val qualityFeedbackClient: QualityFeedbackClient,
    private val reviewSignal: ReviewSignal,
) : ViewModel() {

    val ariaState: StateFlow<AriaState> = stateManager.state

    val isPremium: StateFlow<Boolean> = featureGate.isPremium
    val canRequestAds: StateFlow<Boolean> = adManager.canRequestAds
    val showInterstitialEvents: SharedFlow<Unit> = adManager.showInterstitialEvents
    val requestReviewEvents: SharedFlow<Unit> = reviewSignal.readyToPrompt

    /** Launches the official Play In-App Review dialog. Never a custom dialog. */
    fun launchReview(activity: Activity) {
        viewModelScope.launch {
            runCatching {
                val manager = ReviewManagerFactory.create(activity)
                val reviewInfo = manager.requestReviewFlow().await()
                manager.launchReviewFlow(activity, reviewInfo).await()
            }
        }
    }

    fun recordAdInteraction() {
        adManager.recordInteraction()
    }

    fun showInterstitial(activity: Activity) {
        adManager.showInterstitial(activity)
    }

    fun requestAdConsent(activity: Activity) {
        adManager.requestConsent(activity)
    }

    private val _messages = MutableStateFlow<List<ConversationMessage>>(emptyList())
    val messages: StateFlow<List<ConversationMessage>> = _messages.asStateFlow()

    private val _recentMessages = MutableStateFlow<List<ConversationMessage>>(emptyList())
    val recentMessages: StateFlow<List<ConversationMessage>> = _recentMessages.asStateFlow()

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()
    val verificationActivity: StateFlow<String?> = intentRouter.verificationActivity

    private val _qualityFeedbackStatus = MutableStateFlow<String?>(null)
    val qualityFeedbackStatus: StateFlow<String?> = _qualityFeedbackStatus.asStateFlow()

    private val _downloadInfo = MutableStateFlow(DownloadInfo())
    val downloadInfo: StateFlow<DownloadInfo> = _downloadInfo.asStateFlow()

    private var isMuted = false

    companion object {
        private const val MODEL_E2B_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm"
        private const val MODEL_E2B_FILENAME = "gemma-4-E2B-it.litertlm"
        private const val MODEL_E4B_URL = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm"
        private const val MODEL_E4B_FILENAME = "gemma-4-E4B-it.litertlm"
        private const val WHISPER_ENCODER_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en/resolve/main/tiny.en-encoder.int8.onnx"
        private const val WHISPER_DECODER_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en/resolve/main/tiny.en-decoder.int8.onnx"
        private const val WHISPER_TOKENS_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en/resolve/main/tiny.en-tokens.txt"
    }

    private fun modelUrlFor(model: String): Pair<String, String> {
        return if (model == "E4B") MODEL_E4B_URL to MODEL_E4B_FILENAME
        else MODEL_E2B_URL to MODEL_E2B_FILENAME
    }

    init {
        viewModelScope.launch {
            conversationRepository.getRecentMessages().collect { msgs ->
                _messages.value = msgs
                _recentMessages.value = msgs
            }
        }
        viewModelScope.launch {
            downloadManager.state.collect { state ->
                when (state) {
                    is ModelDownloadManager.DownloadState.Downloading -> {
                        val info = _downloadInfo.value
                        val gemmaProgress = state.bytesLoaded.toFloat() / state.totalBytes.coerceAtLeast(1)
                        _downloadInfo.value = info.copy(
                            gemmaProgress = gemmaProgress,
                            totalProgress = gemmaProgress * 0.6f
                        )
                    }
                    is ModelDownloadManager.DownloadState.Complete -> {
                        if (llmEngine.isReady.value) {
                            AriaLogger.d("MainViewModel", "Download Complete but engine already ready, skipping")
                            return@collect
                        }
                        stateManager.setState(AriaState.WAKING_UP)
                        AriaLogger.d("MainViewModel", "Model downloaded, initializing engine...")
                        initializeEngine(state.modelPath)
                    }
                    is ModelDownloadManager.DownloadState.Error -> {
                        AriaLogger.e("MainViewModel", "Gemma download failed: ${state.message}")
                        stateManager.setState(AriaState.ERROR)
                    }
                    is ModelDownloadManager.DownloadState.Idle -> {}
                }
            }
        }
        viewModelScope.launch {
            llmEngine.isReady.collect { ready ->
                if (ready) {
                    AriaLogger.d("MainViewModel", "Engine ready, starting foreground service")
                    stateManager.setState(AriaState.IDLE)
                    startWhisperDownload()
                    startForegroundService()
                }
            }
        }
        viewModelScope.launch {
            llmEngine.lastError.collect { error ->
                // Same stuck-state bug as onboarding: a failed initialize()
                // otherwise left the app in WAKING_UP forever.
                if (error != null && !llmEngine.isReady.value) {
                    AriaLogger.e("MainViewModel", "Engine failed to start: ${error.message}")
                    stateManager.setState(AriaState.ERROR)
                }
            }
        }
        viewModelScope.launch {
            intentRouter.streamingText.collect { text ->
                _streamingText.value = text
            }
        }
        startColdBoot()
    }

    /**
     * Routes every engine start on this screen through the same preflight
     * RAM assessment onboarding uses, instead of calling initialize() blind:
     * UNSUPPORTED devices never attempt a load (the state goes to ERROR with
     * the reason logged; the engine's own gate remains as a backstop), while
     * SUPPORTED and LOW_END loads proceed — the engine itself applies the
     * CPU-only reduced-context config for LOW_END, and the best-effort
     * disclaimer gate lives in onboarding, which precedes this screen.
     */
    private suspend fun initializeEngine(modelPath: String) {
        val assessment = llmEngine.assessCompatibility(modelPath)
        AriaLogger.d(
            "MainViewModel",
            "Compatibility: tier=${assessment.tier} totalRam=${assessment.totalRamBytes} modelBytes=${assessment.modelBytes}"
        )
        if (assessment.tier == ModelCompatibility.Tier.UNSUPPORTED) {
            AriaLogger.e(
                "MainViewModel",
                "Device cannot run the model: ${ModelCompatibility.incompatibleMessage(assessment.modelBytes, assessment.totalRamBytes)}"
            )
            stateManager.setState(AriaState.ERROR)
            return
        }
        llmEngine.initialize(modelPath)
    }

    private fun startColdBoot() {
        if (llmEngine.isReady.value) {
            AriaLogger.d("MainViewModel", "Engine already ready (from onboarding), skipping cold boot")
            stateManager.setState(AriaState.IDLE)
            startForegroundService()
            return
        }
        AriaLogger.d("MainViewModel", "Cold boot starting")
        stateManager.setState(AriaState.INITIALIZING)
        viewModelScope.launch {
            try {
                val (url, filename) = modelUrlFor("E2B")
                val cached = downloadManager.getCachedModelPath(filename)
                if (cached != null) {
                    AriaLogger.d("MainViewModel", "Cached model found at $cached, initializing engine")
                    stateManager.setState(AriaState.WAKING_UP)
                    initializeEngine(cached)
                } else {
                    AriaLogger.d("MainViewModel", "No cached model, starting download")
                    stateManager.setState(AriaState.DOWNLOADING)
                    downloadManager.downloadModel(url, filename)
                }
            } catch (e: Exception) {
                AriaLogger.e("MainViewModel", "Cold boot failed: ${e.message}", e)
                stateManager.setState(AriaState.ERROR)
            }
        }
    }

    private fun startWhisperDownload() {
        viewModelScope.launch {
            val modelDir = File(context.filesDir, "models/whisper")
            val encoderFile = File(modelDir, WhisperSTT.ENCODER_FILENAME)
            val decoderFile = File(modelDir, WhisperSTT.DECODER_FILENAME)
            val tokensFile = File(modelDir, WhisperSTT.TOKENS_FILENAME)
            if (WhisperSTT.hasCompleteModel(modelDir.absolutePath)) {
                AriaLogger.d("MainViewModel", "Whisper models already cached")
                downloadDefaultVoice()
                return@launch
            }
            AriaLogger.d("MainViewModel", "Downloading whisper models...")
            val info = _downloadInfo.value
            _downloadInfo.value = info.copy(totalProgress = 0.6f)

            try {
                encoderFile.parentFile?.mkdirs()
                downloadManager.downloadFile(WHISPER_ENCODER_URL, encoderFile)
                val info2 = _downloadInfo.value
                _downloadInfo.value = info2.copy(whisperProgress = 0.5f, totalProgress = 0.7f)
                downloadManager.downloadFile(WHISPER_DECODER_URL, decoderFile)
                val info3 = _downloadInfo.value
                _downloadInfo.value = info3.copy(whisperProgress = 0.9f, totalProgress = 0.78f)
                downloadManager.downloadFile(WHISPER_TOKENS_URL, tokensFile)
                val info4 = _downloadInfo.value
                _downloadInfo.value = info4.copy(whisperProgress = 1f, totalProgress = 0.8f)
                AriaLogger.d("MainViewModel", "Whisper models downloaded")
            } catch (e: Exception) {
                AriaLogger.e("MainViewModel", "Whisper download failed (non-fatal): ${e.message}")
            }
            downloadDefaultVoice()
        }
    }

    private fun downloadDefaultVoice() {
        viewModelScope.launch {
            val defaultVoiceId = "en_US-amy-medium"
            if (voiceModelManager.isVoiceDownloaded(defaultVoiceId)) {
                AriaLogger.d("MainViewModel", "Default voice already cached")
                val info = _downloadInfo.value
                _downloadInfo.value = info.copy(voiceProgress = 1f, totalProgress = 1f)
                return@launch
            }
            AriaLogger.d("MainViewModel", "Downloading default voice...")
            try {
                voiceModelManager.downloadVoice(defaultVoiceId)
                val info = _downloadInfo.value
                _downloadInfo.value = info.copy(voiceProgress = 1f, totalProgress = 1f)
                AriaLogger.d("MainViewModel", "Default voice downloaded")
            } catch (e: Exception) {
                AriaLogger.e("MainViewModel", "Voice download failed (non-fatal): ${e.message}")
                val info = _downloadInfo.value
                _downloadInfo.value = info.copy(totalProgress = 1f)
            }
        }
    }

    private fun startForegroundService() {
        val hasMic = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            AriaLogger.d("MainViewModel", "Starting foreground service")
            serviceController.startService()
        } else {
            AriaLogger.d("MainViewModel", "Mic permission not granted, staying in IDLE")
        }
    }

    fun startServiceWithMic() {
        serviceController.startService()
        stateManager.setState(AriaState.IDLE)
        AriaLogger.d("MainViewModel", "Foreground service started after mic permission")
    }

    fun needsMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) != PackageManager.PERMISSION_GRANTED
    }

    fun sendMessage(text: String) {
        recordAdInteraction()
        val state = stateManager.state.value
        if (state != AriaState.IDLE && state != AriaState.LISTENING && state != AriaState.MUTED) {
            AriaLogger.d("MainViewModel", "Ignoring sendMessage in state $state")
            return
        }
        viewModelScope.launch {
            intentRouter.process(text) { newState ->
                stateManager.setState(newState)
            }
        }
    }

    fun submitQualityFeedback(
        response: ConversationMessage,
        prompt: String?,
        category: String,
        shareContent: Boolean,
    ) {
        viewModelScope.launch {
            val result = qualityFeedbackClient.submit(
                QualityFeedback(
                    category = category,
                    response = response.content,
                    prompt = prompt,
                    shareContent = shareContent,
                )
            )
            _qualityFeedbackStatus.value = if (result.isSuccess) {
                "Thanks — your report was sent."
            } else {
                "The report could not be sent. Please try again later."
            }
        }
    }

    fun clearQualityFeedbackStatus() {
        _qualityFeedbackStatus.value = null
    }

    fun toggleMute() {
        isMuted = !isMuted
        stateManager.setState(if (isMuted) AriaState.MUTED else AriaState.IDLE)
        serviceController.muteService()
        AriaLogger.d("MainViewModel", "Mute toggled: $isMuted")
    }

    fun stopSpeaking() {
        intentRouter.stopSpeaking()
        if (stateManager.state.value == AriaState.SPEAKING) {
            stateManager.setState(AriaState.IDLE)
        }
    }

    fun setState(state: AriaState) {
        stateManager.setState(state)
    }

    fun triggerListening() {
        val current = stateManager.state.value
        when {
            current == AriaState.MUTED -> {
                toggleMute()
            }
            current == AriaState.LISTENING ||
            current == AriaState.PROCESSING ||
            current == AriaState.SPEAKING ||
            current == AriaState.WAKING_UP -> {
                AriaLogger.d("MainViewModel", "Cancelling listening")
                serviceController.cancelListening()
            }
            current == AriaState.DOWNLOADING ||
            current == AriaState.INITIALIZING -> {
                AriaLogger.d("MainViewModel", "Cannot listen — engine not ready (state=$current)")
            }
            else -> {
                recordAdInteraction()
                viewModelScope.launch {
                    val hasMic = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasMic) {
                        AriaLogger.d("MainViewModel", "Manual trigger - starting listening")
                        stateManager.setState(AriaState.WAKING_UP)
                        serviceController.triggerListening()
                    } else {
                        serviceController.startService()
                    }
                }
            }
        }
    }
}
