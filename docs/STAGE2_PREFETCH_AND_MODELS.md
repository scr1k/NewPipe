# 阶段二：预翻译调度、上下文感知与端侧模型适配

状态：实现与 JVM / 模拟器验证记录（2026-12-20）。基线：Android 15+（minSdk 35 / targetSdk 35），arm64 正式 + x86_64 debug，View/XML + Kotlin 优先，复用 llama.cpp（vendored v1.2.0）。本文件记录阶段二新增架构、真实缓存键、模型适配、测试证据与**未验证边界**。

> 给接手者/Codex：**已完成 / 未完成 / 下一步 / 构建环境陷阱**的清单在
> [STAGE2_HANDOFF_FOR_CODEX.md](STAGE2_HANDOFF_FOR_CODEX.md)（仓库根 `AGENTS.md` 也会引导到这里）。

> 所有性能数字均来自 x86_64 API 35 模拟器（无 AVX 的软件模拟 CPU）上的实际运行；**没有任何真机 ARM64 性能数据**，不得把本文件数字当作手机性能。

## 1. 为什么不再让 `onCues` 触发翻译

阶段一的缺陷是：`SubtitleTranslationOverlay.onCues` 在每次字幕出现时调用 `renderCurrent`，先 `translationJob?.cancel()` 再只翻译当前 cue。模型慢于字幕节奏（端侧实测为分钟级）时，连续 cue 会反复杀掉在飞推理；缓存只有 512 条进程内 LRU，键不含视频、轨道、时间轴、上下文和模型真实指纹；端侧还直接复用云端 JSON prompt。

阶段二把**推理和字幕显示彻底解耦**：

- 调度器归 `Player` 所有（`Player.subtitlePrefetchController`），而不是归 `VideoPlayerUi`/Overlay。切换 main/popup/audio UI 会销毁并重建 Overlay，但 Player 活着的期间会话、在飞任务和缓冲不丢。
- Overlay 只做渲染 + 实时降级队列。Prefetch 模式下 `onCues` 只更新最近 cue 文本并读取 `controller.displayAt(positionMs)`，**从不触发或取消推理**。
- 只有硬变化（视频、字幕轨道、目标语言、provider/模型、端侧模型文件、术语表、预取策略开关）才会重启会话并取消旧任务；seek 只影响下一次选批；暂停不会取消。
- 完成结果写入独立 Room 缓存；重看同一视频/轨道/模型/上下文时直接命中。

## 2. 数据流

```
StreamInfo.getSubtitles() ──(VideoPlaybackResolver)──▶ MediaItem.SubtitleConfiguration
                                                 .setId("np-subtitle-<index>")
       │ (Player.currentStreamInfo)
       ▼
SubtitlePrefetchController（owned by Player）
  poller(main, 250ms): selected text track / position / speed / preferences
       │  hard-key 变化 → 取消旧 worker（协程取消 → OkHttp call.cancel / native abort）
       ▼
  worker(Dispatchers.Default)
    ├─ PrefetchModelIdentityResolver: 模型 id / version / SHA-256（端侧 GGUF 全文件）
    ├─ SubtitleTimelineLoader: 持久化时间轴命中，否则 OkHttp 拉取 + 纯 Kotlin 解析
    ├─ Room cache: loadEntries(scopeKey) → 过滤为当前 cue 的 cacheKey
    ├─ SubtitlePrefetchPlanner: 目标缓冲、锚点、连续批次、上下文窗口
    ├─ SubtitleTranslationService.translateContextual(...)
    │     ├─ HTTP providers: OpenAI-compatible JSON (v2 上下文协议)
    │     └─ On-device: OnDeviceTranslationClient → profile/adapter → JNI/llama.cpp
    └─ 写回 CachedTranslation / 更新 StateFlow<SubtitlePrefetchUiState> + DisplayState
       ▼
SubtitleTranslationOverlay: collect(uiState) + 500ms 状态刷新 + onCues
   ├─ prefetch 模式: 按 exoPlayer.currentPosition 查时间轴 cue 与译文；未命中只显示原文
   ├─ FALLBACK 模式: 单 worker FIFO 实时队列（不因新 cue 取消在飞请求）
   └─ 失败/未配置: 恢复原生 ExoPlayer SubtitleView；原文永不丢
```

## 3. 时间轴（完整字幕、与 URL 解耦）

新增 `subtitle/timeline/`（纯 Kotlin，可 JVM 单测）：

| 文件 | 职责 |
|---|---|
| `SubtitleCue.kt` | `SubtitleCue(index,startMs,endMs,text)`、`durationMs`、`normalizeSubtitleText`、`SubtitleParseException` |
| `SubtitleTimelineParser.kt` | SRT / WebVTT / TTML（YouTube `<transcript><text start dur>` 与标准 `<tt><p begin end|dur>`）；实体解码、标签清理、多行保留；排序后重编号 `0..n-1`；空文本/`end<=start` 丢弃 |
| `SubtitleTrackDescriptor.kt` | 原 `StreamInfo.getSubtitles()` 序号 → 稳定 `trackId="np-subtitle-<index>"`、`videoKey`、`trackKey`；**不保存签名 URL** |
| `SubtitleTimelineLoader.kt` | OkHttp async（可取消）、16 MiB 上限、HTML/oversize/empty/HTTP/格式错误分类；UTF-8/UTF-16 BOM；gzip 透明解压 |

