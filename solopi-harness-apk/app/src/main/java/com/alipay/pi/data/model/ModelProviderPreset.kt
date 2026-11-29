package com.alipay.pi.data.model

enum class ModelApiProtocol {
    CHAT_COMPLETIONS,
    RESPONSES,
    ANTHROPIC_MESSAGES
}

enum class ModelProviderPreset(
    val label: String,
    val baseUrl: String,
    val protocol: ModelApiProtocol = ModelApiProtocol.CHAT_COMPLETIONS,
    val requiresKey: Boolean = true,
    val editableUrl: Boolean = false
) {
    DEEPSEEK("DeepSeek", "https://api.deepseek.com"),
    QWEN("Qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
    KIMI("Kimi", "https://api.moonshot.cn/v1"),
    ZHIPU("Zhipu", "https://open.bigmodel.cn/api/paas/v4"),
    ZHIPU_CODING("Zhipu Coding Plan", "https://open.bigmodel.cn/api/coding/paas/v4"),
    SILICONFLOW("SiliconFlow", "https://api.siliconflow.cn/v1"),
    VOLCENGINE("Volcengine Ark", "https://ark.cn-beijing.volces.com/api/v3"),
    MINIMAX("MiniMax", "https://api.minimax.cn/v1"),
    STEPFUN("StepFun", "https://api.stepfun.com/v1"),
    HUNYUAN("Tencent Hunyuan", "https://tokenhub.tencentmaas.com/v1"),
    QIANFAN("Baidu Qianfan", "https://qianfan.baidubce.com/v2"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1"),
    REQUESTY("Requesty", "https://router.requesty.ai/v1"),
    OPENCODE_GO("OpenCode Go", "https://opencode.ai/inference/go/openai/v1"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com/v1", ModelApiProtocol.ANTHROPIC_MESSAGES),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"),
    OPENAI("OpenAI", "https://api.openai.com/v1", ModelApiProtocol.RESPONSES),
    XAI("xAI", "https://api.x.ai/v1"),
    MISTRAL("Mistral", "https://api.mistral.ai/v1"),
    GROQ("Groq", "https://api.groq.com/openai/v1"),
    OLLAMA("Ollama", "http://127.0.0.1:11434/v1", requiresKey = false, editableUrl = true),
    LM_STUDIO("LM Studio", "http://127.0.0.1:1234/v1", requiresKey = false, editableUrl = true),
    CUSTOM("Custom", "", requiresKey = false, editableUrl = true);

    companion object {
        fun forId(id: String?): ModelProviderPreset? = entries.firstOrNull { it.name == id }
    }
}
