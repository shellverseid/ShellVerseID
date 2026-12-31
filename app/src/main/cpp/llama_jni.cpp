// JNI bridge for the bundled llama.cpp engine (local GGUF inference).
//
// Kotlin contract (com.jarves.mh.runtime.local.LlamaNative):
//   load(path, nCtx, nThreads): Long          0 on failure
//   generate(handle, prompt, maxTokens, temperature, callback): Int
//                                             0 on success (incl. clean stop,
//                                             EOG, maxTokens, full context),
//                                             negative on error (see codes below)
//   stop(handle)                              thread-safe, any thread
//   free(handle)                              must not race generate/other calls
//                                             except stop()
//   modelInfo(handle): String                 JSON object, "" on bad handle:
//     {"name":..., "architecture":..., "params":..., "sizeBytes":...,
//      "nCtx":..., "chatTemplate":true|false}
//     sizeBytes is the GGUF file size, params is llama_model_n_params().
//   applyChatTemplate(handle, messagesJson): String
//     messagesJson is a JSON array: [{"role":"system|user|assistant",
//     "content":"..."}, ...]. Extra keys are ignored. Returns the prompt
//     rendered with the model's own chat template including the generation
//     prompt, or "" when the model has no template, the template is not
//     supported by llama_chat_apply_template, or the JSON does not parse.
//     The caller is expected to fall back to ChatML on "".
//
// generate() error codes:
//   -1 invalid argument (bad handle/prompt/callback, maxTokens <= 0)
//   -2 another generate() is already running on this handle
//   -3 prompt tokenizes to >= nCtx tokens (caller should shorten history)
//   -4 llama_process() failed mid-generation (tokens may already be streamed)
//   -5 TokenCallback threw, or the callback could not be resolved
//
// Threading: generate() blocks the calling thread and invokes the callback on
// that same thread. stop() only flips an atomic flag checked between prompt
// chunks and between generated tokens, so worst-case stop latency is one
// decode step. All C++ exceptions are caught at the JNI boundary.

#include <jni.h>

#include "llama.h"

#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <random>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <utility>
#include <vector>

#if defined(__ANDROID__) && __has_include(<android/log.h>)
#include <android/log.h>
#define SV_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ShellVerseLlama", __VA_ARGS__)
#define SV_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ShellVerseLlama", __VA_ARGS__)
#define SV_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ShellVerseLlama", __VA_ARGS__)
#else
#define SV_LOGI(...) std::fprintf(stderr, __VA_ARGS__)
#define SV_LOGW(...) std::fprintf(stderr, __VA_ARGS__)
#define SV_LOGE(...) std::fprintf(stderr, __VA_ARGS__)
#endif

namespace {

struct LlamaHandle {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    std::atomic<bool> stop_requested{false};
    // Serializes generate() against free(). stop() deliberately does not
    // take this mutex. modelInfo()/applyChatTemplate() only read immutable
    // model metadata and do not take it either.
    std::mutex mutex;
    uint64_t file_size = 0;
};

LlamaHandle * from_handle(jlong handle) {
    return reinterpret_cast<LlamaHandle *>(static_cast<intptr_t>(handle));
}

void llama_log_to_android(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr || level < GGML_LOG_LEVEL_WARN) {
        return; // keep logcat quiet; warnings/errors still surface
    }
    if (level >= GGML_LOG_LEVEL_ERROR) {
        SV_LOGE("%s", text);
    } else {
        SV_LOGW("%s", text);
    }
}

void ensure_backend_init() {
    static std::once_flag flag;
    std::call_once(flag, [] {
        llama_log_set(llama_log_to_android, nullptr);
        llama_backend_init();
    });
}

// ---------------------------------------------------------------------------
// UTF-8 / UTF-16 helpers. JNI strings are UTF-16; GetStringUTFChars would
// give modified UTF-8 (surrogate pairs for emoji), which tokenizes wrongly,
// and NewStringUTF cannot take standard 4-byte UTF-8. Convert explicitly.
// ---------------------------------------------------------------------------

