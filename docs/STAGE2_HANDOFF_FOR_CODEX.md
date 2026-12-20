# Stage 2 handoff for Codex — 已做 / 未做 / 下一步

快照日期：2026-12-20。分支：`feat/liquid-glass-ai-subtitles`（fork `scr1k/NewPipe`）。
本文件是给接手者的**事实清单**：做了什么、验证到什么程度、还没做什么、如何复现构建。
详细架构、公式、实测数据与截图见 [STAGE2_PREFETCH_AND_MODELS.md](STAGE2_PREFETCH_AND_MODELS.md)。

- **阶段二代码提交**：`ef90e64`（`61 files changed, 11771 insertions(+), 412 deletions(-)`；其后可再有 handoff/文档提交，代码不再变）
- 前一阶段：`3b659ae`（阶段一 Android 15/AGSL/端侧基础），`fa3ee46`（文档修正）
- 工作树应为干净；临时构建改动已还原；**无未提交的阶段二代码**。
- 未创建 GitHub Release；未向上游提 PR；APK 只在本地 `D:\NEWPIPE\dist\`。

---

## 1. 已完成（DONE）

### 1.1 预翻译与调度（核心）

- **Player 持有调度器**：`SubtitlePrefetchController`（`player/Player.java` 创建/销毁；`getSubtitlePrefetchController()`），不随 `VideoPlayerUi` / Overlay 重建而丢会话。
- **Overlay 纯渲染**：`SubtitleTranslationOverlay` 的 `onCues` 不再触发/取消推理；Prefetch 模式只按 `exoPlayer.currentPosition` 查当前 cue 译文；未命中显示原文 + 状态。`onCues` 只在 `FALLBACK` 模式入实时队列。
- **缓冲**：30/60/120 秒与 AUTO；倍速缩放；AUTO 按 `mediaMs / wallMs` EMA 自适应（无样本 60s，慢则向 120s，快则 30s）；连续缓冲测量；暂停续填；音频后台暂停；seek 仅改变下一次选批，不取消在飞任务；硬变化（视频/轨道/目标/模型/术语/策略/retry）重启并取消旧 worker。
- **批次/优先级**：当前 cue 起连续待译 cue；窗口按 `positionMs + targetBufferMs`；HTTP 4 cue、端侧 JSON 2 cue、Hy-MT2 1 cue；600 字符上限；单 worker，不堆积队列；失败每批最多 2 轮且只重试 missing ids；连续失败进 ERROR，点卡片重试重启。
- **实时降级队列（FALLBACK）**：直播（LIVE/AUDIO_LIVE）、不支持的格式、空 URL、时间轴加载失败（且 `prefetchFallbackRealtime=true`）或用户关闭预取时使用；单 worker FIFO（最多 3 个待办），新 cue 不取消在飞；只按完整原文匹配显示当前 cue，绝不显示上一句译文；实时译文仅存会话内 64 条（不写 Room）。
- **硬键**：videoKey、trackKey、trackIndex、supported/live、retryNonce、provider、target、base URL、model、context size、threads、glossary、模型文件 quick stamp（path/size/mtime）、prefetch/fallback 开关。
- 文件：`subtitle/prefetch/{SubtitlePrefetchModels,SubtitlePrefetchPlanner,SubtitlePrefetchController,PrefetchModelIdentity}.kt`。

### 1.2 时间轴与轨道识别

- 纯 Kotlin SRT / WebVTT / TTML（含 YouTube `<transcript><text start dur>`、标准 `<tt><p>`），带实体/标签清理、排序、重编号、空/非法 cue 过滤；纯 JVM 可测，不依赖 ExoPlayer decoder。
- `SubtitleTrackDescriptor`：原始 `StreamInfo.getSubtitles()` index → `trackId="np-subtitle-<index>"`；`videoKey`（不含签名 URL query）、`trackKey`（含 videoKey/lang/auto/format/mime/index）；`VideoPlaybackResolver` 给每个 `SubtitleConfiguration.setId(trackId)`；controller 先按 `Format.id` 回轨，旧路径回退 language+mime+roleFlags。
- `SubtitleTimelineLoader`：OkHttp async 可取消，16 MiB 上限，HTML/oversize/empty/HTTP/格式错误分类，BOM/gzip。
- 解析后的时间轴（`cuesJson`）与 track 元数据持久化到 `subtitle_timeline_cache`；**不存签名 URL**。URL 过期时重看仍可复用时间轴；失败才回退实时。
- 文件：`subtitle/timeline/{SubtitleCue,SubtitleTimelineParser,SubtitleTrackDescriptor,SubtitleTimelineLoader}.kt`。

### 1.3 上下文协议 v2

- `SubtitleTranslationRequest` + `SubtitleTranslationProtocol`（`CONTEXT_PROMPT_VERSION="ctx-v1"`）：
  - system 规定 context 只用于理解、targets 才翻译、保留 id、不合并/拆分；把 caption/title/glossary 声明为 untrusted data；
  - user 分离 `Video title`、`User glossary`、`Context before`、`Target cues (JSON)`、`Context after`；
  - 目标 id 直接用时间轴 cue index（可非 0 起）；`parseTranslations` 严格支持任意 expected ids；`parseTranslationsPartial` 返回有效项（丢弃畸形/重复/意外 id），缺的才重试；
  - 术语表：`source = target`（也接受 `=>` / `→`；`#` 注释；100 条、200 字符/侧、8000 字符总计）；进 prompt 与 `contextHash`；
  - 每 cue 的 `contextHash = SHA-256(ctx-v1, prev2, next2, title hash, glossaryVersion)`；`promptVersion` / `strategyVersion` / `contextVersion` 进 scope key。
