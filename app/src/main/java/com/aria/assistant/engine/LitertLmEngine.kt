package com.aria.assistant.engine

import android.app.ActivityManager
import android.content.Context
import com.aria.assistant.agent.ChatMessage
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LitertLmEngine @Inject constructor(
    @ApplicationContext private val context: Context
) : LlmEngine {

    companion object {
        /**
         * Context cap for low-end (best-effort) loads; keeps the KV cache
         * bounded while staying usable. Must exceed Aria's own system prompt
         * (~2,006 tokens measured on-device): at 1,024 every prompt failed
         * with "Input token ids are too long: 2006 >= 1024".
         */
        const val LOW_END_MAX_TOKENS = 4096
    }

    private var engine: Engine? = null
    private var currentModelPath: String? = null
    private val initializationMutex = Mutex()
    private val inferenceMutex = Mutex()

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady

    private val _lastError = MutableStateFlow<EngineError?>(null)
    override val lastError: StateFlow<EngineError?> = _lastError

    /** Monotonic failure counter; makes every reported error a distinct value. */
    private var errorSequence = 0L

    @Volatile
    private var loadedInputTokenLimit: Int? = null
    override val inputTokenLimit: Int? get() = loadedInputTokenLimit

    /**
     * Publishes a failure. Each call carries a fresh sequence number, so a
     * retry that fails with the identical message still emits a new value on
     * [lastError] — StateFlow conflation of equal strings (even via an
     * intermediate null that a collector may never observe, because the
     * preflight failures below are set with no suspension point in between)
     * previously swallowed the re-emission and left the UI on a spinner.
     */
    private fun reportError(message: String) {
        _lastError.value = EngineError(message, ++errorSequence)
    }

    override suspend fun initialize(modelPath: String): Unit = withContext(Dispatchers.IO) {
        initializationMutex.withLock {
        // Clear any previous failure while a (re)try is in flight.
        _lastError.value = null
        loadedInputTokenLimit = null
        if (_isReady.value && currentModelPath == modelPath) {
            AriaLogger.d("LitertLmEngine", "Already initialized, skipping")
            return@withLock
        }
        AriaLogger.d("LitertLmEngine", "Initializing with model: $modelPath")
        val modelFile = java.io.File(modelPath)
        if (!modelFile.exists()) {
            val err = "Model file not found: $modelPath"
            AriaLogger.e("LitertLmEngine", err)
            reportError(err)
            return@withContext
        }
        val memoryInfo = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memoryInfo)
        // Preflight RAM assessment. UNSUPPORTED devices (total RAM smaller
        // than the model file itself) never attempt a native load — that load
        // aborts the process natively and the app just closes with no
        // explanation. LOW_END devices load best-effort: CPU-only, reduced
        // context (onboarding shows a disclaimer before we ever get here).
        val assessment = ModelCompatibility.assess(memoryInfo.totalMem, modelFile.length())
        if (assessment.tier == ModelCompatibility.Tier.UNSUPPORTED) {
            val err = ModelCompatibility.incompatibleMessage(assessment.modelBytes, assessment.totalRamBytes)
            AriaLogger.e("LitertLmEngine", err)
            reportError(err)
            return@withContext
        }
        val lowEnd = assessment.tier == ModelCompatibility.Tier.LOW_END
        if (lowEnd) {
            AriaLogger.d("LitertLmEngine", "Low-end device: best-effort CPU-only load")
        }
        // On low-end devices the user explicitly accepted the best-effort
        // disclaimer, so the system lowMemory flag doesn't veto the attempt.
        if (memoryInfo.lowMemory && !lowEnd) {
            val err = "Not enough free memory to load the on-device model. Close other apps and try again."
            AriaLogger.e("LitertLmEngine", err)
            reportError(err)
            return@withContext
        }
        try {
            engine = initializeWithFallback(modelPath, cpuOnly = lowEnd)
            _isReady.value = true
            currentModelPath = modelPath
            // Prompt builders (AgentRunner) must respect this cap in low-end
            // mode; an over-long prompt fails inference outright there.
            loadedInputTokenLimit = if (lowEnd) LOW_END_MAX_TOKENS else null
            _lastError.value = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Native load failures surface as Errors (e.g. UnsatisfiedLinkError,
            // OutOfMemoryError), not Exceptions — catching only Exception let
            // them escape and kill the process with no error shown.
            val err = "All backends failed: ${e.message}"
            AriaLogger.e("LitertLmEngine", err, e)
            reportError(err)
        }
        }
    }

    override fun assessCompatibility(modelPath: String): ModelCompatibility.Assessment {
        val memoryInfo = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memoryInfo)
        return ModelCompatibility.assess(memoryInfo.totalMem, java.io.File(modelPath).length())
    }

    private fun initializeWithFallback(modelPath: String, cpuOnly: Boolean = false): Engine {
        // Low-end mode is CPU-only with a small context: the GPU native load
        // is the UnsatisfiedLinkError crash source on UNISOC-class devices,
        // GPU buffers cost extra RAM, and a smaller KV cache shrinks the
        // resident footprint. maxNumTokens caps the context in litertlm
        // 0.13.1's EngineConfig.
        val maxTokens = if (cpuOnly) LOW_END_MAX_TOKENS else null
        val attempts = if (cpuOnly) {
            listOf("CPU" to { EngineConfig(modelPath, Backend.CPU(), maxNumTokens = maxTokens) })
        } else {
            listOf(
                "GPU" to { EngineConfig(modelPath, Backend.GPU()) },
                "CPU" to { EngineConfig(modelPath, Backend.CPU()) },
            )
        }
        var lastFailure: Throwable? = null
        for ((name, createConfig) in attempts) {
            AriaLogger.d("LitertLmEngine", "Trying $name backend...")
            var candidate: Engine? = null
            try {
                candidate = Engine(createConfig())
                candidate.initialize()
                AriaLogger.d("LitertLmEngine", "Engine ready ($name)")
                return candidate
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                // A GPU native library that fails to load throws
                // UnsatisfiedLinkError (an Error, not an Exception). It must
                // be caught here so the CPU backend still gets its chance.
                lastFailure = failure
                AriaLogger.d("LitertLmEngine", "$name failed: ${failure.message}")
                if (candidate?.isInitialized() == true) {
                    runCatching { candidate.close() }
                        .onFailure { AriaLogger.e("LitertLmEngine", "Could not release failed $name backend", it) }
                }
            }
        }
        throw IllegalStateException("No LiteRT backend could load the model", lastFailure)
    }

    override fun chat(messages: List<ChatMessage>): Flow<String> = flow {
        val activeEngine = engine
        if (activeEngine == null) {
            val err = _lastError.value
            if (err != null) {
                emit("Engine failed to start: ${err.message}")
            } else {
                emit("Engine not initialized yet — model may still be downloading. Please wait.")
            }
            return@flow
        }
        try {
            inferenceMutex.withLock {
                // AgentRunner supplies the complete bounded history. A fresh native conversation
                // prevents previous turns from being appended a second time by LiteRT-LM.
                activeEngine.createConversation().use { conv ->
                    val sb = StringBuilder()
                    for (msg in messages) {
                        val role = when (msg.role) {
                            ChatMessage.Role.SYSTEM -> "system"
                            ChatMessage.Role.USER -> "user"
                            ChatMessage.Role.MODEL -> "model"
                            ChatMessage.Role.TOOL -> "user"
                        }
                        val content = if (msg.role == ChatMessage.Role.TOOL) {
                            "<tool_result>${msg.content}</tool_result>"
                        } else {
                            msg.content
                        }
                        sb.append("<start_of_turn>$role\n$content<end_of_turn>\n")
                    }
                    sb.append("<start_of_turn>model\n")

                    val resultFlow = conv.sendMessageAsync(sb.toString())
                    resultFlow.collect { token -> emit(token.toString()) }
                }
            }
        } catch (e: Exception) {
            AriaLogger.e("LitertLmEngine", "Inference failed: ${e.message}", e)
            emit("I'm sorry, I encountered an error processing your request.")
        }
    }.flowOn(Dispatchers.IO)
}
