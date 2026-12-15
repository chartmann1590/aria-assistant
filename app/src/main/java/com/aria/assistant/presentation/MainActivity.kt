package com.aria.assistant.presentation

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.rememberNavController
import com.aria.assistant.billing.BillingManager
import com.aria.assistant.domain.repository.SettingsRepository
import com.aria.assistant.engine.AriaLogger
import com.aria.assistant.presentation.screen.AriaNavHost
import com.aria.assistant.presentation.ui.theme.AriaTheme
import com.aria.assistant.service.AriaServiceController
import com.aria.assistant.translation.UiTranslationManager
import com.aria.assistant.translation.UiTranslationProvider
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var billingManager: BillingManager

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var translationManager: UiTranslationManager

    @Inject
    lateinit var serviceController: AriaServiceController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AriaLogger.d("MainActivity", "Activity onCreate")
        billingManager.checkExistingPurchases()
        setContent {
            val onboardingComplete by settingsRepository.isOnboardingComplete().collectAsStateWithLifecycle(initialValue = false)
            val voiceConfig by settingsRepository.getVoiceConfig().collectAsStateWithLifecycle(
                initialValue = com.aria.assistant.domain.model.VoiceConfig()
            )
            val startDest = if (onboardingComplete) "main" else "onboarding"
            UiTranslationProvider(voiceConfig.uiLanguage, translationManager) {
                AriaTheme {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        val navController = rememberNavController()
                        AriaNavHost(navController = navController, startDestination = startDest)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Retry a voice-service start that was deferred while Aria was in the
        // background (Android 12+/14+ foreground-service rules).
        serviceController.onAppForeground()
    }
}
