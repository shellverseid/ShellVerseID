package com.jarves.mh.model

/**
 * How hard the agent should think before answering.
 *
 * The mode is translated into each agent's own reasoning control where one
 * exists (provider reasoning effort, Antigravity effort, local generation
 * length). Providers and models that do not support a reasoning parameter
 * simply ignore it; the mode is still stored per chat so switching agents
 * keeps the user's intent.
 */
enum class ThinkingMode(val stableId: String) {
    AUTO("auto"),
    FAST("fast"),
    BALANCED("balanced"),
    DEEP("deep"),
    ;

    /** Next mode in the chip cycle: Otomatis -> Cepat -> Seimbang -> Mendalam. */
    fun next(): ThinkingMode = when (this) {
        AUTO -> FAST
        FAST -> BALANCED
        BALANCED -> DEEP
        DEEP -> AUTO
    }

    val isConcrete: Boolean get() = this != AUTO

    /**
     * Resolves [AUTO] into a concrete level from task signals; concrete
     * modes resolve to themselves. Greetings and short questions stay fast,
     * ordinary tasks are balanced, and complex coding, debugging, research,
     * long plans, large attachments, or a retry after failure go deep.
     */
    fun resolve(
        prompt: String,
        attachmentCount: Int = 0,
        attachmentBytes: Long = 0L,
        isRetry: Boolean = false,
    ): ThinkingMode {
        if (isConcrete) return this
        if (isRetry) return DEEP
        if (attachmentCount >= 3 || attachmentBytes >= 1_000_000L) return DEEP
        val text = prompt.trim().lowercase()
        if (text.length >= 600) return DEEP
        if (DEEP_SIGNALS.any { it in text }) return DEEP
        if (attachmentCount > 0) return BALANCED
        if (text.length <= 48 && FAST_SIGNALS.any { text.startsWith(it) }) return FAST
        if (text.length <= 40 && '?' in text) return FAST
        return BALANCED
    }

    /** Wire spelling for OpenAI-style `reasoning_effort` parameters. */
    val reasoningEffort: String
        get() = when (this) {
            AUTO, BALANCED -> "medium"
            FAST -> "low"
            DEEP -> "high"
        }

    /** Anthropic-style thinking budget in tokens. */
    val thinkingBudgetTokens: Int
        get() = when (this) {
            FAST -> 1_024
            AUTO, BALANCED -> 4_096
            DEEP -> 16_384
        }

    /**
     * Local GGUF has no reasoning-effort parameter; the mode caps or extends
     * generation length instead, relative to the user's max-tokens setting.
     */
    fun localMaxTokens(userMaxTokens: Int): Int = when (this) {
        FAST -> minOf(userMaxTokens, 512)
        AUTO, BALANCED -> userMaxTokens
        DEEP -> maxOf(userMaxTokens, 2_048)
    }

    companion object {
        fun fromStored(value: String?): ThinkingMode =
            entries.firstOrNull { it.stableId == value } ?: AUTO

        private val FAST_SIGNALS = listOf(
            "halo", "hai", "hi", "hello", "hey", "pagi", "siang", "sore", "malam",
            "makasih", "terima kasih", "thanks", "thank you", "oke", "ok", "sip",
            "siapa", "apa itu", "kapan", "di mana", "dimana", "berapa",
        )

        private val DEEP_SIGNALS = listOf(
            "debug", "error", "bug", "crash", "stack trace", "exception",
            "refactor", "arsitektur", "architecture", "riset", "research",
            "bandingkan", "compare", "analisis", "analyze", "rencana", "roadmap",
            "migrasi", "migration", "optimasi", "optimize", "keamanan", "security",
            "audit", "buat aplikasi", "bikin aplikasi", "build an app",
            "implementasi", "implement", "fitur lengkap", "dari nol", "from scratch",
            "tidak bisa", "nggak bisa", "gagal", "failed", "perbaiki", "fix ",
            "```", "exception in thread",
        )

        /** Maps an Antigravity effort word onto the closest mode. */
        fun fromAntigravityEffort(effort: String): ThinkingMode = when (effort) {
            "low" -> FAST
            "high", "xhigh" -> DEEP
            else -> BALANCED
        }
    }
}
