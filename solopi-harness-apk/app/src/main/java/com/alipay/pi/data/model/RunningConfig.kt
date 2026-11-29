package com.alipay.pi.data.model

/**
 * Agent runtime behavior configuration.
 * Mirrors the structure of QwenPaw's AgentsRunningConfig,
 * adapted for Android with Gson serialization.
 */
data class RunningConfig(

    // === ReAct Agent Core ===
    val maxIters: Int = 100,
    val autoContinueOnTextOnly: Boolean = false,
    val shellCommandTimeout: Float = 60.0f,
    val shellCommandExecutable: String = "",

    // === LLM Auto-Retry ===
    val llmRetryEnabled: Boolean = true,
    val llmMaxRetries: Int = 3,
    val llmBackoffBase: Float = 1.0f,
    val llmBackoffCap: Float = 60.0f,

    // === LLM Rate Limiter ===
    val llmMaxConcurrent: Int = 5,
    val llmMaxQpm: Int = 0,
    val llmRateLimitPause: Float = 10.0f,
    val llmRateLimitJitter: Float = 2.0f,
    val llmAcquireTimeout: Float = 120.0f,

    // === Context Management ===
    val maxInputLength: Int = 131072,
    val historyMaxLength: Int = 10000,
    val contextManagerBackend: String = "light",
    val lightContextConfig: LightContextConfig = LightContextConfig(),

    // === Auto Title ===
    val autoTitleConfig: AutoTitleConfig = AutoTitleConfig(),

    // === Long-term Memory ===
    val memoryManagerBackend: String = "remelight",
    val remeLightMemoryConfig: RemeLightMemoryConfig = RemeLightMemoryConfig(),
    val dailyMemoryDir: String = "memory",

    // === Tool Execution ===
    val approvalLevel: String = "AUTO"
)

data class LightContextConfig(
    val dialogPath: String = "dialog",
    val tokenCountEstimateDivisor: Float = 4.0f,
    val contextCompactConfig: ContextCompactConfig = ContextCompactConfig(),
    val toolResultPruningConfig: ToolResultPruningConfig = ToolResultPruningConfig()
)

data class ContextCompactConfig(
    val enabled: Boolean = true,
    val compactThresholdRatio: Float = 0.8f,
    val reserveThresholdRatio: Float = 0.1f,
    val compactWithThinkingBlock: Boolean = true
)

data class ToolResultPruningConfig(
    val enabled: Boolean = true,
    val pruningRecentN: Int = 2,
    val pruningOldMsgMaxBytes: Int = 3000,
    val pruningRecentMsgMaxBytes: Int = 50000,
    val offloadRetentionDays: Int = 5,
    val exemptFileExtensions: List<String> = listOf(".md"),
    val exemptToolNames: List<String> = listOf("chat_with_agent")
)

data class AutoTitleConfig(
    val enabled: Boolean = true,
    val timeoutSeconds: Float = 5.0f
)

data class RemeLightMemoryConfig(
    val summarizeWhenCompact: Boolean = true,
    val autoMemoryInterval: Int? = null,
    val dreamCron: String = "0 23 * * *",
    val autoMemorySearchConfig: AutoMemorySearchConfig = AutoMemorySearchConfig(),
    val rebuildMemoryIndexOnStart: Boolean = false,
    val recursiveFileWatcher: Boolean = false
)

data class AutoMemorySearchConfig(
    val enabled: Boolean = true,
    val maxResults: Int = 5,
    val minScore: Float = 0.5f
)