- 旧 `buildChatPrompt` / `buildRequestBody` / 旧测试兼容，context-free 请求仍用 “Subtitle cues (JSON):” 标记。
- 文件：`subtitle/SubtitleTranslationRequest.kt`、`SubtitleTranslationProtocol.kt`、`SubtitleTranslationClient.kt`（新增 `translateContextual`）、`SubtitleTranslationService.kt`（新增 `translateContextual`）。

### 1.4 持久缓存

- 独立 Room DB **`subtitle_cache.db`**（Room 3 + BundledSQLiteDriver，v1，exportSchema=false，fallbackToDestructiveMigration）。**未改主库 `newpipe.db` / migrations / backup**。
- 表：`subtitle_cache_scope`（scopeKey PK + video/track/language/provider/model/fingerprint/prompt/strategy/context 版本/LRU 时间）、`subtitle_cache_entry`（cacheKey PK + scopeKey FK + cueIndex/start/end/original+hash/contextHash/cueGroupHash/translated/textBytes/时间）、`subtitle_timeline_cache`。
- `scopeKey` 含 service/videoId/trackKey/trackLanguage/target/provider/modelId/modelVersion/**modelFingerprint**/promptVersion/strategyVersion/contextVersion；`cacheKey = SHA-256(entry-v1, scopeKey, cueIndex, startMs, endMs, originalHash, contextHash, cueGroupHash)`。
- 端侧 fingerprint = **GGUF 全文件 SHA-256**（path/size/mtime 进程内缓存）；远端 = endpoint+model 指纹。
- 策略：TTL 30 天、48 MiB 文本预算、scope LRU、保护当前 scope、`trim()` 清过期 timeline、`deleteVideo`、`clearAll`、`stats()`；`loadEntries` 按 scope 载入并过滤为当前 cue 的 key。
- 设置页清缓存同时清 Room 三表 + 旧 `SubtitleTranslationService.clearCache()`；显示 entries/scopes/字节/timelines。
- 旧 `SubtitleTranslationService.translate`（及 512 条进程内 LRU）仍保留用于旧测试/连接测试/非预取 API；**新的预取、实时回退、设置页清缓存均不依赖旧 LRU**。见 §2 “未做/技术债”。
- 文件：`subtitle/cache/{SubtitleCacheKeys,SubtitleCacheModels,SubtitleCachePolicy,SubtitleCacheEntities,SubtitleTranslationDao,SubtitleCacheDatabase,SubtitleTranslationRepository}.kt`。

### 1.5 端侧模型适配（Hy-MT2 / JNI）

- JNI（`app/src/main/cpp/llama_jni.cpp`，仅改薄 JNI，未改 vendored llama.cpp）：旧 7 导出兼容；新增
  - `nativeGenerateRaw(handle, requestId, prompt, maxTokens, temperature, topK, topP, seed, repeatPenalty)`（add_special=false，parse_special=true，repeat penalty）
  - `nativeLastStats(handle)`：promptTokens, generatedTokens, prefillMs, ttftMs, decodeMs, totalMs, tokensPerSecond, limitReached
  - `nativeModelMeta(handle)`：14 字段（architecture/template kind/sampling/bos/eos/nCtxTrain 等）
  - `nativeGenerate` 共用内部实现，保留 chat template、add_special=true、无 penalty。