void append_utf8(std::string & out, uint32_t cp) {
    if (cp < 0x80) {
        out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

bool jstring_to_utf8(JNIEnv * env, jstring value, std::string & out) {
    out.clear();
    if (value == nullptr) {
        return false;
    }
    const jsize len = env->GetStringLength(value);
    const jchar * chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) {
        return false;
    }
    out.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            const uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
        append_utf8(out, cp);
    }
    env->ReleaseStringChars(value, chars);
    return true;
}

// Splits `pending` into a valid UTF-8 prefix (returned, invalid bytes become
// U+FFFD) and keeps a trailing incomplete multi-byte sequence in `pending`
// so a character split across tokens is never sent to Kotlin half-formed.
std::string take_valid_utf8(std::string & pending) {
    std::string out;
    size_t i = 0;
    const size_t n = pending.size();
    while (i < n) {
        const auto c = static_cast<unsigned char>(pending[i]);
        if (c < 0x80) {
            out.push_back(static_cast<char>(c));
            ++i;
            continue;
        }
        size_t need = 0;
        uint32_t cp = 0;
        uint32_t min_cp = 0;
        if ((c & 0xE0) == 0xC0)      { need = 2; cp = c & 0x1F; min_cp = 0x80; }
        else if ((c & 0xF0) == 0xE0) { need = 3; cp = c & 0x0F; min_cp = 0x800; }
        else if ((c & 0xF8) == 0xF0) { need = 4; cp = c & 0x07; min_cp = 0x10000; }
        else {
            append_utf8(out, 0xFFFD);
            ++i;
            continue;
        }
        if (i + need > n) {
            // Possibly an incomplete sequence: keep it only if the bytes we
            // do have are plausible continuation bytes.
            bool plausible = true;
            for (size_t k = i + 1; k < n; ++k) {
                if ((static_cast<unsigned char>(pending[k]) & 0xC0) != 0x80) {
                    plausible = false;
                    break;
                }
            }
            if (plausible) {
                break;
            }
            append_utf8(out, 0xFFFD);
            ++i;
            continue;
        }
        bool ok = true;
        for (size_t k = 1; k < need; ++k) {
            const auto cc = static_cast<unsigned char>(pending[i + k]);
            if ((cc & 0xC0) != 0x80) {
                ok = false;
                break;
            }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok || cp < min_cp || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            append_utf8(out, 0xFFFD);
            ++i;
            continue;
        }
        out.append(pending, i, need);
        i += need;
    }
    pending.erase(0, i);
    return out;
}

jstring utf8_to_jstring(JNIEnv * env, const std::string & utf8) {
    std::vector<jchar> out;
    out.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        const auto c = static_cast<unsigned char>(utf8[i]);
        uint32_t cp = 0;
        size_t need = 1;
        if (c < 0x80)                { cp = c; }
        else if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; need = 2; }
        else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; need = 3; }
        else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; need = 4; }
        else                         { cp = 0xFFFD; }
        if (need > 1) {
            if (i + need > n) {
                cp = 0xFFFD;
                need = 1;
            } else {
                for (size_t k = 1; k < need; ++k) {
                    cp = (cp << 6) | (static_cast<unsigned char>(utf8[i + k]) & 0x3F);
                }
            }
        }
        i += need;
        if (cp < 0x10000) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

std::string json_escape(const std::string & value) {
    std::string out;
    out.reserve(value.size() + 2);
    for (const char ch : value) {
        switch (ch) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(ch) < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", ch);
                    out += buf;
                } else {
                    out.push_back(ch);
                }
        }
    }
    return out;
}

// ---------------------------------------------------------------------------
// Minimal JSON parser for [{"role":"...","content":"..."}, ...].
// Handles string escapes incl. \uXXXX surrogate pairs; unknown keys have
// their values skipped generically. Bounded sizes; any malformed input
// simply returns false.
// ---------------------------------------------------------------------------