`VideoPlaybackResolver` 为每条文本字幕 `SubtitleConfiguration.setId(descriptor.trackId)`；`SubtitlePrefetchController.resolveTrackIndex` 优先用 `Format.id`，旧路径回退到 language + mime + roleFlags 匹配。这样同语言多格式/自动字幕可由原 index 精确回到 `SubtitlesStream`。

缓存键公式由 `SubtitleTrackDescriptor` 与 `SubtitleCacheKeys` 共用同一测试向量（`serviceId=7, videoId=abc123, en-US, manual, vtt, index=2`）：

- `videoKey = SHA-256("newpipe-subtitle-video-v1\0<serviceId>\0<videoId 或去 query/fragment 的 URL>")`
- `trackKey = SHA-256("newpipe-subtitle-track-v1\0<videoKey>\0<lang lowercase/_→->\0<auto>\0<formatSuffix>\0<mime>\0<index>")`

解析后的时间轴（`cuesJson`，不透明字符串）与 `videoKey/trackKey` 一起持久化在 `subtitle_timeline_cache`。重启/URL 过期后仍能把缓存的译文按时间轴映射回正确 cue；URL 从不写库。若时间轴缓存损坏/为空则重新拉取；若拉取失败，按设置回退实时或显示错误（原文保留）。

## 4. 预翻译调度与缓冲

`subtitle/prefetch/SubtitlePrefetchPlanner.kt` 是纯函数规划器（11 个 JVM 测试）：

- **固定缓冲**：30 / 60 / 120 秒媒体时长；倍速下按 `max(1, speed)` 放大媒体窗口（上限 120 秒），使高倍速也覆盖相近的实际提前量。
- **AUTO 自适应**：无样本时 60 秒（1x）；之后按实测吞吐 `mediaMs / wallMs` 的 EMA 调整：`30s × speed / clamp(rate, ≥0.25)`，夹在 30–120 秒。实测快（假服务器 ~0.35s/批）时稳定在 **29–33s 缓冲**；慢推理会向 120s 扩张。
- **选批**：从当前播放位置（或紧随其后的待译 cue）开始，取窗口内**连续**待译 cue；遇到已译/在飞/失败 cue 结束当前批；批大小：HTTP 4、端侧 JSON 2、专用 MT 1；另受 600 字符上限约束。
- **上下文窗口**：批次前 2 个 / 后 2 个 cue；单 cue 缓存键使用固定前后各 2 个 cue 的上下文哈希（不因批次边界变化）。
- **连续缓冲**：从当前位置起连续已译的字幕时长；缺口或未译 cue 即停止计数（`bufferedAheadMs`）。
- **seek**：不做队列堆积；下一轮 `selectBatch` 用最新 `positionMs` 重新选择锚点；在飞请求继续完成并写入缓存（不无条件取消）。
- **暂停**：`prefetchContinueWhenPaused=true`（默认）时继续填到目标缓冲；`false` 时暂停派发。音频后台（`player.isAudioOnly`）暂停派发。
- **硬变化重启**：`hardKey` 包含 videoKey/trackKey/trackIndex/supported/live、retry 计数、provider、target、base URL、model、端侧 context/threads、glossary、模型文件快速指纹（path/size/mtime）、prefetch 开关与回退开关。`retryCurrent()` 递增 retry 计数，触发重启。
- **去重/不堆积**：单 worker + 动态选批，没有持久 pending 队列；同一 cue 不会因重复 tick 被重复提交（已译/在飞集合 + 连续批次）；未完成批下一次重新计算。
- **失败**：每批至多 2 轮（只重试 missing ids；全失败才算失败）；连续 4 个失败批进入 ERROR，用户点字幕卡重试触发硬重启；已成功部分立即落缓存。
- **模型加载/时间轴加载状态**：`LOADING_MODEL` / `LOADING_TIMELINE` / `PREFETCHING` / `BUFFERED` / `FALLBACK` / `ERROR`，由 `SubtitlePrefetchUiState` 推给 Overlay。

**状态机说明**：`FALLBACK` 由直播（`StreamType.LIVE_STREAM`/`AUDIO_LIVE_STREAM`）、当前字幕格式不支持、内容 URL 为空、时间轴加载失败（且 `prefetchFallbackRealtime=true`）或用户关闭预取触发；`FALLBACK` 下 Overlay 用独立实时队列：单 worker FIFO，最多 3 个待办；新 cue 只入队，**不取消在飞请求**；结果仅按完整归一化原文匹配当前 cue 显示，绝不显示上一句译文。已完成的实时译文保留在最多 64 条内存映射中（仅会话内；不写 Room）。

