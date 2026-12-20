/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.model

/** What a recommended model is best at. Drives the badge shown on its settings card. */
enum class ModelTag {
    /** Translation-specialised model (dedicated translation prompt / template). */
    DEDICATED_TRANSLATION,

    /** General instruction-following model used through the contextual JSON protocol. */
    GENERAL_PURPOSE
}

/**
 * One verified, downloadable GGUF model in the built-in catalog.
 *
 * Every number and URL here comes from a verified source, not from a guess:
 * - Hy-MT2: `D:\NEWPIPE\.tmp\stage2-audit-B.md` §1.3 (HF LFS oid == ModelScope file API,
 *   Apache-2.0 LICENSE.txt; ModelScope HEAD verified; HF HEAD verified in the same session).
 * - Qwen2.5: official `Qwen/Qwen2.5-*-Instruct-GGUF` repos; file names and byte sizes come from
 *   the cached HF tree JSON; the 0.5B SHA-256 was recomputed from the local
 *   `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` (491,400,032 B) and matches the audit report.
 *
 * [minAvailableMemoryBytes] uses the same OOM pre-check formula as the on-device engine
 * (`modelBytes + max(256 MiB, modelBytes / 3)`), so the guidance on the card matches the
 * loader's actual requirement. [recommendedDeviceRamGb] is a phone-RAM guidance derived from
 * audit B's RSS observations (1.8B: ~2.0–2.5 GB RSS, fine on 8 GB, risky on 4 GB).
 *
 * The catalog is Android-free so it can be unit-tested on the JVM (see
 * `RecommendedModelCatalogTest`).
 */
data class RecommendedModel(
    /** Stable slug; also the local file name stem (`<id>.gguf`) and download resume key. */
    val id: String,
    val displayName: String,
    /** Upstream model version, e.g. `Hy-MT2-1.8B`. */
    val version: String,
    /** Quantisation label, e.g. `Q4_K_M`. */
    val quantization: String,
    val sizeBytes: Long,
    /** Lower-case hex SHA-256 of the exact GGUF file. */
    val sha256: String,
    /** Download sources in preference order (primary first, mirrors afterwards). All HTTPS. */
    val urls: List<String>,
    /** Human model card / repository page (not a raw file URL). */
    val sourceUrl: String,
    val licenseId: String,
    val licenseUrl: String,
    val tag: ModelTag,
    /** Number of supported languages when verified; `null` means "multilingual, count not stated". */
    val languageCount: Int?,
    /** Free (available) RAM the loader needs before it will attempt to load this model. */
    val minAvailableMemoryBytes: Long,
    /** Suggested phone RAM tier in GB (guidance only, derived from audit RSS observations). */
    val recommendedDeviceRamGb: Int,
    /** Suggested on-device context size; the user can still edit the existing context field. */
    val recommendedContextSize: Int
) {
    /** Local file name inside `filesDir/gguf-models/`. */
    val fileName: String get() = "$id.gguf"

    val primaryUrl: String get() = urls.first()

    companion object {
        private val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{1,63}")
        private val SHA_PATTERN = Regex("[0-9a-f]{64}")
        const val MAX_MODEL_BYTES = 16L * 1024L * 1024L * 1024L
        const val MIN_MODEL_BYTES = 1024L * 1024L

        /**
         * Same formula as the on-device engine's pre-load OOM check:
         * `model size + max(256 MiB, model size / 3)`.
         */
        fun minAvailableMemoryBytesFor(sizeBytes: Long): Long = sizeBytes + maxOf(256L * 1024L * 1024L, sizeBytes / 3L)

        /** Returns human-readable problems with one catalog entry; empty when it is valid. */
        fun validate(model: RecommendedModel): List<String> {
            val problems = ArrayList<String>()
            if (!ID_PATTERN.matches(model.id)) problems += "invalid id '${model.id}'"
            if (model.displayName.isBlank()) problems += "blank displayName (${model.id})"
            if (model.version.isBlank()) problems += "blank version (${model.id})"
            if (model.quantization.isBlank()) problems += "blank quantization (${model.id})"
            if (model.sizeBytes < MIN_MODEL_BYTES || model.sizeBytes > MAX_MODEL_BYTES) {
                problems += "size out of range (${model.id}: ${model.sizeBytes})"
            }
            if (!SHA_PATTERN.matches(model.sha256)) {
                problems += "sha256 is not 64 lower-case hex (${model.id})"
            }
            if (model.urls.isEmpty()) problems += "no download urls (${model.id})"
            model.urls.forEach { url ->
                if (!url.startsWith("https://")) problems += "non-https url (${model.id}): $url"
            }
            if (!model.sourceUrl.startsWith("https://")) {
                problems += "non-https sourceUrl (${model.id})"
            }
            if (!model.licenseUrl.startsWith("https://")) {
                problems += "non-https licenseUrl (${model.id})"
            }
            if (model.licenseId.isBlank()) problems += "blank licenseId (${model.id})"
            if (model.minAvailableMemoryBytes < model.sizeBytes + 256L * 1024L * 1024L) {
                problems += "memory guidance below model size + 256 MiB (${model.id})"
            }
            if (model.recommendedDeviceRamGb !in 2..32) {
                problems += "implausible recommendedDeviceRamGb (${model.id})"
            }
            if (model.recommendedContextSize !in 512..8192) {
                problems += "recommendedContextSize out of range (${model.id})"
            }
            if (model.languageCount != null && model.languageCount <= 0) {
                problems += "non-positive languageCount (${model.id})"
            }
            return problems
        }
    }
}

