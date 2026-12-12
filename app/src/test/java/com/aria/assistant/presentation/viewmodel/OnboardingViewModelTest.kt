package com.aria.assistant.presentation.viewmodel

import com.aria.assistant.domain.model.VoiceConfig
import com.aria.assistant.domain.repository.SettingsRepository
import com.aria.assistant.engine.EngineError
import com.aria.assistant.engine.LlmEngine
import com.aria.assistant.engine.ModelCompatibility
import com.aria.assistant.engine.ModelDownloadManager
import com.aria.assistant.translation.TranslationStatus
import com.aria.assistant.translation.UiTranslationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    private val gib = 1024L * 1024L * 1024L
    private val modelBytes = 2_600_000_000L
    private val modelPath = "/data/data/com.aria.assistant/files/models/gemma-4-E2B-it.litertlm"

    private lateinit var settingsRepository: SettingsRepository
    private lateinit var downloadManager: ModelDownloadManager
    private lateinit var llmEngine: LlmEngine
    private lateinit var translationManager: UiTranslationManager

    private val initializeCalled = AtomicBoolean(false)

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        settingsRepository = mock()
        downloadManager = mock()
        llmEngine = mock()
        translationManager = mock()

        whenever(settingsRepository.getVoiceConfig()).doReturn(flowOf(VoiceConfig()))
        whenever(downloadManager.state).doReturn(
            MutableStateFlow<ModelDownloadManager.DownloadState>(ModelDownloadManager.DownloadState.Idle)
        )
        whenever(downloadManager.getCachedModelPath(any())).doReturn(modelPath)
        whenever(llmEngine.isReady).doReturn(MutableStateFlow(false))
        whenever(llmEngine.lastError).doReturn(MutableStateFlow<EngineError?>(null))
        whenever(translationManager.supportedLanguages).doReturn(emptyList())
        whenever(translationManager.status).doReturn(MutableStateFlow<TranslationStatus>(TranslationStatus.Ready))
        runBlocking {
            whenever(llmEngine.initialize(any())).thenAnswer { initializeCalled.set(true) }
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = OnboardingViewModel(
        settingsRepository, downloadManager, llmEngine, translationManager
    )

    @Test
    fun `low end device shows disclaimer and does not initialize until confirmed`() = runTest {
        whenever(llmEngine.assessCompatibility(any())).doReturn(
            ModelCompatibility.Assessment(ModelCompatibility.Tier.LOW_END, 4 * gib, modelBytes)
        )
        val vm = viewModel()
        advanceUntilIdle()

        vm.startModelDownload()
        advanceUntilIdle()

        val state = vm.downloadState.value
        assertNotNull("disclaimer must be shown on low-end devices", state.lowEndWarning)
        assertTrue(state.lowEndWarning!!.contains("best-effort"))
        assertFalse(state.isInitializing)
        assertFalse("no load may be attempted before the user confirms", initializeCalled.get())

        vm.confirmLowEndAttempt()
        advanceUntilIdle()
        assertTrue("confirming must attempt the load", initializeCalled.get())
        assertNull(vm.downloadState.value.lowEndWarning)
        assertTrue(vm.downloadState.value.isInitializing)
    }

    @Test
    fun `declining the disclaimer leaves onboarding with no load attempted`() = runTest {
        whenever(llmEngine.assessCompatibility(any())).doReturn(
            ModelCompatibility.Assessment(ModelCompatibility.Tier.LOW_END, 4 * gib, modelBytes)
        )
        val vm = viewModel()
        advanceUntilIdle()

        vm.startModelDownload()
        advanceUntilIdle()
        vm.dismissLowEndWarning()
        advanceUntilIdle()

        val state = vm.downloadState.value
        assertNull(state.lowEndWarning)
        assertTrue(state.lowEndDeclined)
        assertFalse(state.isInitializing)
        assertFalse(initializeCalled.get())
    }

    @Test
    fun `supported device initializes immediately with no disclaimer`() = runTest {
        whenever(llmEngine.assessCompatibility(any())).doReturn(
            ModelCompatibility.Assessment(ModelCompatibility.Tier.SUPPORTED, 8 * gib, modelBytes)
        )
        val vm = viewModel()
        advanceUntilIdle()

        vm.startModelDownload()
        advanceUntilIdle()

        val state = vm.downloadState.value
        assertNull(state.lowEndWarning)
        assertTrue(state.isInitializing)
        assertTrue(initializeCalled.get())
    }

    @Test
    fun `engine error surfaces as onboarding error instead of an endless spinner`() = runTest {
        val engineError = MutableStateFlow<EngineError?>(null)
        whenever(llmEngine.lastError).doReturn(engineError)
        whenever(llmEngine.assessCompatibility(any())).doReturn(
            ModelCompatibility.Assessment(ModelCompatibility.Tier.SUPPORTED, 8 * gib, modelBytes)
        )
        val vm = viewModel()
        advanceUntilIdle()

        vm.startModelDownload()
        advanceUntilIdle()
        assertTrue(vm.downloadState.value.isInitializing)

        engineError.value = EngineError("This model needs more memory than your phone has.", 1)
        advanceUntilIdle()

        val state = vm.downloadState.value
        assertFalse(state.isInitializing)
        assertEquals("This model needs more memory than your phone has.", state.error)
    }

    @Test
    fun `retry after an identical failure surfaces the error again instead of spinning`() = runTest {
        // Regression test for StateFlow conflation: with a plain String?
        // error flow, a retry failing with the identical message would never
        // re-emit (the intermediate null is not guaranteed to be observed),
        // leaving isInitializing=true forever. EngineError's sequence number
        // makes the second failure a distinct value.
        val engineError = MutableStateFlow<EngineError?>(null)
        whenever(llmEngine.lastError).doReturn(engineError)
        whenever(llmEngine.assessCompatibility(any())).doReturn(
            ModelCompatibility.Assessment(ModelCompatibility.Tier.SUPPORTED, 8 * gib, modelBytes)
        )
        val vm = viewModel()
        advanceUntilIdle()

        vm.startModelDownload()
        advanceUntilIdle()
        engineError.value = EngineError("This model needs more memory than your phone has.", 1)
        advanceUntilIdle()
        assertEquals(
            "This model needs more memory than your phone has.",
            vm.downloadState.value.error
        )

        // Retry: the UI state resets (spinner up, error cleared)...
        vm.startModelDownload()
        advanceUntilIdle()
        assertTrue(vm.downloadState.value.isInitializing)
        assertNull(vm.downloadState.value.error)

        // ...and the identical failure, as a new sequenced event, lands again.
        engineError.value = EngineError("This model needs more memory than your phone has.", 2)
        advanceUntilIdle()

        val state = vm.downloadState.value
        assertFalse("retry must not spin forever", state.isInitializing)
        assertEquals("This model needs more memory than your phone has.", state.error)
    }
}