## 5. 上下文感知 v2 协议

`SubtitleTranslationProtocol`（`CONTEXT_PROMPT_VERSION = "ctx-v1"`）与 `SubtitleTranslationRequest`：

- **目标与上下文物理分离**：system 规则明确“context 只用于理解；只翻译 target cues；保留 id；不合并/拆分 target cue；不得输出 context”；user prompt 分别给出 `Video title`（JSON 字符串）、`User glossary`（JSON 数组）、`Context before`（JSON 字符串数组）、`Target cues`（`[{"id":..,"text":".."}]`）、`Context after`。标题/上下文字幕/术语均声明为 untrusted data。
- **ID 精确映射**：target id 直接使用时间轴 cue index（非 0 开始也可以）；严格解析支持任意 expected ids；`parseTranslationsPartial` 宽松解析：丢弃畸形项、重复项、意外 id，缺失 id 返回给调用方；调用方只重试 missing cue，不整批重跑。
- **术语表**：设置页多行 `source = target`（也接受 `=>` / `→`；`#` 注释；最多 100 条、单侧 200 字符、总 8000 字符）；进入 prompt 与 contextHash。
- **缓存键包含上下文**：每 cue `contextHash = SHA-256(ctx-v1, prev2 原文哈希, next2 原文哈希, 标题哈希, glossaryVersion)`；`contextVersion="ctx-v1"`、`promptVersion="ctx-v1"`、`strategyVersion="chat-json-v1"` 或 `"dedicated-mt-v1"` 都进 scope key。
- **输入安全**：所有 caption/title/glossary 文本都作为 JSON 字符串嵌入；不会当指令执行；不持久化 prompt 原文或 API Key。
- **端侧专用模型**：Hy-MT2 不走该 JSON 协议，见 §6。

## 6. 端侧模型适配：Hy-MT2 与 JNI 增量

复用 vendored llama.cpp v1.2.0，**不改 vendored 源码**；只扩展 `app/src/main/cpp/llama_jni.cpp` 与 JNI 桥：

- 旧 7 个导出保持兼容；新增 `nativeGenerateRaw`（原样 prompt，`add_special=false, parse_special=true`，repeat penalty）、`nativeLastStats`、`nativeModelMeta`。
- `nativeGenerate` 与 raw 共用内部实现；`nativeGenerate` 仍走 chat template、`add_special=true`、无 penalty，旧测试/调用不变。
- 统计（成功生成后）：promptTokens、generatedTokens、prefillMs、ttftMs、decodeMs、totalMs、tokensPerSecond、limitReached；日志带 `prompt=... tok, prefill=..., ttft=..., decode=... (tok/s)`。
- 元数据（14 字段）：architecture、generalName、fileType、sizeLabel、chatTemplateKind/chars、sampling temp/topK/topP、bos/eos、nCtxTrain、tokenizerPre、addBos。
- **Hy-MT2 profile**（`OnDeviceModelProfile.HY_MT2_PLAIN`）：由 architecture `hunyuan-dense` / `hy_User` template / 文件名 `hy-mt|hy_mt|hymt|hunyuan` 识别；使用 raw prompt 官方模板（手写 BOS，无 system，无 JSON）：
  - `<｜hy_begin▁of▁sentence｜><｜hy_User｜>{instruction}\n\n{source}<｜hy_Assistant｜>`
  - 目标语言使用 HuggingFace 全名（zh-CN → Chinese）；有 title/context/glossary 时使用 Structured Data 2 背景信息模板（背景 ≤1800 字符，glossary ≤12 条）。
  - 采样 temp 0.7 / topP 0.6 / topK 20 / repetition_penalty 1.05；输出上限 `chars*2.2+16`，24–512；结果经 `cleanPlainTranslation` 去特殊 token、代码围栏、`Translation:` 前缀。
  - 逐条 cue 串行生成、最多 2 次尝试，只重试 missing；返回 plain 文本按 target id 回填。
- **Qwen/GENERIC profile**：沿用共享上下文 JSON prompt（`SubtitleTranslationProtocol.buildContextPrompt`），≤2 cue/批，temp 0.2/topK 40/topP 0.9，max tokens 自适应 `chars*2+96+32*n`，96–768；partial 解析 + 只重试 missing；最多 2 轮。
- **缓存 strategy 一致性**：`SubtitlePrefetchController.resolveStrategy` 用 `OnDeviceModelProfile.detectFromFileName`，Hy-MT2 → `dedicated-mt-v1`，否则 `chat-json-v1`。若 Hy-MT2 被改名成完全无法从文件名识别的名字，加载前 cache strategy 可能记成 chat-json（与加载后实际 adapter 不一致）——这是已知边界，建议保留模型名。
- 不支持的/失败：MODEL_MISSING/MODEL_INVALID/MODEL_LOAD_FAILED/OUT_OF_MEMORY/DEVICE_UNSUPPORTED 等致命错误直接抛出；INVALID_RESPONSE/CONTEXT_OVERFLOW/INFERENCE_FAILED 作为 cue 级失败。取消传播到 native abort。