struct JsonParser {
    const char * p;
    const char * end;

    void skip_ws() {
        while (p < end && (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r')) {
            ++p;
        }
    }

    bool consume(char c) {
        skip_ws();
        if (p < end && *p == c) {
            ++p;
            return true;
        }
        return false;
    }

    bool parse_hex4(uint32_t & value) {
        if (end - p < 4) {
            return false;
        }
        value = 0;
        for (int i = 0; i < 4; ++i) {
            const char c = *p++;
            value <<= 4;
            if (c >= '0' && c <= '9')      value |= static_cast<uint32_t>(c - '0');
            else if (c >= 'a' && c <= 'f') value |= static_cast<uint32_t>(c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') value |= static_cast<uint32_t>(c - 'A' + 10);
            else return false;
        }
        return true;
    }

    bool parse_string(std::string & out) {
        skip_ws();
        if (p >= end || *p != '"') {
            return false;
        }
        ++p;
        out.clear();
        while (p < end) {
            const char c = *p++;
            if (c == '"') {
                return true;
            }
            if (c != '\\') {
                out.push_back(c);
                continue;
            }
            if (p >= end) {
                return false;
            }
            const char esc = *p++;
            switch (esc) {
                case '"':  out.push_back('"');  break;
                case '\\': out.push_back('\\'); break;
                case '/':  out.push_back('/');  break;
                case 'b':  out.push_back('\b'); break;
                case 'f':  out.push_back('\f'); break;
                case 'n':  out.push_back('\n'); break;
                case 'r':  out.push_back('\r'); break;
                case 't':  out.push_back('\t'); break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!parse_hex4(cp)) {
                        return false;
                    }
                    if (cp >= 0xD800 && cp <= 0xDBFF && end - p >= 6 &&
                        p[0] == '\\' && p[1] == 'u') {
                        const char * save = p;
                        p += 2;
                        uint32_t lo = 0;
                        if (parse_hex4(lo) && lo >= 0xDC00 && lo <= 0xDFFF) {
                            cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                        } else {
                            p = save;
                        }
                    }
                    append_utf8(out, cp);
                    break;
                }
                default:
                    return false;
            }
        }
        return false;
    }

    bool skip_value(int depth = 0) {
        if (depth > 16) {
            return false;
        }
        skip_ws();
        if (p >= end) {
            return false;
        }
        if (*p == '"') {
            std::string ignored;
            return parse_string(ignored);
        }
        if (*p == '{') {
            ++p;
            if (consume('}')) return true;
            while (true) {
                std::string key;
                if (!parse_string(key) || !consume(':') || !skip_value(depth + 1)) {
                    return false;
                }
                if (consume('}')) return true;
                if (!consume(',')) return false;
            }
        }
        if (*p == '[') {
            ++p;
            if (consume(']')) return true;
            while (true) {
                if (!skip_value(depth + 1)) {
                    return false;
                }
                if (consume(']')) return true;
                if (!consume(',')) return false;
            }
        }
        // number / true / false / null: consume up to a delimiter
        const char * start = p;
        while (p < end && *p != ',' && *p != '}' && *p != ']' &&
               *p != ' ' && *p != '\t' && *p != '\n' && *p != '\r') {
            ++p;
        }
        return p > start;
    }
};