/**
 * Built-in catalog of verified downloadable models.
 *
 * Only models whose upstream repository, licence, exact file size and SHA-256 have been verified
 * belong here. Do not add unverified entries: a wrong hash would make downloads fail after a
 * multi-gigabyte transfer. Users can still import any GGUF model manually via SAF.
 */
object RecommendedModels {
    const val HY_MT2_ID = "hy-mt2-1.8b-q4_k_m"
    const val QWEN_05B_ID = "qwen2.5-0.5b-instruct-q4_k_m"
    const val QWEN_15B_ID = "qwen2.5-1.5b-instruct-q4_k_m"

    private const val APACHE_LICENSE_URL = "https://www.apache.org/licenses/LICENSE-2.0"

    /** Hy-MT2-1.8B Q4_K_M — translation-specialised primary recommendation. */
    @JvmField
    val HY_MT2: RecommendedModel = RecommendedModel(
        id = HY_MT2_ID,
        displayName = "Hy-MT2 1.8B",
        version = "Hy-MT2-1.8B",
        quantization = "Q4_K_M",
        sizeBytes = 1_133_080_448L,
        sha256 = "dc5f44fcf1fa496ee7ad725982c0c8c553a4de00259b53af84c4b89fb0c06699",
        urls = listOf(
            // ModelScope is the fast mirror measured during the audit (primary).
            "https://modelscope.cn/models/Tencent-Hunyuan/Hy-MT2-1.8B-GGUF/resolve/master/" +
                "Hy-MT2-1.8B-Q4_K_M.gguf",
            "https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF/resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf",
            "https://hf-mirror.com/tencent/Hy-MT2-1.8B-GGUF/resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf"
        ),
        sourceUrl = "https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF",
        licenseId = "Apache-2.0",
        licenseUrl = APACHE_LICENSE_URL,
        tag = ModelTag.DEDICATED_TRANSLATION,
        languageCount = 33,
        minAvailableMemoryBytes = RecommendedModel.minAvailableMemoryBytesFor(1_133_080_448L),
        recommendedDeviceRamGb = 8,
        recommendedContextSize = 2048
    )

    /** Qwen2.5-0.5B-Instruct Q4_K_M — light, general-purpose fallback (already tested on device). */
    @JvmField
    val QWEN_05B: RecommendedModel = RecommendedModel(
        id = QWEN_05B_ID,
        displayName = "Qwen2.5 0.5B Instruct",
        version = "Qwen2.5-0.5B-Instruct",
        quantization = "Q4_K_M",
        sizeBytes = 491_400_032L,
        sha256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
        urls = listOf(
            "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/" +
                "qwen2.5-0.5b-instruct-q4_k_m.gguf"
        ),
        sourceUrl = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF",
        licenseId = "Apache-2.0",
        licenseUrl = APACHE_LICENSE_URL,
        tag = ModelTag.GENERAL_PURPOSE,
        languageCount = null,
        minAvailableMemoryBytes = RecommendedModel.minAvailableMemoryBytesFor(491_400_032L),
        recommendedDeviceRamGb = 4,
        recommendedContextSize = 2048
    )

    /** Qwen2.5-1.5B-Instruct Q4_K_M — optional quality step over the 0.5B model. */
    @JvmField
    val QWEN_15B: RecommendedModel = RecommendedModel(
        id = QWEN_15B_ID,
        displayName = "Qwen2.5 1.5B Instruct",
        version = "Qwen2.5-1.5B-Instruct",
        quantization = "Q4_K_M",
        sizeBytes = 1_117_320_736L,
        sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
        urls = listOf(
            "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/" +
                "qwen2.5-1.5b-instruct-q4_k_m.gguf"
        ),
        sourceUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF",
        licenseId = "Apache-2.0",
        licenseUrl = APACHE_LICENSE_URL,
        tag = ModelTag.GENERAL_PURPOSE,
        languageCount = null,
        minAvailableMemoryBytes = RecommendedModel.minAvailableMemoryBytesFor(1_117_320_736L),
        recommendedDeviceRamGb = 8,
        recommendedContextSize = 2048
    )

    /** Catalog order: primary translation model first, then lightweight general fallbacks. */
    @JvmField
    val ALL: List<RecommendedModel> = listOf(HY_MT2, QWEN_05B, QWEN_15B)

    @JvmStatic
    fun findById(id: String?): RecommendedModel? = ALL.firstOrNull { it.id == id }

    @JvmStatic
    fun findByFileName(fileName: String?): RecommendedModel? = ALL.firstOrNull { it.fileName == fileName }

    /** Validates the entire catalog + cross-entry constraints; empty means all good. */
    @JvmStatic
    fun validationErrors(models: List<RecommendedModel> = ALL): List<String> {
        val problems = ArrayList<String>()
        models.forEach { problems += RecommendedModel.validate(it) }
        val duplicateIds = models.groupBy { it.id }.filterValues { it.size > 1 }.keys
        if (duplicateIds.isNotEmpty()) problems += "duplicate ids: $duplicateIds"
        val duplicateFileNames = models.groupBy { it.fileName }.filterValues { it.size > 1 }.keys
        if (duplicateFileNames.isNotEmpty()) problems += "duplicate file names: $duplicateFileNames"
        return problems
    }
}