未实现（如实）：KV prefix 复用（每次生成 `llama_memory_clear`）；streaming/token callback；stop 字符串（仅 EOG）；grammar；精确 prompt token 计数（max tokens 用字符启发式）；qwen3 no-think 特殊处理。

## 7. 持久化缓存（独立 Room DB）

- 新 `subtitle/cache/`，独立数据库 **`subtitle_cache.db`**（Room 3 + BundledSQLiteDriver，v1，`fallbackToDestructiveMigration(true)`，`exportSchema=false`），**不碰主库 `newpipe.db`、不进入用户备份**。
- 三张表：
  - `subtitle_cache_scope`：scopeKey PK、videoKey、serviceId、videoId、videoUrl、videoTitle、trackKey、trackLanguage、autoGenerated、format、targetLanguage、provider、modelId、modelVersion、modelFingerprint、promptVersion、strategyVersion、contextVersion、createdAt、lastAccessedAt。
  - `subtitle_cache_entry`：cacheKey PK、scopeKey FK、cueIndex、startMs、endMs、originalText、originalHash、contextHash、cueGroupHash、translatedText、textBytes、createdAt、lastAccessedAt。
  - `subtitle_timeline_cache`：timelineKey PK、videoKey、trackKey、format、languageTag、autoGenerated、videoTitle、cuesJson、contentHash、fetchedAt、lastAccessedAt。
- **cacheKey 完整字段**：`SHA-256(entry-v1, scopeKey, cueIndex, startMs, endMs, originalHash, contextHash, cueGroupHash)`；`scopeKey = SHA-256(scope-v1, serviceId, videoId, trackKey, trackLanguage, targetLanguage, provider, modelId, modelVersion, modelFingerprint, promptVersion, strategyVersion, contextVersion)`。视频切换、轨道切换、语言、模型文件替换（SHA-256 指纹变化）、prompt/strategy/context 变更都不会错命中。
- 端侧 `modelFingerprint`：GGUF **全文件 SHA-256**（进程内按 path/size/mtime 缓存），不是只靠路径。远端 provider 使用 endpoint+model 的稳定指纹。
- **策略**：TTL 30 天；文本预算 48 MiB（原文+译文 UTF-8 字节）；按 scope LRU 整 scope 淘汰；保护当前 scope；批 400 行；`trim()` 同时清过期时间轴。
- API：`loadEntries(scopeKey)`、`getEntry`、`upsertScope`、`putEntries`（单/双参重载）、`deleteEntriesForScope`、`deleteVideo`、`clearAll`、`trim(nowMs, protectScopeKey)`、`stats()`、`saveTimeline`、`loadTimeline`、`deleteTimeline`、`clearTimelines`、`get(context)`。
- 设置页“Clear translation cache”在 IO 上同时清 Room 三表 + 旧内存 LRU（`SubtitleTranslationService.clearCache()`，仅兼容旧 API/连接测试）；缓存统计实时显示 entries/scopes/字节/timelines。
- 旧的“每 cue 直接 `SubtitleTranslationService.translate`”路径仍保留为兼容 API（旧测试/连接测试/非预取调用），它仍带 512 条进程内 LRU；**玩家调度/预取/实时回退均不依赖该旧缓存**，实际使用的是本节的 scope-keyed Room 缓存与 `translateContextual`。已知边界：旧方法被直接调用时仍没有 video/track 维度（仅兼容用途）。

## 8. 模型管理与字幕外观

- `subtitle/model/RecommendedModel.kt`：已核验的推荐目录（仅真实 URL / 字节数 / SHA-256 / 许可证）：
  | 模型 | 大小 | SHA-256 前 8 位 | 许可 | 类型 |
  |---|---|---|---|---|
  | Hy-MT2-1.8B Q4_K_M | 1,133,080,448 | `dc5f44fc` | Apache-2.0 | 专用翻译（33 语言） |
  | Qwen2.5-0.5B-Instruct Q4_K_M | 491,400,032 | `74a4da8c` | Apache-2.0 | 通用/轻量 |
  | Qwen2.5-1.5B-Instruct Q4_K_M | 1,117,320,736 | `6a1a2eb6` | Apache-2.0 | 通用 |
  每个条目含 ModelScope/HF 镜像 URL、推荐上下文 2048、内存下限 `size + max(256MiB, size/3)`、推荐手机内存档。