bool parse_messages(const std::string & json,
                    std::vector<std::pair<std::string, std::string>> & messages) {
    messages.clear();
    JsonParser parser{json.data(), json.data() + json.size()};
    if (!parser.consume('[')) {
        return false;
    }
    if (parser.consume(']')) {
        return true;
    }
    while (true) {
        if (messages.size() >= 512 || !parser.consume('{')) {
            return false;
        }
        std::string role;
        std::string content;
        bool have_role = false;
        bool have_content = false;
        if (!parser.consume('}')) {
            while (true) {
                std::string key;
                if (!parser.parse_string(key) || !parser.consume(':')) {
                    return false;
                }
                if (key == "role") {
                    if (!parser.parse_string(role)) return false;
                    have_role = true;
                } else if (key == "content") {
                    if (!parser.parse_string(content)) return false;
                    have_content = true;
                } else if (!parser.skip_value()) {
                    return false;
                }
                if (parser.consume('}')) break;
                if (!parser.consume(',')) return false;
            }
        }
        if (!have_role || !have_content || role.empty()) {
            return false;
        }
        messages.emplace_back(std::move(role), std::move(content));
        if (parser.consume(']')) {
            return true;
        }
        if (!parser.consume(',')) {
            return false;
        }
    }
}

// Fills `batch` with tokens at consecutive positions from pos_0; only the
// last token requests output logits (that is what the sampler reads).
bool batch_set_tokens(llama_batch_ext * batch, const llama_token * tokens,
                      int32_t n_tokens, llama_pos pos_0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (idx < 0) {
            return false;
        }
        const llama_pos pos = pos_0 + i;
        if (!llama_batch_ext_set_pos(batch, idx, &pos)) {
            return false;
        }
    }
    return n_tokens == 0 ||
           llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
}

struct SamplerGuard {
    llama_sampler * sampler = nullptr;
    ~SamplerGuard() {
        if (sampler != nullptr) {
            llama_sampler_free(sampler);
        }
    }
};

