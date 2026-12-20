/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Thin JNI bridge for on-device subtitle translation.
 *
 * All inference is performed by the vendored llama.cpp (MIT, v1.2.0,
 * commit 7b923e60af99239b876f33c192b736623ab573cf). This file only
 * marshals strings, owns one llama_model + one llama_context per handle and
 * drives the documented llama.cpp sampling loop. It is not an inference
 * engine: model loading, tokenisation, chat templates, sampling and the CPU
 * kernels all come from llama.cpp's public C API.
 *
 * Error contract: every native method throws
 * org.schabi.newpipe.subtitle.ondevice.LlamaNativeException(code, message)
 * on failure; codes are mirrored in LlamaErrorCode.kt.
 */

#include <jni.h>
#include <android/log.h>
#include <llama.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#include <sys/stat.h>

#define LOG_TAG "NewPipeLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define NP_JNI_CLASS "org/schabi/newpipe/subtitle/ondevice/LlamaBridge"
#define NP_JNI_EXCEPTION_CLASS "org/schabi/newpipe/subtitle/ondevice/LlamaNativeException"

namespace {

// Must match LlamaErrorCode in LlamaBridge.kt.
constexpr jint ERR_OK = 0;
constexpr jint ERR_CANCELLED = 1;
constexpr jint ERR_INVALID_ARGUMENT = 2;
constexpr jint ERR_MODEL_LOAD_FAILED = 3;
constexpr jint ERR_OUT_OF_MEMORY = 4;
constexpr jint ERR_CONTEXT_OVERFLOW = 5;
constexpr jint ERR_DECODE_FAILED = 6;
constexpr jint ERR_UNSUPPORTED = 7;
constexpr jint ERR_ABORTED = 8;
constexpr jint ERR_INTERNAL = 9;

constexpr size_t MAX_OUTPUT_BYTES = 1024 * 1024;
constexpr int32_t MAX_TOKENS_LIMIT = 8192;

// ---------------------------------------------------------------------------
// UTF-8 <-> UTF-16 helpers. JNI's GetStringUTFChars/NewStringUTF use modified
// UTF-8, which mangles astral characters (emoji, rare CJK) - keep everything in
// standard UTF-8 so tokenisation sees the same bytes as the subtitle text.
// ---------------------------------------------------------------------------

std::string toUtf8(JNIEnv * env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const jsize len = env->GetStringLength(value);
    const jchar * chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3);
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            const uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                ++i;
            }
        }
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
    env->ReleaseStringChars(value, chars);
    return out;
}

