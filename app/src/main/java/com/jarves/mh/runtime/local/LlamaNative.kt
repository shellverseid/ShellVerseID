package com.jarves.mh.runtime.local

/**
 * JNI surface of the bundled llama.cpp engine (`libshellverse_llama.so`).
 *
 * This is the exact contract the native side implements; do not rename the
 * class, the methods, or [TokenCallback] without changing the C++ JNI names
 * to match.
 *
 * Native-side conventions the Kotlin layer relies on:
 * - [load] returns `0L` when the model cannot be loaded.
 * - [generate] returns `0` on success (including a clean stop) and a
 *   non-zero error code on failure. It blocks the calling thread and invokes
 *   [TokenCallback.onToken] once per generated text piece, on that same
 *   thread. Returning `false` from the callback, or calling [stop] from
 *   another thread, must make [generate] return promptly.
 * - [applyChatTemplate] receives a JSON array of chat messages,
 *   `[{"role":"user","content":"..."}]`, and returns the fully rendered
 *   prompt including the generation prompt (the trailing assistant header).
 *   It returns an empty string when the model has no usable chat template,
 *   in which case the caller falls back to ChatML.
 */
class LlamaNative {

    /** Receives generated text pieces. Return `false` to stop generation. */
    interface TokenCallback {
        fun onToken(text: String): Boolean
    }

    /** Loads the GGUF model at [path]; returns an opaque handle, or `0L` on failure. */
    external fun load(path: String, nCtx: Int, nThreads: Int): Long

    /**
     * Generates up to [maxTokens] tokens for [prompt], streaming pieces to
     * [callback]. Blocks until done, stopped, or failed. Returns `0` on
     * success, non-zero on failure.
     */
    external fun generate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        callback: TokenCallback,
    ): Int

    /** Asks an in-flight [generate] on [handle] to stop. Safe to call from any thread. */
    external fun stop(handle: Long)

    /** Releases a handle from [load]. The handle must not be generating. */
    external fun free(handle: Long)

    /** Human-readable model description (architecture, parameters, context), or empty. */
    external fun modelInfo(handle: Long): String

    /**
     * Renders [messagesJson] (`[{"role":"...","content":"..."}]`) through the
     * model's own chat template, including the generation prompt. Returns an
     * empty string when no template is available.
     */
    external fun applyChatTemplate(handle: Long, messagesJson: String): String

    companion object {
        /**
         * True when `libshellverse_llama.so` loaded. Builds without the
         * native engine (or an unsupported ABI) report false here instead of
         * crashing on the first external call; check this before use.
         */
        val isAvailable: Boolean =
            runCatching { System.loadLibrary("shellverse_llama") }.isSuccess
    }
}