struct BatchGuard {
    llama_batch_ext * batch = nullptr;
    ~BatchGuard() {
        if (batch != nullptr) {
            llama_batch_ext_free(batch);
        }
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_load(JNIEnv * env, jobject /*thiz*/,
                                                  jstring jpath, jint n_ctx,
                                                  jint n_threads) {
    try {
        std::string path;
        if (!jstring_to_utf8(env, jpath, path) || path.empty()) {
            return 0;
        }
        struct stat st {};
        if (::stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode) || st.st_size <= 0) {
            SV_LOGE("load: not a readable file: %s", path.c_str());
            return 0;
        }

        ensure_backend_init();

        llama_model_params model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0; // CPU only
        model_params.load_mode = LLAMA_LOAD_MODE_MMAP;

        llama_model * model = llama_model_load_from_file(path.c_str(), model_params);
        if (model == nullptr) {
            SV_LOGE("load: llama_model_load_from_file failed: %s", path.c_str());
            return 0;
        }

        int32_t threads = n_threads;
        if (threads <= 0) {
            const unsigned hw = std::thread::hardware_concurrency();
            threads = hw > 0 ? static_cast<int32_t>(hw < 4 ? hw : 4) : 4;
        }
        if (threads > 16) {
            threads = 16;
        }
        uint32_t ctx_size = n_ctx > 0 ? static_cast<uint32_t>(n_ctx) : 4096;
        if (ctx_size < 128) {
            ctx_size = 128;
        }
        if (ctx_size > 131072) {
            ctx_size = 131072;
        }

        llama_context_params ctx_params = llama_context_default_params();
        ctx_params.n_ctx = ctx_size;
        ctx_params.n_batch = ctx_size < 512 ? ctx_size : 512;
        ctx_params.n_ubatch = ctx_params.n_batch;
        ctx_params.n_threads = threads;
        ctx_params.n_threads_batch = threads;
        ctx_params.embeddings = false;
        ctx_params.offload_kqv = false;

        llama_context * ctx = llama_init_from_model(model, ctx_params);
        if (ctx == nullptr) {
            SV_LOGE("load: llama_init_from_model failed (n_ctx=%u)", ctx_size);
            llama_model_free(model);
            return 0;
        }

        auto * handle = new LlamaHandle();
        handle->model = model;
        handle->ctx = ctx;
        handle->vocab = llama_model_get_vocab(model);
        handle->file_size = static_cast<uint64_t>(st.st_size);
        SV_LOGI("load: ok n_ctx=%u threads=%d size=%llu", llama_n_ctx(ctx), threads,
                static_cast<unsigned long long>(handle->file_size));
        return static_cast<jlong>(reinterpret_cast<intptr_t>(handle));
    } catch (...) {
        SV_LOGE("load: exception");
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_generate(
        JNIEnv * env, jobject /*thiz*/, jlong jhandle, jstring jprompt,
        jint max_tokens, jfloat temperature, jobject callback) {
    try {
        LlamaHandle * handle = from_handle(jhandle);
        std::string prompt;
        if (handle == nullptr || handle->ctx == nullptr || callback == nullptr ||
            max_tokens <= 0 || !jstring_to_utf8(env, jprompt, prompt)) {
            return -1;
        }

        std::unique_lock<std::mutex> lock(handle->mutex, std::try_to_lock);
        if (!lock.owns_lock()) {
            return -2;
        }
        handle->stop_requested.store(false);

        jclass callback_class = env->GetObjectClass(callback);
        jmethodID on_token = callback_class != nullptr
                ? env->GetMethodID(callback_class, "onToken",
                                   "(Ljava/lang/String;)Z")
                : nullptr;
        if (callback_class != nullptr) {
            env->DeleteLocalRef(callback_class);
        }
        if (on_token == nullptr) {
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
            return -5;
        }

        // Tokenize. parse_special so chat-template control tokens in the
        // rendered prompt (e.g. <|im_start|>) become real tokens.
        const int32_t n_prompt_needed = -llama_tokenize(
                handle->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                nullptr, 0, true, true);
        if (n_prompt_needed <= 0) {
            return -1;
        }
        const int32_t n_ctx = static_cast<int32_t>(llama_n_ctx(handle->ctx));
        if (n_prompt_needed >= n_ctx) {
            SV_LOGW("generate: prompt %d tokens >= n_ctx %d", n_prompt_needed, n_ctx);
            return -3;
        }
        std::vector<llama_token> prompt_tokens(static_cast<size_t>(n_prompt_needed));
        if (llama_tokenize(handle->vocab, prompt.c_str(),
                           static_cast<int32_t>(prompt.size()), prompt_tokens.data(),
                           n_prompt_needed, true, true) < 0) {
            return -1;
        }

        SamplerGuard sampler;
        sampler.sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        if (sampler.sampler == nullptr) {
            return -4;
        }
        if (temperature <= 0.0f) {
            llama_sampler_chain_add(sampler.sampler, llama_sampler_init_greedy());
        } else {
            llama_sampler_chain_add(sampler.sampler, llama_sampler_init_min_p(0.05f, 1));
            llama_sampler_chain_add(sampler.sampler, llama_sampler_init_top_p(0.95f, 1));
            llama_sampler_chain_add(sampler.sampler, llama_sampler_init_temp(temperature));
            const uint32_t seed = static_cast<uint32_t>(
                    std::chrono::steady_clock::now().time_since_epoch().count()) ^
                    std::random_device{}();
            llama_sampler_chain_add(sampler.sampler, llama_sampler_init_dist(seed));
        }

        BatchGuard batch;
        batch.batch = llama_batch_ext_init(handle->ctx);
        if (batch.batch == nullptr) {
            return -4;
        }

        // Fresh KV state for every generate() call: the Kotlin layer sends
        // the full rendered history as the prompt each time.
        llama_memory_clear(llama_get_memory(handle->ctx), true);

        const int32_t n_batch = static_cast<int32_t>(llama_n_batch(handle->ctx));
        llama_pos pos = 0;
        for (int32_t offset = 0; offset < n_prompt_needed; offset += n_batch) {
            if (handle->stop_requested.load()) {
                return 0;
            }
            const int32_t chunk = n_prompt_needed - offset < n_batch
                    ? n_prompt_needed - offset : n_batch;
            if (!batch_set_tokens(batch.batch, prompt_tokens.data() + offset, chunk, pos)) {
                return -4;
            }
            const int32_t rc = llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE,
                                             batch.batch);
            if (rc != 0) {
                SV_LOGE("generate: prompt decode failed rc=%d", rc);
                return -4;
            }
            pos += chunk;
        }

        std::string pending; // bytes not yet sent (incomplete UTF-8 tail)
        bool callback_stopped = false;
        int32_t generated = 0;

        auto flush_pending = [&](bool final_flush) -> int {
            // Returns 0 to continue, 1 if the callback asked to stop,
            // -5 on callback exception.
            std::string text = take_valid_utf8(pending);
            if (final_flush && !pending.empty()) {
                append_utf8(text, 0xFFFD);
                pending.clear();
            }
            if (text.empty()) {
                return 0;
            }
            jstring jtext = utf8_to_jstring(env, text);
            if (jtext == nullptr) {
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
                return -5;
            }
            const jboolean keep_going =
                    env->CallBooleanMethod(callback, on_token, jtext);
            env->DeleteLocalRef(jtext);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return -5;
            }
            return keep_going == JNI_TRUE ? 0 : 1;
        };

        while (generated < max_tokens) {
            if (handle->stop_requested.load()) {
                break;
            }
            const llama_token token =
                    llama_sampler_sample(sampler.sampler, handle->ctx, -1);
            if (llama_vocab_is_eog(handle->vocab, token)) {
                break;
            }
            char piece[256];
            int32_t piece_len = llama_token_to_piece(handle->vocab, token, piece,
                                                     sizeof(piece), 0, false);
            if (piece_len < 0) {
                std::vector<char> big(static_cast<size_t>(-piece_len));
                piece_len = llama_token_to_piece(handle->vocab, token, big.data(),
                                                 static_cast<int32_t>(big.size()),
                                                 0, false);
                if (piece_len > 0) {
                    pending.append(big.data(), static_cast<size_t>(piece_len));
                }
            } else if (piece_len > 0) {
                pending.append(piece, static_cast<size_t>(piece_len));
            }
            ++generated;

            const int flush_rc = flush_pending(false);
            if (flush_rc < 0) {
                return flush_rc;
            }
            if (flush_rc == 1) {
                callback_stopped = true;
                break;
            }
            if (generated >= max_tokens) {
                break;
            }
            if (pos >= n_ctx) {
                break; // context full: stop cleanly with what we have
            }
            if (!batch_set_tokens(batch.batch, &token, 1, pos)) {
                return -4;
            }
            const int32_t rc = llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE,
                                             batch.batch);
            if (rc == 1) {
                break; // no KV slot left: context full, clean stop
            }
            if (rc != 0) {
                SV_LOGE("generate: decode failed rc=%d after %d tokens", rc, generated);
                return -4;
            }
            ++pos;
        }

        if (!callback_stopped) {
            const int flush_rc = flush_pending(true);
            if (flush_rc < 0) {
                return flush_rc;
            }
        }
        return 0;
    } catch (...) {
        SV_LOGE("generate: exception");
        return -4;
    }
}