- `subtitle/model/ModelDownloadPlanner.kt`（20 个 JVM 测试）：Content-Range 解析、206/200/416 续传决策、存储预留（+64 MiB）、流式 SHA-256、`verifyDownloadedFile`（大小→SHA-256→GGUF header）、原子 finalize、文件名安全、失败分类。
- `subtitle/model/ModelDownloadManager.kt`：OkHttp 单例、独立 IO scope（Activity 重建不中断）、`.part` 在 `filesDir/gguf-models/<id>.gguf.part`、Range 续传、进度节流 StateFlow、镜像 fallback、取消、下载后校验 SHA-256+GGUF 头再原子改名；**无 WorkManager/前台服务**：进程存活期间下载，进程被杀后 `.part` 保留、下次点击自动续传（UI 有提示）。
- 设置页（`SubtitleTranslationSettingsActivity` + XML + en/zh 字符串）：On-device GGUF 卡内新增可用内存/存储、Recommended models（3 卡：大小/许可/语言/内存建议/来源链接/进度/Download/Resume/Cancel/Retry/Use）、Installed models（Use/Selected/Delete）、资源与续传提示；保留原有 DeepSeek/Local/OnDevice/SAF import/delete/context/threads/test/save。
- 预取与质量卡：预取开关、缓冲 30/60/120/Auto、暂停继续、实时回退、术语表多行输入。
- 外观：`showOriginal`（双语/仅译文）；新增 `captionFontScale`（100/120/140% 循环）、`captionBottomOffsetDp`（0/24/48dp 循环，额外上移以避开底部控制条/导航栏）、`captionOpacity`（100/85/70% 循环）。Overlay 捕获原始 px 与底部 margin，动态应用；原生 `SubtitleView` 不受影响；AI 关闭/无效时恢复原生字幕。
- 实时切换引擎：修改设置并保存（或点击 AI chip 关/开）会通过 SharedPreferences 监听即时刷新；翻译相关的 provider/model/target/glossary 变更触发硬会话重启，外观变更只重绘。

## 9. 测试与验证记录

### 9.1 JVM 单测（全部通过，155/155）

`.\gradlew.bat --offline --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"` → **BUILD SUCCESSFUL**。

| 套件 | 数量 |
|---|---:|
| `SubtitleTranslationProtocolTest` | 9 |
| `SubtitleTranslationConfigTest` | 5 |
| `SubtitleTranslationServiceTest` | 8 |
| `SubtitleTranslationContextTest`（新：上下文 prompt、术语、任意 id、partial 解析） | 7 |
| `SubtitlePrefetchPlannerTest`（新：缓冲/自适应/锚点/连续性/上下文/吞吐） | 11 |
| `OnDeviceSupportTest` | 9 |
| `OnDeviceAdaptationTest`（新：Hy-MT2 raw prompt/清理/profile/metadata/metrics/JSON 批次/token 上限） | 12 |
| `SubtitleTimelineParserTest` / `SubtitleTrackDescriptorTest` / `SubtitleTimelineLoaderTest`（新） | 12 + 11 + 11 = 34 |
| `SubtitleCacheKeysTest` / `SubtitleCacheModelsTest` / `SubtitleCachePolicyTest`（新） | 14 + 7 + 12 = 33 |
| `ModelDownloadPlannerTest` / `RecommendedModelCatalogTest`（新） | 20 + 7 = 27 |
| **合计** | **155** |

编译：`compileDebugKotlin`、`compileDebugJavaWithJavac`、KSP（Room 生成 `SubtitleCacheDatabase_Impl` / `SubtitleTranslationDao_Impl`）、ktlint/checkstyle、`assembleDebug`（arm64 + x86_64）均通过。native 构建只有原有两条 unused constexpr 警告。