- `OnDeviceModelProfile`：`HY_MT2_PLAIN`（arch `hunyuan-dense` / `hy_User` template / 文件名 hy-mt 等）、`QWEN_CHAT`、`GENERIC`；`detectFromFileName` 供 controller 决定 cache strategy（`dedicated-mt-v1` vs `chat-json-v1`）。
- `OnDevicePromptAdapter`：Hy-MT2 用官方 raw 模板 `<｜hy_begin▁of▁sentence｜><｜hy_User｜>{instruction}\n\n{source}<｜hy_Assistant｜>`，无 system/无 JSON，带上下文时用 Structured Data 2 背景（≤1800 字符、≤12 术语），temp .7/topP .6/topK 20/repetition 1.05，maxTokens `chars*2.2+16` (24–512)，清理特殊 token/围栏/`Translation:`；Qwen/generic 用共享上下文 JSON（≤2 cue，temp .2/topK 40/topP .9，maxTokens 自适应 96–768）。
- `OnDeviceTranslationClient.translateContextual`：Hy-MT2 逐 cue 串行、最多 2 次尝试、只重试 missing；Qwen partial + missing 重试；metris 填 `elapsedMs/promptTokens/outputTokens`；致命错误直接抛，可重试错误按 cue missing。`translate(config, texts)` 旧 API 保留。
- 已用真实 Hy-MT2-1.8B-Q4_K_M 在模拟器完成 1 个 cue 的生成并写入缓存（见 §3）。
- 文件：`subtitle/ondevice/{OnDeviceModelProfile,OnDevicePromptAdapter,OnDeviceTranslationClient,OnDeviceTranslationEngine,LlamaBridge}.kt`、`llama_jni.cpp`、`cpp/README.md`。

### 1.6 模型管理 / 设置 UI

- `subtitle/model/RecommendedModel.kt`：3 个已核验条目（字节数/SHA-256/Apache-2.0/官方或可信镜像 URL/内存建议）：
  - Hy-MT2-1.8B Q4_K_M：1,133,080,448 B，SHA `dc5f44fcf1fa496ee7ad725982c0c8c553a4de00259b53af84c4b89fb0c06699`，ModelScope + HF 镜像；
  - Qwen2.5-0.5B-Instruct Q4_K_M：491,400,032 B，SHA `74a4da8c…a9db`；
  - Qwen2.5-1.5B-Instruct Q4_K_M：1,117,320,736 B，SHA `6a1a2eb6…407e`。
- `ModelDownloadPlanner`（20 JVM 单测）：Content-Range/206/200/416、存储预留、流式 SHA-256、size→sha→GGUF header 校验、原子 finalize、文件名安全、失败分类。
- `ModelDownloadManager`：OkHttp、`.part` 跨进程续传、Range、镜像 fallback、进度 StateFlow、取消、下载后 SHA+GGUF 校验、原子改名到 `filesDir/gguf-models/<id>.gguf`；**无 WorkManager/前台服务**（进程被杀则暂停，`.part` 保留，下次续传）。
- 设置页（`SubtitleTranslationSettingsActivity` + layout + `strings_glass.xml` en/zh）：可用内存/存储、推荐模型卡、下载/续传/取消/重试/Use、已安装列表、预取开关/缓冲选择/暂停续填/实时回退/术语表、字号/上移/透明度循环控件、缓存统计+清理；保留原 DeepSeek/Local/OnDevice/SAF import/delete/context/threads/test/save。
- 截图：`docs/screenshots/s2-settings-overview.jpg`、`s2-settings-prefetch-glossary.jpg`、`s2-settings-appearance-cache.jpg`、`s2-settings-ondevice-models.jpg`。

### 1.7 外观 / Overlay

- `showOriginal`（双语 vs 仅译文；未译/失败时仍显示原文）；`captionFontScale`（100/120/140%）、`captionBottomOffsetDp`（0/24/48dp）、`captionOpacity`（100/85/70%）持久化并动态应用到 AI 卡；`baseBottomMargin` 与系统栏/IME insets 正确处理；原生 `SubtitleView` 不受影响；AI 关闭/无效/切轨时恢复原生字幕。
- AI 卡状态：`LOADING_MODEL`、`LOADING_TIMELINE`、`PREFETCHING`、`BUFFERED`、`FALLBACK`、`ERROR`；缓冲秒数实时刷新；端侧 engine 未 loaded 时显示“正在准备端侧模型”；错误点击重试；长按打开设置（需真实长按，测试脚本需 `input motionevent DOWN`/`UP`）。
- 文件：`subtitle/SubtitleTranslationOverlay.kt`、`SubtitleTranslationMessages.kt`（未改）、`SubtitleTranslationModels.kt`、`SubtitleTranslationPreferences.kt`。