JNIEXPORT void JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_stop(JNIEnv * /*env*/, jobject /*thiz*/,
                                                  jlong jhandle) {
    LlamaHandle * handle = from_handle(jhandle);
    if (handle != nullptr) {
        handle->stop_requested.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_free(JNIEnv * /*env*/, jobject /*thiz*/,
                                                  jlong jhandle) {
    try {
        LlamaHandle * handle = from_handle(jhandle);
        if (handle == nullptr) {
            return;
        }
        {
            // Waits for an in-flight generate() to finish. Contract says
            // free() is not called while generating; this is just a guard.
            std::lock_guard<std::mutex> lock(handle->mutex);
            if (handle->ctx != nullptr) {
                llama_free(handle->ctx);
            }
            if (handle->model != nullptr) {
                llama_model_free(handle->model);
            }
        }
        delete handle;
    } catch (...) {
        SV_LOGE("free: exception");
    }
}

JNIEXPORT jstring JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_modelInfo(JNIEnv * env, jobject /*thiz*/,
                                                       jlong jhandle) {
    try {
        LlamaHandle * handle = from_handle(jhandle);
        if (handle == nullptr || handle->model == nullptr) {
            return utf8_to_jstring(env, "");
        }
        char buf[512];
        std::string name;
        if (llama_model_meta_val_str(handle->model, "general.name", buf,
                                     sizeof(buf)) > 0) {
            name = buf;
        } else if (llama_model_desc(handle->model, buf, sizeof(buf)) > 0) {
            name = buf;
        }
        std::string architecture;
        if (llama_model_meta_val_str(handle->model, "general.architecture", buf,
                                     sizeof(buf)) > 0) {
            architecture = buf;
        }
        const char * tmpl = llama_model_chat_template(handle->model, nullptr);
        const bool has_template = tmpl != nullptr && tmpl[0] != '\0';

        char json[2048];
        std::snprintf(json, sizeof(json),
                      "{\"name\":\"%s\",\"architecture\":\"%s\",\"params\":%llu,"
                      "\"sizeBytes\":%llu,\"nCtx\":%u,\"chatTemplate\":%s}",
                      json_escape(name).c_str(), json_escape(architecture).c_str(),
                      static_cast<unsigned long long>(
                              llama_model_n_params(handle->model)),
                      static_cast<unsigned long long>(handle->file_size),
                      handle->ctx != nullptr ? llama_n_ctx(handle->ctx) : 0,
                      has_template ? "true" : "false");
        return utf8_to_jstring(env, json);
    } catch (...) {
        return utf8_to_jstring(env, "");
    }
}

JNIEXPORT jstring JNICALL
Java_com_jarves_mh_runtime_local_LlamaNative_applyChatTemplate(
        JNIEnv * env, jobject /*thiz*/, jlong jhandle, jstring jmessages) {
    try {
        LlamaHandle * handle = from_handle(jhandle);
        std::string json;
        if (handle == nullptr || handle->model == nullptr ||
            !jstring_to_utf8(env, jmessages, json)) {
            return utf8_to_jstring(env, "");
        }
        const char * tmpl = llama_model_chat_template(handle->model, nullptr);
        if (tmpl == nullptr || tmpl[0] == '\0') {
            return utf8_to_jstring(env, ""); // caller falls back to ChatML
        }
        std::vector<std::pair<std::string, std::string>> messages;
        if (!parse_messages(json, messages) || messages.empty()) {
            SV_LOGW("applyChatTemplate: unparseable messagesJson");
            return utf8_to_jstring(env, "");
        }
        std::vector<llama_chat_message> chat(messages.size());
        size_t total_chars = 0;
        for (size_t i = 0; i < messages.size(); ++i) {
            chat[i].role = messages[i].first.c_str();
            chat[i].content = messages[i].second.c_str();
            total_chars += messages[i].first.size() + messages[i].second.size();
        }
        std::vector<char> out(total_chars * 2 + 1024);
        int32_t written = llama_chat_apply_template(
                tmpl, chat.data(), chat.size(), true, out.data(),
                static_cast<int32_t>(out.size()));
        if (written > static_cast<int32_t>(out.size())) {
            out.resize(static_cast<size_t>(written));
            written = llama_chat_apply_template(
                    tmpl, chat.data(), chat.size(), true, out.data(),
                    static_cast<int32_t>(out.size()));
        }
        if (written <= 0) {
            // Template not in llama.cpp's supported set: caller falls back.
            return utf8_to_jstring(env, "");
        }
        return utf8_to_jstring(env, std::string(out.data(),
                                               static_cast<size_t>(written)));
    } catch (...) {
        return utf8_to_jstring(env, "");
    }
}

} // extern "C"