jstring fromUtf8(JNIEnv * env, const std::string & s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0xFFFD;
        size_t extra = 0;
        if (c < 0x80) {
            cp = c;
        } else if ((c & 0xE0) == 0xC0) {
            cp = c & 0x1F;
            extra = 1;
        } else if ((c & 0xF0) == 0xE0) {
            cp = c & 0x0F;
            extra = 2;
        } else if ((c & 0xF8) == 0xF0) {
            cp = c & 0x07;
            extra = 3;
        } else {
            ++i;
            out.push_back(static_cast<jchar>(0xFFFD));
            continue;
        }
        if (i + extra >= s.size()) {
            i = s.size();
            out.push_back(static_cast<jchar>(0xFFFD));
            break;
        }
        bool ok = true;
        for (size_t k = 1; k <= extra; ++k) {
            const unsigned char cc = static_cast<unsigned char>(s[i + k]);
            if ((cc & 0xC0) != 0x80) {
                ok = false;
                break;
            }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) {
            ++i;
            out.push_back(static_cast<jchar>(0xFFFD));
            continue;
        }
        i += extra + 1;
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<jchar>(cp));
        } else if (cp <= 0x10FFFF) {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 | (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 | (cp & 0x3FF)));
        } else {
            out.push_back(static_cast<jchar>(0xFFFD));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// ---------------------------------------------------------------------------
// Error reporting
// ---------------------------------------------------------------------------

void throwLlamaError(JNIEnv * env, jint code, const std::string & message) {
    if (env->ExceptionCheck()) {
        return;
    }
    jclass cls = env->FindClass(NP_JNI_EXCEPTION_CLASS);
    if (cls != nullptr) {
        jmethodID ctor = env->GetMethodID(cls, "<init>", "(ILjava/lang/String;)V");
        if (ctor != nullptr) {
            jstring jmsg = fromUtf8(env, message);
            jobject ex = env->NewObject(cls, ctor, code, jmsg);
            if (ex != nullptr) {
                env->Throw(static_cast<jthrowable>(ex));
            }
            if (jmsg != nullptr) {
                env->DeleteLocalRef(jmsg);
            }
            env->DeleteLocalRef(cls);
            return;
        }
        env->DeleteLocalRef(cls);
    }
    // The Kotlin exception class was not found (should never happen): fall
    // back to a runtime exception so the call still fails loudly.
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    jclass rt = env->FindClass("java/lang/RuntimeException");
    if (rt != nullptr) {
        const std::string text = "llama native error " + std::to_string(code) + ": " + message;
        env->ThrowNew(rt, text.c_str());
        env->DeleteLocalRef(rt);
    }
}

// ---------------------------------------------------------------------------
// llama.cpp logging / abort callback / session state
// ---------------------------------------------------------------------------

struct LlamaSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    uint32_t nCtx = 0;

    // Serialises generation, model info and free. nativeCancel does NOT take
    // this lock: it only flips an atomic flag so an in-flight decode aborts.
    std::mutex mutex;
    std::atomic<bool> cancelRequested{false};
    std::atomic<int64_t> activeRequest{0};

    // Metrics of the most recent successful generation (guarded by mutex).
    struct LastStats {
        int32_t promptTokens = 0;
        int32_t generatedTokens = 0;
        int64_t prefillMs = 0;
        int64_t ttftMs = 0;
        int64_t decodeMs = 0;
        int64_t totalMs = 0;
        double tokensPerSecond = 0.0;
        bool limitReached = false;
        bool valid = false;
    };
    LastStats lastStats;
};

void llamaLogCallback(enum ggml_log_level level, const char * text, void * /* user_data */) {
    if (text == nullptr) {
        return;
    }
    int priority = ANDROID_LOG_INFO;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: priority = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  priority = ANDROID_LOG_WARN; break;
        case GGML_LOG_LEVEL_DEBUG: priority = ANDROID_LOG_DEBUG; break;
        default: break;
    }
    __android_log_print(priority, LOG_TAG, "%s", text);
}

bool abortCallback(void * data) {
    auto * session = static_cast<LlamaSession *>(data);
    return session != nullptr && session->cancelRequested.load(std::memory_order_acquire);
}

void ensureBackend() {
    static std::once_flag once;
    std::call_once(once, []() {
        llama_log_set(llamaLogCallback, nullptr);
        llama_backend_init();
        LOGI("llama.cpp backend initialised: %s", llama_print_system_info());
    });
}

// Formats [system, user] with the model's built-in chat template. Falls back
// to ChatML for models without a template supported by llama_chat_apply_template.
std::string buildPrompt(LlamaSession * session, const std::string & system, const std::string & user) {
    const llama_chat_message messages[2] = {
            {"system", system.c_str()},
            {"user", user.c_str()},
    };
    const char * tmpl = llama_model_chat_template(session->model, nullptr);
    if (tmpl != nullptr) {
        size_t capacity = (system.size() + user.size()) * 2 + 2048;
        std::vector<char> buf(capacity, '\0');
        int32_t written = llama_chat_apply_template(
                tmpl, messages, 2, /* add_ass = */ true, buf.data(), static_cast<int32_t>(buf.size()));
        if (written > static_cast<int32_t>(buf.size())) {
            buf.assign(static_cast<size_t>(written) + 1, '\0');
            written = llama_chat_apply_template(
                    tmpl, messages, 2, true, buf.data(), static_cast<int32_t>(buf.size()));
        }
        if (written > 0) {
            return std::string(buf.data(), static_cast<size_t>(written));
        }
        LOGW("llama_chat_apply_template failed (%d); falling back to ChatML", written);
    }
    return "<|im_start|>system\n" + system + "<|im_end|>\n"
           "<|im_start|>user\n" + user + "<|im_end|>\n"
           "<|im_start|>assistant\n";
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

// ---------------------------------------------------------------------------
// Generation helpers shared by the chat-template and raw-prompt entry points
// ---------------------------------------------------------------------------

using SteadyClock = std::chrono::steady_clock;

int64_t msBetween(SteadyClock::time_point from, SteadyClock::time_point to) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(to - from).count();
}