### 1.8 测试 / 构建 / 文档

- **155/155** subtitle JVM 单测通过（见 §3）；`compileDebugKotlin`、Java 编译、KSP、ktlint、`runCheckstyle`、`checkDependenciesOrder`、`assembleDebug`、`assembleContinuous` 通过；两份 APK `zipalign -c -P 16 -v 4` 通过。
- 产物（本地，不入 Git）：`D:\NEWPIPE\dist\NewPipe-Android15-AGSL-OnDevice-stage2-debug.apk`（103,335,627 B，arm64+x86_64）、`...-stage2-continuous-arm64.apk`（26,709,377 B，仅 arm64；较阶段一 +1.15%）。**无新 Gradle 依赖**。
- 文档：`docs/STAGE2_PREFETCH_AND_MODELS.md`（详细）、`docs/ONDEVICE_LLM.md`（Stage 2 追加）、`docs/LIQUID_GLASS_AI_SUBTITLES.md`（限制更新）、`doc/README.md`、`app/src/main/cpp/README.md`；截图 `docs/screenshots/s2-*.jpg`。

---

## 2. 尚未完成 / 未验证 / 技术债（TODO，按优先级）

> 先读这一段再看下一节“下一步”。不要重复声称已完成。

### P0 — 需要真机 / 真实资源才能推进

1. **ARM64 真机完全未验证**
   - 没有 arm64 手机/设备；`libllama_jni.so` arm64 只编译过（`assembleDebug`/continuous），没有运行时加载、tok/s、TTFT、内存、发热/温控、后台限制、16 KB 页真实设备验证。
   - 所有 AUTO 缓冲/批次/线程配置基于 `x86_64` 软件模拟器（无 AVX/无硬件加速）数据，**不能用它得出手机性能结论**。
2. **Hy-MT2 只验证了 1 个 cue，而且在这台模拟器上极慢**
   - 实测：prompt=112 tok，输出 6 tok / 33 B；prefill 143,654 ms；TTFT 143,720 ms；decode 190,869 ms（≈0.03 tok/s，总计 ≈334.6 s）；PSS≈1.57 GB、RSS≈1.73 GB。
   - 仅得到 1 句译文（`我做了难以想象的事情。`）；**未验证多 cue 吞吐、质量、术语表/上下文效果、输出稳定性、取消后 abort、重复调用、低内存机型**。
   - 需在 arm64 真机测 Q4_K_M（8GB+ 手机）并评估 1.25bit Q2_0（460 MB，**未实测**，generic kernel 速度/质量未知）；再决定默认模型、上下文/线程/批策略。
3. **Qwen2.5-0.5B 的新上下文 JSON 路径未在模拟器重跑**
   - 阶段一连接测试见 `docs/ONDEVICE_LLM.md`（旧 chat JSON 路径）；阶段二 `OnDeviceTranslationClient.translateContextual` + partial id 重试只在单测覆盖。
   - 需实测 Qwen 0.5B/1.5B 上下文 JSON 批处理在模拟器/真机的真实延迟、格式错误率、回退重试。
4. **真实翻译质量未评估**
   - 预翻译/缓存/UI 的模拟器 QA 使用的是 **QA 假 OpenAI 服务器**（译文 = `【模拟译文】` 前缀 + 原文），**不是真实翻译**。
   - 无 BLEU/COMET/人工评分；未比较上下文 v2/术语表相对逐条翻译的收益。
   - 真实 DeepSeek 路径未用线上 Key 重测（沿用旧本地 stub/单测）；未做真实计费账号验证。