构建产物（本机产物已复制到 `D:\NEWPIPE\dist\`，APK 不入仓库）：

- `NewPipe-Android15-AGSL-OnDevice-stage2-debug.apk`：**103,335,627 B**（arm64-v8a + x86_64；含 `libllama_jni.so`、`libsqliteJni.so`）。
- `NewPipe-Android15-AGSL-OnDevice-stage2-continuous-arm64.apk`：**26,709,377 B**（continuous / R8，仅 arm64-v8a；相对阶段一 26,404,477 B **+304,900 B ≈ +1.15%**）。
- `zipalign -c -P 16 -v 4` 两份 APK 均 `Verification successful`；`runCheckstyle`、`checkDependenciesOrder`、`runKtlint` 均通过。
- 依赖：**未新增 Gradle 依赖**（复用已有 room3/KSP/BundledSQLiteDriver、OkHttp、kotlinx-serialization、AndroidX；没有引入 WorkManager/新模型运行时）。
- Git diff（本次独立提交）：**61 files changed, 11770 insertions(+), 412 deletions(-)**（含 7 张压缩后的 QA 截图；不含模型权重/密钥/构建产物）。

### 9.2 模拟器端到端（x86_64 API 35，真实 PeerTube 字幕）

环境：`emulator-5554`，Android 15（API 35）x86_64，AVD `newpipe_glass`，4 GB RAM（`-memory 4096`），无硬件加速/无 AVX；应用 `org.schabi.newpipe.debug.featliquidglassaisubtitles`（`app-debug.apk`，103,335,627 B）。

**真实字幕来源**：YouTube 在本机出口 IP 返回 “YouTube refused to provide data, asking for a login to confirm the requester is not a bot”；因此改用真实 PeerTube 视频（tilvids.com，`Firefox Is Finally Innovating Again... And Vivaldi Is Fighting Back Against Ads`，`49127043-c243-4972-a3ab-61d45226a5db`，1139s，**真实英文 VTT 字幕**，`SubtitleStream` 经真实 NewPipeExtractor 解析）。播放受模拟器网络/PeerTube HLS 分片偶发 SSL 重试影响，但成功进入 PLAYING。

**预翻译**（provider=Local，指向主机 `127.0.0.1:18080` 的 QA 假 OpenAI 兼容服务器，仅用于验证调度/缓存/UI；不是真实翻译质量）：
- 字幕轨道自动选中后，控制器加载并解析 VTT，开始按批次（4 cue/批，600 字符上限）预翻译：请求日志显示 `ids=18,19,20,21`，`Context before` 为前 2 句真实字幕；随后 `22..25`、`26..29`、`30..33` 等。
- 截图（`docs/screenshots/s2-prefetch-caption.jpg`）：AI 玻璃卡显示 `Local model · Pre-translated · 32s buffered`，原文 + 译文；AUTO 缓冲在快假服务器下自动收敛到约 29–33 秒。
- 切换 UI 类型/Overlay 销毁重建未重启会话（由 Player 持有 controller 的结构保证；本轮未单独逐 UI 类型截图）。
- **缓存持久化 & 重看**：拉取 `databases/subtitle_cache.db`（+wal）：1 scope、1 timeline、初始 30 entries（后续 70）；scope 字段 `provider=local, modelId=qa-fake-qwen, targetLanguage=zh-CN, promptVersion=ctx-v1, strategyVersion=chat-json-v1, modelVersion=openai-chat, modelFingerprint=<sha256>, trackLanguage=en, format=vtt`；entry 含 cueIndex/startMs/endMs/originalHash/contextHash/translatedText。强杀应用后重新打开同一视频，恢复播放位置约 98.9s；**25 秒内 0 个新请求**，直到播放越过已缓存 cue 55 后才请求 `56..59`（`s2-prefetch-cached-replay.jpg` 显示重看时 AI 卡直接有译文且 `33s buffered`）。这验证了时间轴与译文均在重启后复用、旧 cue 不重译。
- 设置页缓存统计显示 `Translation cache: 70 entries · 1 scopes · 5 KB · 1 saved timelines`（`s2-settings-appearance-cache.jpg`）。
- 设置页 UI 截图：`s2-settings-overview.jpg`、`s2-settings-prefetch-glossary.jpg`、`s2-settings-appearance-cache.jpg`、`s2-settings-ondevice-models.jpg`。

![模拟器预翻译字幕卡：预翻译状态与 32 秒缓冲](screenshots/s2-prefetch-caption.jpg)

![重看命中缓存：无需重新请求已缓存 cue](screenshots/s2-prefetch-cached-replay.jpg)

![端侧模型管理与推荐目录](screenshots/s2-settings-ondevice-models.jpg)

**端侧 Hy-MT2（真实模型，x86_64 模拟器）**：
- 模型 `Hy-MT2-1.8B-Q4_K_M.gguf`（1,133,080,448 B，SHA-256 `dc5f44fc…6699`，Apache-2.0）拷入应用 `files/gguf-models/`；`on_device_model_path` 指向它，context 2048/threads 4。
- **原生加载成功**（`NewPipeLlama`: `model loaded ... (n_ctx=2048, threads=4/4)`，15:36:19），此前 `llama.cpp` 已将模型识别为 `hy_MT2` 的 `hunyuan-dense` 架构、EOG=120020 `<｜hy_place▁holder▁no▁2｜>`；进程 **TOTAL PSS ≈1.57 GB / TOTAL RSS ≈1.73 GB**（模拟器 4GB RAM 下；这是 x86_64 软件模拟值，不代表手机）。
- **真实生成完成**（`NewPipeLlama` 15:41:54）: `generated 6 token(s), 33 byte(s) | prompt=112 tok, prefill=143654 ms, ttft=143720 ms, decode=190869 ms (0.0 tok/s)`；总耗时约 334.6 秒（x86_64 软件模拟、无 AVX；**不代表真机**）。prompt 使用的是 `HY_MT2_PLAIN` raw 官方模板（112 tokens，含当前 cue 的上下文/背景），没有走 JSON 协议；输出为 6 个 token / 33 字节。
- 生成结果经 `cleanPlainTranslation` 与 target id 映射后写入缓存：cue 220 `And I do the I do the unthinkable.` → `我做了难以想象的事情。`（UTF-8 11 字符）；`subtitle_cache_scope` 记录 `provider=ondevice, modelId=Hy-MT2-1.8B-Q4_K_M.gguf, modelFingerprint=dc5f44fc…6699, promptVersion=strategyVersion=dedicated-mt-v1`，证明 Hy-MT2 profile、raw JNI、输出清理、cache strategy 与 scope 指纹链路真实贯通。模拟器截图 `docs/screenshots/s2-ondevice-hymt2-prefetch.jpg` 显示 `On-device · Pre-translating · 0s / 120s buffered`；由于实测吞吐极低，AUTO 缓冲自动拉满到 120 秒。
- **质量/速度边界**：只完成了 **1 个 cue** 的真实生成（6 个输出 token、约 5.6 分钟）；没有完成多 cue/多批、上下文指代改善或术语表效果的评测，也没有重测 Qwen2.5-0.5B 的新上下文 JSON 路径（旧连接测试见 `docs/ONDEVICE_LLM.md`）。该模拟器数据不能用来断言手机上的 tok/s 或延迟；**真机 ARM64 完全未验证**。

**x86_64 模拟器实测对照（不是真机基准；两次运行的 prompt/任务不同，不能横向推断模型速度）**

| 模型 / 路径 | 输入→输出 | 计时（`NewPipeLlama` / 测试记录） | 内存（模拟器） |
|---|---|---|---|
| Qwen2.5-0.5B-Instruct Q4_K_M（阶段一旧 chat JSON，`docs/ONDEVICE_LLM.md`） | 测试句，21 tokens / 83 B | model loaded 10.0 s；prompt eval + generation 146.1 s；Tap→success ≈184 s（无独立 prefill/TTFT） | App RSS ≈900 MB |
| Hy-MT2-1.8B Q4_K_M（阶段二 `HY_MT2_PLAIN` raw prompt，cue 220 + 背景） | prompt 112 tok → 6 tokens / 33 B | model loaded 15:36:19（未单独计时加载起点）；prefill 143.65 s；TTFT 143.72 s；decode 190.87 s（0.03 tok/s）；合计 ≈334.6 s | PSS ≈1.57 GB / RSS ≈1.73 GB |

两者都在同一台无 AVX/无硬件加速的 x86_64 模拟器上测得，**仅用于证明链路真实运行与暴露性能风险**；不能换算为 ARM64 手机性能，也不能据此选默认模型。
- **未验证真机 ARM64**：没有 ARM64 手机/设备；`assembleDebug` 虽交叉编译了 arm64 `libllama_jni.so`，但未做 arm64 运行时加载、吞吐、内存、发热、温度墙/后台限制测试。所有 AUTO 缓冲参数仍需真机标定。

**其他未在模拟器端到端验证**：
- 端到端 seek 重新规划（`SubtitlePrefetchPlanner.selectBatch`/`bufferedAheadMs` 有单测；UI 进度条自动化未成功触发 seek）。
- 直播/无时间轴/时间轴返回 403 的实时 `FALLBACK` 队列（代码路径 + 降级开关存在；本轮使用可预取的 VOD 源，未单独验证直播）。
- 后台音频/锁屏/切换视频/切轨时取消旧任务（由 Player hard-key 与生命周期结构保证；未逐一做 adb 场景脚本）。
- 真实模型的质量、术语表效果、上下文指代改善（仅 prompt 结构 + 单测；QA 译文来自假服务器）。
- 模型下载 Manager 的真实大文件续传（catalog/SHA/规划/文件校验有单测；本轮 Hy-MT2 通过 `adb push` 安装，未走 UI 下载 1.1 GB）。
- 模型下载/删除/安装的压缩包/存储不足等 UI 交互；图片中仅确认推荐模型卡显示与资源统计。

### 9.3 复现命令（Windows，D 盘环境）

```powershell
Set-ExecutionPolicy -Scope Process Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe
# 本机若 buildSrc 需离线编译，临时在 buildSrc/build.gradle.kts 加 local-repo（提交前还原）
.\gradlew.bat --offline --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"
.\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleDebug
.\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleContinuous
```

## 10. 已知限制与后续

1. **ARM64 真机性能未测**：AUTO 缓冲/批大小/线程建议是启发式；Hy-MT2 1.8B 的内存下限约 1.4 GB（Q4_K_M）只是 `size + max(256MiB, size/3)` 估算，2–4 GB 手机会很紧；推荐 UI 标注 8 GB+。
2. **Hy-MT2 只在 x86_64 模拟器完成 1 个 cue 的生成**（112 prompt tokens / 6 输出 tokens；prefill 143.7s、decode 190.9s；见 §9.2），不能据此判断真机速度或质量；优先在 arm64 真机用 Q4_K_M 做 1 句 + 10 句基准（prompt tokens、prefill、ttft、decode tok/s、PSS）与人工质量评分，再决定默认模型/采样；必要时测试 1.25bit Q2_0（460 MB）但必须实测质量/速度。
3. **无 KV prefix 复用 / streaming / stop strings / grammar**：每次清 memory；后续可复用固定 system/背景前缀 KV 以降低短字幕延迟。
4. **上下文缓存键固定窗口**：模型实际看到的批次 context 可能比单 cue 的 prev2/next2 更大；若未来改为更长窗口/不同 batching，需 bump `CONTEXT_VERSION`/`PROMPT_VERSION` 使旧缓存自然失效。
5. **时间轴缓存无内容版本校验**：同 track 的视频字幕若源端更新，缓存时间轴可能与当前 ExoPlayer 字幕不同步；需刷新/清除缓存（或后续加入 content hash 对比）。
6. **实时回退非持久缓存**：`FALLBACK` 译文只存会话内 64 条，不写 Room（避免没有时间轴的错配）；后续可用 `videoKey+text` 做轻量缓存。
7. **旧 `SubtitleTranslationService.translate` 保留 512 LRU**：仅兼容非预取调用；新主路径不使用。若严格统一，可移除该旧 API 及旧测试中的缓存断言（本轮保留以兼容阶段一测试）。
8. **下载无 WorkManager/前台服务**：离开应用/进程被杀时下载暂停，`.part` 保留，下次续传；大文件（1.1GB）需保持应用在前台/进程存活。可后续接 WorkManager `CoroutineWorker`。
9. **qwen3 未做 no-think 处理**；目录推荐仍是 Qwen2.5 系列/Hy-MT2。
10. **Hy-MT2 文件名改名**后加载前策略识别可能退回 chat-json；建议保持模型名/后续把 profile 探测提前到 registry。
11. **无真实翻译质量评测**（BLEU/COMET/人工评分）；本轮仅协议/调度/基建与模型加载验证。

## 11. 主要文件清单

- `app/src/main/java/org/schabi/newpipe/subtitle/timeline/`：`SubtitleCue.kt`、`SubtitleTimelineParser.kt`、`SubtitleTrackDescriptor.kt`、`SubtitleTimelineLoader.kt`
- `subtitle/prefetch/`：`SubtitlePrefetchModels.kt`、`SubtitlePrefetchPlanner.kt`、`SubtitlePrefetchController.kt`、`PrefetchModelIdentity.kt`
- `subtitle/cache/`：`SubtitleCacheKeys.kt`、`SubtitleCacheModels.kt`、`SubtitleCachePolicy.kt`、`SubtitleCacheEntities.kt`、`SubtitleTranslationDao.kt`、`SubtitleCacheDatabase.kt`、`SubtitleTranslationRepository.kt`
- `subtitle/model/`：`RecommendedModel.kt`、`ModelDownloadPlanner.kt`、`ModelDownloadManager.kt`
- `subtitle/`：`SubtitleTranslationRequest.kt`（新）、`SubtitleTranslationProtocol.kt`、`SubtitleTranslationService.kt`、`SubtitleTranslationClient.kt`、`SubtitleTranslationModels.kt`、`SubtitleTranslationPreferences.kt`、`SubtitleTranslationOverlay.kt`、`SubtitleTranslationMessages.kt`
- `subtitle/ondevice/`：`OnDeviceModelProfile.kt`、`OnDevicePromptAdapter.kt`、`OnDeviceTranslationClient.kt`、`OnDeviceTranslationEngine.kt`、`LlamaBridge.kt`（+ 既有 `GgufModelFile.kt`、`OnDeviceModelStore.kt`）
- `app/src/main/cpp/llama_jni.cpp`、`app/src/main/cpp/README.md`
- `player/Player.java`、`player/resolver/VideoPlaybackResolver.java`、`player/ui/VideoPlayerUi.java`
- `settings/SubtitleTranslationSettingsActivity.kt`、`res/layout/activity_subtitle_translation_settings.xml`、`res/values/strings_glass.xml`、`res/values-zh-rCN/strings_glass.xml`
- 测试：`app/src/test/java/org/schabi/newpipe/subtitle/{timeline,cache,model,prefetch,ondevice}/` 与 `SubtitleTranslationContextTest.kt` 等（共 155）
- 截图：`docs/screenshots/s2-*.png`

## 12. 复现实机验证建议（尚未执行）

1. 真机 arm64（8GB+ RAM，Android 15）安装 `app-debug.apk` 或 `continuous` APK。
2. 设置 → AI 字幕：On-device GGUF → Download Hy-MT2-1.8B-Q4_K_M（校验 SHA）→ 选 Use → context 2048、threads 推荐（通常 4）→ Save → Test connection（记 logcat `NewPipeLlama` prompt/ttft/decode 与耗时）。
3. 打开带人工英文字幕的短视频（如 PeerTube VOD 或可用 YouTube 网络）→ 自动选字幕 → 观察预翻译缓冲（30/60/120/AUTO、倍速 1.5x/2x）、暂停续填、seek 后批次跳到新位置、切轨/切视频取消旧任务、重看命中缓存。
4. 验证直播/无时间轴视频 → 实时降级队列（不取消在飞、仅当前 cue 显示）；切换 main/popup/audio UI 不丢会话；后台/锁屏停止/恢复。
5. 记录每项的真实数值；把本文件 §9.2 的“未验证”替换为设备型号、SoC、RAM、Android 版本与测量结果。