bool validSamplingParams(jint maxTokens, jfloat temperature, jint topK, jfloat topP,
                         jfloat repeatPenalty) {
    if (maxTokens < 1 || maxTokens > MAX_TOKENS_LIMIT) {
        return false;
    }
    if (topK < 0 || topK > 1000 || topP < 0.0f || topP > 1.0f) {
        return false;
    }
    if (temperature < 0.0f || temperature > 5.0f) {
        return false;
    }
    // 0.0 means "use the default" (no penalty); values below 1.0 would reward repetition.
    if (repeatPenalty < 0.0f || repeatPenalty > 4.0f) {
        return false;
    }
    return true;
}

// Runs one blocking generation. [addSpecial] controls whether llama_tokenize adds the
// tokenizer's special tokens: chat-template prompts use true; raw prompts that already
// contain the model's special tokens (e.g. Hy-MT2's <｜hy_begin▁of▁sentence｜>) use false.
// [prompt] is always tokenized with parse_special = true.
jstring generateImpl(JNIEnv * env, LlamaSession * session, jlong requestId,
                     const std::string & prompt, bool addSpecial,
                     jint maxTokens, jfloat temperature, jint topK, jfloat topP,
                     jint seed, jfloat repeatPenalty) {
    if (session == nullptr || session->ctx == nullptr || session->model == nullptr) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "model is not loaded");
        return nullptr;
    }
    if (!validSamplingParams(maxTokens, temperature, topK, topP, repeatPenalty)) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "invalid sampling parameters");
        return nullptr;
    }
    if (prompt.empty()) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "prompt is empty");
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(session->mutex);
    session->cancelRequested.store(false, std::memory_order_release);
    session->activeRequest.store(requestId, std::memory_order_release);
    struct ActiveRequestReset {
        LlamaSession * session;
        ~ActiveRequestReset() {
            session->activeRequest.store(0, std::memory_order_release);
        }
    } activeReset{session};
    session->lastStats.valid = false;

    llama_context * ctx = session->ctx;
    const llama_vocab * vocab = session->vocab;
    const uint32_t nCtx = session->nCtx;
    const auto tStart = SteadyClock::now();

    try {
        // First call returns -needed (negative) when the buffer is too small.
        int32_t nPrompt = -llama_tokenize(
                vocab, prompt.data(), static_cast<int32_t>(prompt.size()), nullptr, 0,
                addSpecial, /* parse_special = */ true);
        if (nPrompt <= 0) {
            if (session->cancelRequested.load(std::memory_order_acquire)) {
                throwLlamaError(env, ERR_CANCELLED, "generation cancelled");
            } else {
                throwLlamaError(env, ERR_INTERNAL, "failed to tokenize the prompt");
            }
            return nullptr;
        }
        if (static_cast<uint32_t>(nPrompt) + static_cast<uint32_t>(maxTokens) + 4u > nCtx) {
            throwLlamaError(env, ERR_CONTEXT_OVERFLOW,
                            "prompt and max tokens exceed the context size");
            return nullptr;
        }
        std::vector<llama_token> promptTokens(static_cast<size_t>(nPrompt));
        if (llama_tokenize(vocab, prompt.data(), static_cast<int32_t>(prompt.size()),
                           promptTokens.data(), nPrompt, addSpecial, true) < 0) {
            throwLlamaError(env, ERR_INTERNAL, "failed to tokenize the prompt");
            return nullptr;
        }
        const auto tTokenized = SteadyClock::now();

        // Fresh conversation for every request (no KV prefix reuse yet).
        llama_memory_clear(llama_get_memory(ctx), true);

        SamplerGuard samplerGuard;
        samplerGuard.sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
        if (samplerGuard.sampler == nullptr) {
            throwLlamaError(env, ERR_INTERNAL, "failed to create the sampler chain");
            return nullptr;
        }
        // Repetition penalty is applied before top-k/top-p/temperature, as in llama.cpp's
        // own examples. penalty_last_n = 64 (recent prompt + generated tokens).
        if (repeatPenalty > 1.0f) {
            llama_sampler_chain_add(samplerGuard.sampler,
                    llama_sampler_init_penalties(
                            llama_vocab_n_tokens(vocab), 64, repeatPenalty, 0.0f, 0.0f));
        }
        if (temperature <= 0.0f) {
            llama_sampler_chain_add(samplerGuard.sampler, llama_sampler_init_greedy());
        } else {
            if (topK > 0) {
                llama_sampler_chain_add(samplerGuard.sampler, llama_sampler_init_top_k(topK));
            }
            if (topP > 0.0f && topP < 1.0f) {
                llama_sampler_chain_add(samplerGuard.sampler, llama_sampler_init_top_p(topP, 1));
            }
            llama_sampler_chain_add(samplerGuard.sampler, llama_sampler_init_temp(temperature));
            llama_sampler_chain_add(samplerGuard.sampler, llama_sampler_init_dist(static_cast<uint32_t>(seed)));
        }

        BatchGuard batchGuard;
        batchGuard.batch = llama_batch_ext_init(ctx);
        if (batchGuard.batch == nullptr) {
            throwLlamaError(env, ERR_OUT_OF_MEMORY, "failed to create the llama batch");
            return nullptr;
        }
        llama_batch_ext * batch = batchGuard.batch;

        std::string output;
        output.reserve(1024);
        const llama_token * tokens = promptTokens.data();
        int32_t nTokens = nPrompt;
        llama_token sampled = 0;
        int32_t generated = 0;
        bool truncated = false;
        bool firstProcess = true;
        bool haveTtft = false;
        int64_t prefillMs = 0;
        int64_t ttftMs = 0;
        SteadyClock::time_point ttftAt = tStart;

        while (true) {
            if (session->cancelRequested.load(std::memory_order_acquire)) {
                llama_memory_clear(llama_get_memory(ctx), true);
                throwLlamaError(env, ERR_CANCELLED, "generation cancelled");
                return nullptr;
            }
            const llama_pos pos0 = llama_memory_seq_pos_max(llama_get_memory(ctx), 0) + 1;
            if (static_cast<uint32_t>(pos0 + nTokens) > nCtx) {
                llama_memory_clear(llama_get_memory(ctx), true);
                throwLlamaError(env, ERR_CONTEXT_OVERFLOW, "context size exceeded while generating");
                return nullptr;
            }

            llama_batch_ext_clear(batch);
            for (int32_t i = 0; i < nTokens; ++i) {
                const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
                if (idx < 0) {
                    llama_memory_clear(llama_get_memory(ctx), true);
                    throwLlamaError(env, ERR_INTERNAL, "failed to add a token to the batch");
                    return nullptr;
                }
                const llama_pos pos = pos0 + i;
                if (!llama_batch_ext_set_pos(batch, idx, &pos)) {
                    llama_memory_clear(llama_get_memory(ctx), true);
                    throwLlamaError(env, ERR_INTERNAL, "failed to set a token position");
                    return nullptr;
                }
            }
            llama_batch_ext_set_output_logits(batch, nTokens - 1, true);

            const int32_t ret = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
            if (ret != 0) {
                llama_memory_clear(llama_get_memory(ctx), true);
                if (session->cancelRequested.load(std::memory_order_acquire)) {
                    throwLlamaError(env, ERR_CANCELLED, "generation cancelled");
                } else if (ret == 2) {
                    throwLlamaError(env, ERR_ABORTED, "generation aborted by llama.cpp");
                } else {
                    throwLlamaError(env, ERR_DECODE_FAILED,
                                    "llama_process failed with code " + std::to_string(ret));
                }
                return nullptr;
            }
            if (firstProcess) {
                prefillMs = msBetween(tTokenized, SteadyClock::now());
                firstProcess = false;
            }

            sampled = llama_sampler_sample(samplerGuard.sampler, ctx, -1);
            if (sampled < 0) {
                llama_memory_clear(llama_get_memory(ctx), true);
                throwLlamaError(env, ERR_INTERNAL, "sampler returned an invalid token");
                return nullptr;
            }
            if (!haveTtft) {
                ttftAt = SteadyClock::now();
                ttftMs = msBetween(tStart, ttftAt);
                haveTtft = true;
            }
            if (llama_vocab_is_eog(vocab, sampled)) {
                break;
            }

            char piece[512];
            int32_t pieceLen = llama_token_to_piece(
                    vocab, sampled, piece, static_cast<int32_t>(sizeof(piece)), 0, false);
            if (pieceLen < 0) {
                // Token piece larger than our stack buffer.
                std::vector<char> big(static_cast<size_t>(-pieceLen) + 1, '\0');
                pieceLen = llama_token_to_piece(
                        vocab, sampled, big.data(), static_cast<int32_t>(big.size()), 0, false);
                if (pieceLen > 0) {
                    output.append(big.data(), static_cast<size_t>(pieceLen));
                }
            } else if (pieceLen > 0) {
                output.append(piece, static_cast<size_t>(pieceLen));
            }

            ++generated;
            if (generated >= maxTokens) {
                truncated = true;
                break;
            }
            if (output.size() >= MAX_OUTPUT_BYTES) {
                truncated = true;
                break;
            }
            tokens = &sampled;
            nTokens = 1;
        }

        const auto tEnd = SteadyClock::now();
        const int64_t totalMs = msBetween(tStart, tEnd);
        const int64_t decodeMs = haveTtft ? msBetween(ttftAt, tEnd) : 0;
        const double tps = generated > 0 && decodeMs > 0
                ? static_cast<double>(generated) * 1000.0 / static_cast<double>(decodeMs)
                : 0.0;
        LlamaSession::LastStats & stats = session->lastStats;
        stats.promptTokens = nPrompt;
        stats.generatedTokens = generated;
        stats.prefillMs = prefillMs;
        stats.ttftMs = ttftMs;
        stats.decodeMs = decodeMs;
        stats.totalMs = totalMs;
        stats.tokensPerSecond = tps;
        stats.limitReached = truncated;
        stats.valid = true;

        LOGI("generated %d token(s), %zu byte(s)%s | prompt=%d tok, prefill=%lld ms, "
             "ttft=%lld ms, decode=%lld ms (%.1f tok/s)",
             generated, output.size(), truncated ? " [limit reached]" : "", nPrompt,
             static_cast<long long>(prefillMs), static_cast<long long>(ttftMs),
             static_cast<long long>(decodeMs), tps);
        return fromUtf8(env, output);
    } catch (const std::bad_alloc &) {
        throwLlamaError(env, ERR_OUT_OF_MEMORY, "out of memory while generating");
        return nullptr;
    } catch (...) {
        throwLlamaError(env, ERR_INTERNAL, "unexpected native error while generating");
        return nullptr;
    }
}