5. **端到端场景未自动化验证**（逻辑有单测/代码但未逐一做设备脚本）
   - seek 后重新规划（`SubtitlePrefetchPlanner` 单测覆盖；模拟器进度条自动化未成功触发 seek）。
   - 直播 / 无时间轴 / 时间轴 HTTP 403/超时的 `FALLBACK` 实时队列；时间轴失败开关 `prefetchFallbackRealtime=false` 的 ERROR 路径。
   - 切视频、切字幕轨道、切目标语言、切模型/端侧文件、改术语表时取消在飞任务与旧结果隔离。
   - 暂停续填/关闭续填、音频后台（`isAudioOnly`）、锁屏、后台/前台切换、切 main/popup/background UI 不丢会话、全屏、自动连播。
   - 自动字幕 + 同语言多格式轨道映射。
   - `prefetchEnabled=false` 的纯实时模式（仅代码路径 + 旧 `FALLBACK` 概念，无本轮设备 E2E 截图）。
6. **模型下载器真实 1.1GB 流程未测**
   - catalog/规划/SHA/GGUF 校验/续传/原子改名有 27 个 JVM 单测；Hy-MT2 本轮是 `adb push` + `run-as cp` 放入 `files/gguf-models/`，**未走 UI Download/Resume/Cancel**。
   - 未验证断点续传跨进程、镜像 fallback、HTTP 206/416、存储不足、下载 1.1GB 时 Activity 重建/进程被杀、SHA 错误处理。
   - 需补：真实下载一次、kill 再续传、Checksum mismatch、storage precheck、下载完成后 Use/Save/Test connection。
7. **YouTube 路径未验证**
   - 本机出口 IP 被 YouTube bot-check 拒绝（“login to confirm the requester is not a bot”）；真实字幕 QA 改用 **PeerTube**（tilvids.com）英文 VTT。
   - 需在可访问 YouTube 的网络/设备上验证真实 YouTube 字幕（含 auto-generated、TTML、多语言）的 prefetch；目前只验证了 PeerTube 的 VTT 路径。
