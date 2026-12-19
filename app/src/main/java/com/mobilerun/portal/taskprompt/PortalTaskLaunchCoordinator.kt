package com.mobilerun.portal.taskprompt

import android.content.Context
import com.mobilerun.portal.R
import com.mobilerun.portal.config.ConfigManager
import com.mobilerun.portal.api.GeminiApiClient
import com.mobilerun.portal.security.GeminiKeyStore
import java.util.concurrent.Executors

class PortalTaskLaunchCoordinator(
    context: Context,
    private val portalCloudClient: PortalCloudClient = PortalCloudClient(context),
) {
    sealed class Result {
        data class Success(val record: PortalActiveTaskRecord) : Result()
        data class Error(val message: String) : Result()
        object Busy : Result()
    }

    private val appContext = context.applicationContext
    private val configManager = ConfigManager.getInstance(appContext)
    private val geminiKeyStore = GeminiKeyStore(appContext)

    fun launchPrompt(
        prompt: String,
        settings: PortalTaskSettings,
        broadcastTaskStateChanged: Boolean,
        metadata: PortalTaskLaunchMetadata = PortalTaskLaunchMetadata(),
        skipBusyCheck: Boolean = false,
        memoryNamespace: String? = null,
        onComplete: (Result) -> Unit,
    ) {
        val geminiKey = geminiKeyStore.read()
        if (geminiKey.isNullOrBlank()) {
            val effectivePrompt = if (configManager.hybridUiModeEnabled) {
                """
                User's original task:
                $prompt

                HYBRID UI MODE IS ENABLED:
                - Inspect the accessibility/UI tree and visible text, labels, content descriptions, and clickable nodes first.
                - For taps, prefer the semantic selector fields text, contentDescription, or resourceId; include x and y only as a visual fallback target when available.
                    - If the semantic selector cannot be matched, the device action layer may use the supplied x/y coordinates only while hybrid mode is enabled.
                - Request/use a screenshot or vision only if the UI tree is missing, ambiguous, stale, or the screen is a visual canvas/game/custom-rendered interface.
                - After each meaningful action, inspect the UI tree again and verify the resulting state.
                """.trimIndent()
            } else prompt
            launchPromptDirect(effectivePrompt, settings, broadcastTaskStateChanged, metadata, skipBusyCheck, memoryNamespace, onComplete)
            return
        }

        // Gemini plans locally first; only the task text/plan is sent to Mobilerun, never the API key.
        GEMINI_EXECUTOR.execute {
            try {
                val plan = GeminiApiClient().createExecutionPlan(geminiKey, prompt)
                val hybridGuidance = if (configManager.hybridUiModeEnabled) {
                    """
                    HYBRID UI MODE IS ENABLED:
                    - Inspect the accessibility/UI tree and visible text, labels, content descriptions, and clickable nodes first.
                    - For taps, prefer the semantic selector fields text, contentDescription, or resourceId; include x and y only as a visual fallback target when available.
                    - If the semantic selector cannot be matched, the device action layer may use the supplied x/y coordinates only while hybrid mode is enabled.
                    - Request/use a screenshot or vision only if the UI tree is missing, ambiguous, stale, or the screen is a visual canvas/game/custom-rendered interface.
                    - After each meaningful action, inspect the UI tree again and verify the resulting state.
                    - Do not claim screenshot avoidance or success unless confirmed by available tool results.
                    """.trimIndent()
                } else ""
                val executionPrompt = """
                    User's original task:
                    $prompt

                    Gemini execution brief (inspect the device and verify actions):
                    $plan

                    $hybridGuidance
                """.trimIndent()
                launchPromptDirect(executionPrompt, settings, broadcastTaskStateChanged, metadata, skipBusyCheck, memoryNamespace, onComplete)
            } catch (e: Exception) {
                // Gemini is an optional planning enhancement. If planning fails (network,
                // invalid key, quota, or API error), still submit the user's original task
                // to the existing Mobilerun executor instead of blocking task execution.
                val fallbackPrompt = if (configManager.hybridUiModeEnabled) {
                    """
                    User's original task:
                    $prompt

                    HYBRID UI MODE IS ENABLED:
                    - Inspect the accessibility/UI tree and visible text, labels, content descriptions, and clickable nodes first.
                    - For taps, prefer the semantic selector fields text, contentDescription, or resourceId; include x and y only as a visual fallback target when available.
                    - If the semantic selector cannot be matched, the device action layer may use the supplied x/y coordinates only while hybrid mode is enabled.
                    - Request/use a screenshot or vision only if the UI tree is missing, ambiguous, stale, or the screen is a visual canvas/game/custom-rendered interface.
                    - After each meaningful action, inspect the UI tree again and verify the resulting state.
                    """.trimIndent()
                } else prompt
                launchPromptDirect(
                    fallbackPrompt,
                    settings,
                    broadcastTaskStateChanged,
                    metadata,
                    skipBusyCheck,
                    memoryNamespace,
                    onComplete,
                )
            }
        }
    }

    private fun launchPromptDirect(
        prompt: String,
        settings: PortalTaskSettings,
        broadcastTaskStateChanged: Boolean,
        metadata: PortalTaskLaunchMetadata,
        skipBusyCheck: Boolean,
        memoryNamespace: String?,
        onComplete: (Result) -> Unit,
    ) {
        val authToken = configManager.reverseConnectionToken.trim()
        val restBaseUrl = PortalCloudClient.deriveRestBaseUrl(configManager.reverseConnectionUrlOrDefault)
        val activeTask = configManager.activePortalTask

        if (authToken.isBlank()) {
            onComplete(Result.Error(appContext.getString(R.string.task_prompt_missing_api_key)))
            return
        }

        if (restBaseUrl == null) {
            onComplete(Result.Error(appContext.getString(R.string.task_prompt_unsupported_custom_url)))
            return
        }

        if (!skipBusyCheck && activeTask != null && PortalTaskTracking.isBlockingStatus(activeTask.lastStatus)) {
            onComplete(Result.Busy)
            return
        }

        val draft = PortalTaskDraft(
            prompt = prompt,
            settings = settings,
            returnToPortalOnTerminal = metadata.returnToPortalOnTerminal,
            memoryNamespace = memoryNamespace,
        )
        portalCloudClient.launchTask(
            restBaseUrl = restBaseUrl,
            authToken = authToken,
            deviceId = configManager.deviceID,
            draft = draft,
        ) { result ->
            when (result) {
                is PortalTaskLaunchResult.Success -> {
                    val record = buildActiveTaskRecord(
                        prompt = prompt,
                        settings = settings,
                        taskId = result.value.taskId,
                        metadata = metadata,
                    )
                    val existingTask = configManager.activePortalTask
                    if (existingTask == null || !PortalTaskTracking.isBlockingStatus(existingTask.lastStatus)) {
                        configManager.saveActivePortalTask(record)
                        TaskPromptNotificationManager.showActiveTask(appContext, record)
                        PortalTaskStateMonitor.initialize(appContext)
                        PortalTaskStateMonitor.reconcileActiveTask(immediate = true)
                    }
                    if (broadcastTaskStateChanged) {
                        TaskPromptNotificationManager.broadcastTaskStateChanged(appContext)
                    }
                    onComplete(Result.Success(record))
                }

                is PortalTaskLaunchResult.Error -> onComplete(Result.Error(result.message))
            }
        }
    }

    companion object {
        private val GEMINI_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "GeminiTaskPlanner").apply { isDaemon = true }
        }

        fun buildActiveTaskRecord(
            prompt: String,
            settings: PortalTaskSettings,
            taskId: String,
            startedAtMs: Long = System.currentTimeMillis(),
            metadata: PortalTaskLaunchMetadata = PortalTaskLaunchMetadata(),
        ): PortalActiveTaskRecord {
            return PortalActiveTaskRecord(
                taskId = taskId,
                promptPreview = PortalTaskTracking.buildPromptPreview(prompt),
                startedAtMs = startedAtMs,
                executionTimeoutSec = settings.executionTimeout,
                pollDeadlineMs = PortalTaskTracking.computePollDeadline(
                    startedAtMs = startedAtMs,
                    executionTimeoutSec = settings.executionTimeout,
                ),
                lastStatus = PortalTaskTracking.STATUS_CREATED,
                startedToastShown = false,
                terminalToastShown = false,
                triggerRuleId = metadata.triggerRuleId,
                returnToPortalOnTerminal = metadata.returnToPortalOnTerminal,
                terminalReturnHandled = false,
                terminalTransitionHandled = false,
            )
        }
    }
}