// Replaces tabs/newlines so a single metadata value stays inside one TSV field.
std::string sanitizeField(const std::string & value) {
    std::string out = value;
    for (char & c : out) {
        if (c == '\t' || c == '\n' || c == '\r') {
            c = ' ';
        }
    }
    return out;
}

std::string readMetaString(llama_model * model, const char * key) {
    if (model == nullptr || key == nullptr) {
        return {};
    }
    std::vector<char> buf(1024, '\0');
    int32_t n = llama_model_meta_val_str(model, key, buf.data(), buf.size());
    if (n < 0) {
        return {};
    }
    if (n >= static_cast<int32_t>(buf.size())) {
        buf.assign(static_cast<size_t>(n) + 1, '\0');
        n = llama_model_meta_val_str(model, key, buf.data(), buf.size());
        if (n < 0) {
            return {};
        }
    }
    return std::string(buf.data(), static_cast<size_t>(n));
}

std::string classifyChatTemplate(const std::string & tmpl) {
    if (tmpl.empty()) {
        return "";
    }
    const bool hyUser = tmpl.find("hy_User") != std::string::npos;
    const bool hyAssistant = tmpl.find("hy_Assistant") != std::string::npos;
    if (hyUser && hyAssistant) {
        return "hy-mt2";
    }
    if (hyAssistant) {
        return "hunyuan";
    }
    if (tmpl.find("<|im_start|>") != std::string::npos) {
        return "chatml";
    }
    return "other";
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeVersion(JNIEnv * env, jobject /* thiz */) {
    const std::string value =
            std::string("llama.cpp ") + NP_LLAMA_VERSION + " (" + NP_LLAMA_COMMIT + ")";
    return fromUtf8(env, value);
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeSystemInfo(JNIEnv * env, jobject /* thiz */) {
    ensureBackend();
    const char * info = llama_print_system_info();
    return fromUtf8(env, info != nullptr ? std::string(info) : std::string());
}

JNIEXPORT jlong JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeLoadModel(
        JNIEnv * env, jobject /* thiz */, jstring jpath,
        jint nCtx, jint nThreads, jint nThreadsBatch) {
    const std::string path = toUtf8(env, jpath);
    if (path.empty()) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "model path is empty");
        return 0;
    }
    if (nCtx < 128 || nCtx > 131072) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "invalid context size");
        return 0;
    }
    if (nThreads < 1 || nThreads > 32 || nThreadsBatch < 1 || nThreadsBatch > 32) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "invalid thread count");
        return 0;
    }

    struct stat st {};
    if (stat(path.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) {
        throwLlamaError(env, ERR_MODEL_LOAD_FAILED, "model file not found: " + path);
        return 0;
    }
    if (st.st_size < 1024 * 1024) {
        throwLlamaError(env, ERR_MODEL_LOAD_FAILED, "model file is too small to be a GGUF model");
        return 0;
    }

    ensureBackend();

    try {
        llama_model_params modelParams = llama_model_default_params();
        modelParams.n_gpu_layers = 0; // CPU only: no GPU backend is vendored.
        modelParams.check_tensors = false;

        llama_model * model = llama_model_load_from_file(path.c_str(), modelParams);
        if (model == nullptr) {
            throwLlamaError(env, ERR_MODEL_LOAD_FAILED,
                            "llama_model_load_from_file returned null: unsupported architecture, "
                            "corrupt or truncated GGUF, or not enough memory");
            return 0;
        }

        auto * session = new (std::nothrow) LlamaSession();
        if (session == nullptr) {
            llama_model_free(model);
            throwLlamaError(env, ERR_OUT_OF_MEMORY, "cannot allocate session state");
            return 0;
        }
        session->model = model;

        llama_context_params ctxParams = llama_context_default_params();
        ctxParams.n_ctx = static_cast<uint32_t>(nCtx);
        ctxParams.n_batch = static_cast<uint32_t>(nCtx);
        ctxParams.n_ubatch = 512;
        ctxParams.n_seq_max = 1;
        ctxParams.n_threads = nThreads;
        ctxParams.n_threads_batch = nThreadsBatch;
        ctxParams.offload_kqv = false;
        ctxParams.no_perf = true;
        ctxParams.abort_callback = abortCallback;
        ctxParams.abort_callback_data = session;

        llama_context * ctx = llama_init_from_model(model, ctxParams);
        if (ctx == nullptr) {
            llama_model_free(model);
            delete session;
            throwLlamaError(env, ERR_OUT_OF_MEMORY,
                            "llama_init_from_model returned null (not enough memory for the context)");
            return 0;
        }
        session->ctx = ctx;
        session->vocab = llama_model_get_vocab(model);
        session->nCtx = llama_n_ctx(ctx);
        // Also install the abort callback after init so that an in-flight
        // decode can be cancelled from nativeCancel().
        llama_set_abort_callback(ctx, abortCallback, session);
        LOGI("model loaded: %s (n_ctx=%u, threads=%d/%d)", path.c_str(), session->nCtx, nThreads, nThreadsBatch);
        return reinterpret_cast<jlong>(session);
    } catch (const std::bad_alloc &) {
        throwLlamaError(env, ERR_OUT_OF_MEMORY, "out of memory while loading the model");
        return 0;
    } catch (...) {
        throwLlamaError(env, ERR_INTERNAL, "unexpected native error while loading the model");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeFreeModel(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(session->mutex);
        if (session->ctx != nullptr) {
            llama_free(session->ctx);
            session->ctx = nullptr;
        }
        if (session->model != nullptr) {
            llama_model_free(session->model);
            session->model = nullptr;
        }
        session->vocab = nullptr;
    }
    delete session;
}

JNIEXPORT void JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeCancel(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle, jlong requestId) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr) {
        return;
    }
    if (requestId <= 0) {
        session->cancelRequested.store(true, std::memory_order_release);
        return;
    }
    if (session->activeRequest.load(std::memory_order_acquire) == requestId) {
        session->cancelRequested.store(true, std::memory_order_release);
    }
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeGenerate(
        JNIEnv * env, jobject /* thiz */, jlong handle, jlong requestId,
        jstring jsystem, jstring juser,
        jint maxTokens, jfloat temperature, jint topK, jfloat topP, jint seed) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->model == nullptr) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "model is not loaded");
        return nullptr;
    }
    if (!validSamplingParams(maxTokens, temperature, topK, topP, 1.0f)) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "invalid sampling parameters");
        return nullptr;
    }
    const std::string system = toUtf8(env, jsystem);
    const std::string user = toUtf8(env, juser);
    if (user.empty()) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "user prompt is empty");
        return nullptr;
    }
    // Chat-template path: unchanged behaviour (model template or ChatML fallback,
    // add_special = true, no repetition penalty).
    const std::string prompt = buildPrompt(session, system, user);
    return generateImpl(env, session, requestId, prompt, /* addSpecial = */ true,
                        maxTokens, temperature, topK, topP, seed, 1.0f);
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeGenerateRaw(
        JNIEnv * env, jobject /* thiz */, jlong handle, jlong requestId, jstring jprompt,
        jint maxTokens, jfloat temperature, jint topK, jfloat topP, jint seed,
        jfloat repeatPenalty) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->model == nullptr) {
        throwLlamaError(env, ERR_INVALID_ARGUMENT, "model is not loaded");
        return nullptr;
    }
    // The raw prompt carries the model's special tokens itself (e.g. the Hy-MT2 template
    // starts with <｜hy_begin▁of▁sentence｜>), so add_special = false, parse_special = true.
    // No chat template is applied on this path.
    const std::string prompt = toUtf8(env, jprompt);
    return generateImpl(env, session, requestId, prompt, /* addSpecial = */ false,
                        maxTokens, temperature, topK, topP, seed, repeatPenalty);
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeLastStats(
        JNIEnv * env, jobject /* thiz */, jlong handle) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr) {
        return fromUtf8(env, "");
    }
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!session->lastStats.valid) {
        return fromUtf8(env, "");
    }
    const LlamaSession::LastStats & s = session->lastStats;
    char buf[256] = {0};
    snprintf(buf, sizeof(buf), "%d\t%d\t%lld\t%lld\t%lld\t%lld\t%.2f\t%d",
             s.promptTokens, s.generatedTokens,
             static_cast<long long>(s.prefillMs), static_cast<long long>(s.ttftMs),
             static_cast<long long>(s.decodeMs), static_cast<long long>(s.totalMs),
             s.tokensPerSecond, s.limitReached ? 1 : 0);
    return fromUtf8(env, buf);
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeModelMeta(
        JNIEnv * env, jobject /* thiz */, jlong handle) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr || session->model == nullptr) {
        return fromUtf8(env, "");
    }
    std::lock_guard<std::mutex> lock(session->mutex);
    llama_model * model = session->model;
    if (model == nullptr) {
        return fromUtf8(env, "");
    }
    const std::string arch = sanitizeField(readMetaString(model, "general.architecture"));
    const std::string name = sanitizeField(readMetaString(model, "general.name"));
    const std::string fileType = readMetaString(model, "general.file_type");
    const std::string sizeLabel = sanitizeField(readMetaString(model, "general.size_label"));
    const std::string tmplRaw = readMetaString(model, "tokenizer.chat_template");
    const std::string tmplKind = classifyChatTemplate(tmplRaw);
    const std::string temp = readMetaString(model, "general.sampling.temp");
    const std::string topKStr = readMetaString(model, "general.sampling.top_k");
    const std::string topPStr = readMetaString(model, "general.sampling.top_p");
    std::string bosStr = readMetaString(model, "tokenizer.ggml.bos_token_id");
    if (bosStr.empty()) {
        bosStr = std::to_string(llama_vocab_bos(session->vocab));
    }
    std::string eosStr = readMetaString(model, "tokenizer.ggml.eos_token_id");
    if (eosStr.empty()) {
        eosStr = std::to_string(llama_vocab_eos(session->vocab));
    }
    const std::string nCtxTrain = std::to_string(llama_model_n_ctx_train(model));
    const std::string tokenizerPre = sanitizeField(readMetaString(model, "tokenizer.ggml.pre"));
    const std::string addBos = readMetaString(model, "tokenizer.ggml.add_bos_token");
    // 14 tab-separated fields; see OnDeviceModelMetadata.parse in Kotlin.
    const std::string out =
            arch + "\t" + name + "\t" + fileType + "\t" + sizeLabel + "\t" + tmplKind + "\t" +
            std::to_string(tmplRaw.size()) + "\t" + temp + "\t" + topKStr + "\t" + topPStr + "\t" +
            bosStr + "\t" + eosStr + "\t" + nCtxTrain + "\t" + tokenizerPre + "\t" + addBos;
    return fromUtf8(env, out);
}

JNIEXPORT jstring JNICALL
Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_nativeModelInfo(
        JNIEnv * env, jobject /* thiz */, jlong handle) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr || session->model == nullptr) {
        return fromUtf8(env, "");
    }
    std::lock_guard<std::mutex> lock(session->mutex);
    if (session->model == nullptr) {
        return fromUtf8(env, "");
    }
    char description[512] = {0};
    char name[256] = {0};
    llama_model_desc(session->model, description, sizeof(description));
    llama_model_meta_val_str(session->model, "general.name", name, sizeof(name));
    const uint64_t nParams = llama_model_n_params(session->model);
    const uint64_t sizeBytes = llama_model_size(session->model);
    const int32_t nCtxTrain = llama_model_n_ctx_train(session->model);
    // Tab-separated: description, parameter count, model size (bytes),
    // training context length, general.name.
    const std::string info = std::string(description) + "\t" + std::to_string(nParams) + "\t" +
                             std::to_string(sizeBytes) + "\t" + std::to_string(nCtxTrain) + "\t" +
                             std::string(name);
    return fromUtf8(env, info);
}

} // extern "C"