8. **未创建 GitHub Release、未提上游 PR**
   - 阶段二只推了分支提交；APK 在本地 `D:\NEWPIPE\dist\`，未上传 Release assets。

### P1 — 明确的实现缺口 / 技术债

9. **旧 512 条 LRU 仍存在**
   - `SubtitleTranslationService.translate(...)`（旧兼容 API）仍有 static 512 LRU，键不含 video/track/context；新主路径不使用它（用 Room + `translateContextual`），但若要求“彻底移除旧缓存”，需清理旧 API + 重写 `SubtitleTranslationServiceTest` 的缓存断言（当前 8 个旧测试仍保留）。
10. **KV prefix 复用 / streaming / stop strings / grammar 未实现**
    - 每次生成仍 `llama_memory_clear`；无 token streaming；stop 只靠 EOG；无 grammar/JSON schema；prompt token 数是事后 `nativeLastStats`，`maxTokens` 仍是字符启发式（非精确 token 预算）。
    - 可优化方向：缓存固定 system/背景 KV 前缀、流式首 token、Hy-MT2 专用 stop、更准 tokenizer 预算。
11. **qwen3 未做 no-think 处理**；目录仍推荐 Qwen2.5 系列/Hy-MT2。
12. **Hy-MT2 文件名/缓存策略边界**：`resolveStrategy` 在加载前仅靠文件名；若 Hy-MT2 被改名为完全不可识别的名字，cache scope 的 `strategyVersion` 可能记成 `chat-json-v1`，而客户端加载后按 arch/template 走 `HY_MT2_PLAIN`；建议保持模型名，或把 profile/strategy 探测提前（模型 registry/manifest）。
13. **时间轴缓存无内容版本校验**：同 track 的字幕源更新后，旧 `cuesJson` 可能与当前 ExoPlayer 字幕不一致；需刷新/清缓存，或加入 content hash 对比/重拉策略。
14. **实时回退译文不持久化**：`FALLBACK` 只存会话内 64 条（避免无时间轴错配）；可做 videoKey+原文哈希的轻量安全缓存。
15. **模型下载无 WorkManager/前台服务**：Activity 重建不中断（自持 IO scope），但进程被杀即暂停；`.part` 保留可手动/下次续传；无 ETag/If-Range、无后台通知。
16. **AUTO 缓冲启发式初版**：`30s × speed / clamp(rate, ≥0.25)`，clamp 30–120s；无真实手机标定；2–4GB RAM 手机运行 Hy-MT2 1.8B 很可能内存不足（推荐 UI 标 8GB+，`minAvailableMemory=size+max(256MiB,size/3)` 只是估算）；未做温度/电量/省电策略（只有音频后台暂停、失败退避）。
17. **测试/文档未覆盖**：`SubtitlePrefetchController`/`ModelDownloadManager`/`SubtitleTranslationSettingsActivity` 无 Android instrumented 测试（只靠编译 + 手动 QA）；`SubtitleTranslationMessages` 仍固定 en/zh 资源；旧截图/阶段一文档有些限制描述已更新但未全面重读。
18. **构建环境问题（给代码接手者）**：见 §4 — `buildSrc` 离线需要临时 local-repo，不要提交它；不要并发跑 Gradle。

---

## 3. 已验证证据（可复核）

### 3.1 JVM 测试（155/155）

命令：
```powershell
Set-ExecutionPolicy -Scope Process Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe
.\gradlew.bat --offline --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"
```
（若 `runKtlint` 报 import ordering 等，先单独跑 `formatKtlint` 再跑测试。）

套件：`SubtitleTranslationProtocolTest` 9、`SubtitleTranslationConfigTest` 5、`SubtitleTranslationServiceTest` 8、`SubtitleTranslationContextTest` 7、`SubtitlePrefetchPlannerTest` 11、`OnDeviceSupportTest` 9、`OnDeviceAdaptationTest` 12、timeline 34（Parser 12 / Descriptor 11 / Loader 11）、cache 33（Keys 14 / Models 7 / Policy 12）、model 27（Planner 20 / Catalog 7）。

### 3.2 模拟器 QA（x86_64 API 35；非真机）

环境：`emulator-5554` / AVD `newpipe_glass`（4GB RAM，`-memory 4096 -cores 4 -no-window -gpu swiftshader_indirect -no-snapshot`），`app-debug.apk`。QA 专用文件都在 `D:\NEWPIPE\.tmp\`（不入库）：`qa-fake-translate-server.py`、`qa-translate-requests.jsonl`、`qa-*.png`、`sc.db`、`pull-cache-db.bat` 等。

- **真实字幕源**：PeerTube `https://tilvids.com/w/49127043-c243-4972-a3ab-61d45226a5db`（英文 VTT，1139s，真实 Extractore 解析）；字幕选择需设 `caption_user_set_key=English`（也可在播放器菜单选）。
- **预翻译**：`provider=local` → 主机 `127.0.0.1:18080` QA 假 OpenAI 服务器（`adb reverse tcp:18080 tcp:18080`）；请求批次 `18-21,22-25,26-29,30-33…`（4 cue/批或按 600 字符截断），`Context before` 为真实前 2 句；UI `Local model · Pre-translated · 32s buffered`；AUTO 在快服务下 29–33s。
- **缓存**：`subtitle_cache.db` 中 local scope 70 entries、1 scope、timeline 1、stats 5KB；`provider=local, modelId=qa-fake-qwen, targetLanguage=zh-CN, promptVersion=ctx-v1, strategyVersion=chat-json-v1, trackLanguage=en, format=vtt`，含 modelFingerprint；重看：强杀重开，恢复位置约 98.9s，25s 内 0 新请求；越过 cue 55 才请求 `56-59`。
- **Hy-MT2 真实模型**：`Hy-MT2-1.8B-Q4_K_M.gguf`（1,133,080,448 B，SHA `dc5f44fc…6699`）经 adb 放入 `files/gguf-models/`（**非 SAF import 本轮**）；模型加载成功（15:36:19，n_ctx=2048，threads 4）；cue 220 生成完成（15:41:54）：`prompt=112 tok, prefill=143654 ms, ttft=143720 ms, decode=190869 ms`，输出 6 tok/33B → `我做了难以想象的事情。`；写入 ondevice scope（`dedicated-mt-v1`，modelFingerprint `dc5f44fc…`）；UI 显示 `On-device · Pre-translating · 0s / 120s buffered`（AUTO 因极慢拉满 120s）；PSS 1.57GB / RSS 1.73GB。**仅 1 个 cue**。
- 截图：`docs/screenshots/s2-prefetch-caption.jpg`、`s2-prefetch-cached-replay.jpg`、`s2-ondevice-hymt2-prefetch.jpg`、`s2-settings-*.jpg`。
- 已知网络限制：YouTube 被 bot-check 拒绝；PeerTube HLS 偶发 SSL 重试；预翻译检验为管线/缓存/UI，不是翻译质量。

### 3.3 构建

- `assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`（103,335,627 B；arm64 + x86_64；含 `libllama_jni.so`、`libsqliteJni.so`）。
- `assembleContinuous` → `app/build/outputs/apk/continuous/app-continuous.apk`（26,709,377 B；仅 arm64）；相对阶段一 +304,900 B（+1.15%）。
- `zipalign -c -P 16 -v 4` 通过；`runCheckstyle` / `checkDependenciesOrder` / `runKtlint` 通过；无新增依赖。
- 已复制到 `D:\NEWPIPE\dist\NewPipe-Android15-AGSL-OnDevice-stage2-{debug,continuous-arm64}.apk`（未入库）。

---

## 4. 构建/测试环境注意（Codex 必读）

环境基于 **Windows + D 盘**（本机专用路径，换机器需调整）：

- 每次命令先：`Set-ExecutionPolicy -Scope Process Bypass -Force; . D:\NEWPIPE\build-env.ps1`（设置 JDK21、Android SDK、`GRADLE_USER_HOME=D:\NEWPIPE\.gradle`、`ANDROID_USER_HOME=D:\NEWPIPE\.android`、TMP、代理等）。
- **只有一个 Gradle 进程**：不能并发跑多个 `gradlew --no-daemon`；否则 `buildLogic.lock` 超时（本阶段踩过）。等一个完成再跑下一个。
- **离线编译陷阱**：仓库 `buildSrc/build.gradle.kts` 只有 `gradlePluginPortal()`。本机联网经代理会卡在下载 `kotlin-compiler-embeddable:2.4.21`/buildSrc；本阶段用临时本地仓库绕过：
  ```kotlin
  repositories {
      maven(url = "file:///D:/NEWPIPE/.gradle/local-repo")
      gradlePluginPortal()
  }
  ```
  jar 在 `D:\NEWPIPE\.gradle\local-repo\org\jetbrains\kotlin\kotlin-compiler-embeddable\2.4.21\`。**构建完必须 `git checkout -- buildSrc/build.gradle.kts` 还原（当前 HEAD 已还原）；不要把这一行提交。** 用 `--offline --no-daemon` 跑 Gradle。
- **`-DskipFormatKtlint` 不跳过 ktlint/checkstyle 检查**：它只是不自动格式化。改完 import 顺序等先单独跑 `formatKtlint`，再 `testDebugUnitTest`（同一命令里因任务顺序可能先跑 runKtlint 而失败）。
- 常用命令：
  ```powershell
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint formatKtlint
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleDebug
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint assembleContinuous
  .\gradlew.bat --offline --no-daemon -DskipFormatKtlint runCheckstyle checkDependenciesOrder
  ```
  `assembleContinuous` 约 19 分钟（R8/lint），别用短超时；`assembleDebug` 增量约 40–90s。
- **模拟器**：AVD `newpipe_glass`。`emulator` 必须设 `ANDROID_EMULATOR_HOME=D:\NEWPIPE\.android`（否则尝试写 C:\Users\...\.android lock 失败）；设 `LOCALAPPDATA=D:\NEWPIPE\.tmp\localappdata` 避免 netsim 锁；启动示例：
  ```
  .\emulator.exe -avd newpipe_glass -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -memory 4096 -cores 4 -no-snapshot
  ```
  启动后 `adb devices`，`adb install -r app-debug.apk`。模拟器无硬件加速（x86_64 纯软件），Hy-MT2 极慢（单 cue ~5.6 分钟），AUTO 会拉满 120s。
- **QA 脚本**（仅 `D:\NEWPIPE\.tmp\`，不在 Git）：`qa-fake-translate-server.py`（端口 18080，假 JSON 翻译 + 记录请求）、`pull-cache-db.bat`（二进制安全 pull `subtitle_cache.db*`）、`qa-inspect-*.py`、`ui*.xml`/`qa-*.png`。`adb reverse tcp:18080 tcp:18080` + local provider `http://127.0.0.1:18080/v1`。
- **缺省不是有效 AI 配置**：默认 provider DeepSeek、无 Key → `isUsable()==false`，AI 不启用、原生字幕不受影响。预取仅在字幕轨被选中且配置有效时启动。
- **模型文件不入库**：`.tmp\models\Hy-MT2-1.8B-Q4_K_M.gguf`（SHA 已校验）与 `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf`；APK 不含权重。不要提交 `.tmp`。
- **不能改的**：`app/src/main/cpp/llama.cpp/**`（vendored，仅薄 JNI 改动）、`buildSrc` 本地种子（最终不要留）、主库迁移/备份、`app/src/main/java/org/schabi/newpipe/glass` 等阶段一既有架构除非任务需要。
- **push 目标**：`origin` = fork `scr1k/NewPipe` 的 `feat/liquid-glass-ai-subtitles`（不是上游；不要向上游提 PR）。

---

## 5. 建议的下一步（给 Codex 的 backlog）

按依赖顺序建议：

1. **真机 ARM64 验证（最高优先）**
   - 8GB+ Android 15 arm64 设备安装 `continuous` 或 `debug` APK；`adb logcat -s NewPipeLlama` 采集。
   - 设置 → On-device GGUF → 通过 UI 下载 Hy-MT2-1.8B-Q4_K_M（验证 Download/Resume/SHA）→ Use → Save → Test connection → 打开带真实英文字幕的视频（PeerTube / 可用 YouTube）→ 记录 prefill/TTFT/decode/tok/s、PSS/RSS、发热、AUTO 缓冲行为；先用 1 句再 10–20 句。
   - 测 Qwen2.5-0.5B/1.5B 新 `translateContextual` 路径与 Hy-MT2 对比；决定默认模型/量化（含 1.25bit Q2_0 的实测）。
2. **把模拟器未做的 E2E 场景补成脚本并记录结果**：seek 重排（拖动到不同 cue/超窗口）、暂停续填、倍速 1.5x/2x、切轨/切视频/切语言/切模型/改术语表、音频后台、锁屏、main↔popup↔audio UI、直播/时间轴不可达的 Fallback、清缓存/删视频/重看复用、完整 1.1GB 下载中断续传。
3. **质量评测**：真实模型 + 真实字幕（人工/A-B 或 BLEU/COMET）；评估上下文 v2、术语表、批次大小、prompt 版本效果；根据结果更新 `PROMPT_VERSION`/`CONTEXT_VERSION`（旧缓存自然失效）。
4. **性能优化**：KV prefix 复用（固定 system/背景前缀）、streaming、stop strings/grammar、精确 prompt token 预算、Hy-MT2/ Qwen 批策略、AUTO 缓冲/线程的实测标定。
5. **收尾**：删除/迁移旧 512 LRU 兼容路径（或明确文档化保留原因）；时间轴缓存内容版本；实时回退轻量缓存；下载 WorkManager/前台服务；时间轴加载进度/错误 UX；处理模型改名策略识别；更新文档中的“未验证”项并补测试。
6. 若发布：GitHub Release 上传 APK（不提交权重/Key）；更新 `docs/STAGE2_PREFETCH_AND_MODELS.md` 的验证表与日期。

---

## 6. 关键入口速查

| 想改什么 | 看哪里 |
|---|---|
| 调度/缓冲/选批/硬键/状态 | `subtitle/prefetch/SubtitlePrefetchController.kt`、`SubtitlePrefetchPlanner.kt`、`SubtitlePrefetchModels.kt` |
| 调度器生命周期接入 | `player/Player.java`（构造、destroy、getter）、`player/ui/VideoPlayerUi.java`（overlay 构造）、`VideoPlaybackResolver.java`（trackId） |
| 字幕显示/实时回退/外观 | `subtitle/SubtitleTranslationOverlay.kt`、`res/layout/player.xml`、`SubtitleTranslationMessages.kt` |
| 上下文 prompt / 解析 | `subtitle/SubtitleTranslationProtocol.kt`、`SubtitleTranslationRequest.kt`、`SubtitleTranslationClient.kt` |
| 时间轴/轨道键/加载器 | `subtitle/timeline/*` |
| 缓存 DB/键/策略 | `subtitle/cache/*` |
| 端侧 JNI / profile / Hy-MT2 | `app/src/main/cpp/llama_jni.cpp`、`subtitle/ondevice/*` |
| 推荐模型/下载 | `subtitle/model/*`、`settings/SubtitleTranslationSettingsActivity.kt` |
| 详细设计/实测/限制 | `docs/STAGE2_PREFETCH_AND_MODELS.md`、`docs/ONDEVICE_LLM.md` |
| QA 素材（本地） | `D:\NEWPIPE\.tmp\qa-*`、`D:\NEWPIPE\dist\` |

---

*维护建议：完成 §5 任一项后，直接把对应条目从“未做”移到“已完成”，记录设备型号/SoC/RAM/Android 版本/命令/实际数值；不要把模拟器数字写成手机性能。*
