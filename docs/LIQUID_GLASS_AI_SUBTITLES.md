# NewPipe · Liquid Glass + AI 字幕翻译（Android 15+）

这是 [TeamNewPipe/NewPipe](https://github.com/TeamNewPipe/NewPipe) 的一个个人定制 fork，维护在
[scr1k/NewPipe](https://github.com/scr1k/NewPipe)。它把 NewPipe 做成现代「液态玻璃（Liquid Glass）」
视觉风格，并加入**只针对已有字幕的 AI 翻译**：不识别语音，不上传音频，不修改视频本身。

> **基线：Android 15（API 35）及以上，唯一基线。** 不再为 Android 5–14 保留兼容分支、旧资源覆盖
> 或静态渐变玻璃。`minSdk = 35`、`targetSdk = 35`、`compileSdk = 37.0`。
>
> **三种翻译后端**：端侧 GGUF（**llama.cpp 原生推理，完全离线**，推荐）、DeepSeek API（云端）、
> 以及 OpenAI 兼容的本地/局域网模型服务（Ollama / LM Studio / llama.cpp server）。
>
> **原生 ABI**：正式 release / continuous 只包含 `arm64-v8a`；`x86_64` 只进入 debug 构建（模拟器 /
> 开发测试）。端侧模型权重不随 APK 分发，由用户导入自己的 GGUF 文件。
>
> 分支：[`feat/liquid-glass-ai-subtitles`](https://github.com/scr1k/NewPipe/tree/feat/liquid-glass-ai-subtitles)
>
> 专题文档：
> - [Android 15+ 现代化审计（可删/可简化/必须保留清单）](ANDROID15_MODERNIZATION_AUDIT.md)
> - [AGSL 现代玻璃渲染架构](AGSL_GLASS_ARCHITECTURE.md)
> - [端侧 llama.cpp 推理设计](ONDEVICE_LLM.md)

## 本次现代化改了什么

- **版本与资源**：`minSdk 23 → 35`；删除 `windowOptOutEdgeToEdgeEnforcement`；合并/删除
  `values-v27/v29/v35`、`drawable-v23*`、`mipmap-anydpi-v26`、`values-night/styles.xml`；清理
  Android 5 淘汰弹窗及 41 个语言文件里的旧文案；删除旧密度 `ic_launcher.png`。
- **Edge-to-Edge / insets / 系统栏**：全部界面真正边到边；`WindowInsetsCompat` 处理 system bars、
  display cutout、IME；`WindowInsetsControllerCompat` 替代 `setSystemUiVisibility` /
  `setStatusBarColor`；toolbar、tabs、FAB、列表、抽屉、播放器控制条、mini player、设置页与 AI
  设置页（含软键盘）都已避让系统栏。
- **预测性返回**：`android:enableOnBackInvokedCallback="true"`；Activity 的 `onBackPressed()` 重写
  迁移为 `OnBackPressedDispatcher` + `OnBackPressedCallback`，保留 NewPipe 原有 `BackPressable`、
  抽屉、底部播放器 sheet、设置搜索、返回栈语义。
- **玻璃渲染**：删除全部 `bg_glass_*` 静态渐变与 `LiquidGlassBackdropView`（Canvas
  `RadialGradient`）；改为 AGSL / `RuntimeShader` / `RenderNode` / `RenderEffect`：
  `GlassShaders`（AURORA、SURFACE、CONTENT_REFRACTION）、`GlassBackdropView`（动画极光）、
  `GlassWindowBackgroundDrawable`（静态极光窗口底）、`GlassSurfaceDrawable`（SDF 圆角 + tint +
  Fresnel 边 + 折射 + 颗粒）、`GlassBackdropBlur`（抽屉打开时对内容根做真实 `RenderEffect` 模糊）。
- **端侧推理**：内置 llama.cpp v1.2.0（MIT，NDK r30 + CMake 4.4.5，arm64-v8a release / x86_64
  debug，16 KB 页对齐），薄 JNI + 可取消推理 + GGUF 导入/校验；无需本地 server 或网络。
- **清理**：移除 core library desugaring、未使用依赖（localbroadcastmanager、viewpager2、重复的
  LeakCanary、app 的 coil-compose 改为 `coil` core）与 30+ 个已恒真/恒假的 `SDK_INT` 分支；详见
  [审计清单](ANDROID15_MODERNIZATION_AUDIT.md)。

## 特性一览

- **现代 Liquid Glass 视觉系统**
  - 极光窗口底由 AGSL 着色器实时生成；主界面与 AI 设置页的 `GlassBackdropView` 以 30fps 缓慢流动。
  - 半透明玻璃工具栏、悬浮胶囊标签栏、玻璃抽屉与极光抽屉头；抽屉打开时真实模糊后方内容。
  - 视频列表 / 频道 / 播放列表 / 评论 / 搜索结果统一为 22dp 圆角玻璃卡片（保留 ripple 与新内容虚线高亮）。
  - 视频详情信息面板、播放器顶部/底部控制条、字幕卡、队列面板、AI 设置页 hero/表单卡/按钮、
    对话框均为同一套 AGSL 玻璃表面。
  - 浅色（珍珠极光）、深色（午夜极光）、纯黑（沿用午夜极光）三套主题自动切换。
  - 自动降级：无障碍「移除动画」、省电、低内存、温度 ≥ LIGHT、高对比度文字时降低/冻结动画与 blur
    （降级仍是 AGSL，不回到旧渐变）。
- **AI 字幕翻译**
  - 只翻译 ExoPlayer 已加载的**文本字幕轨**；不识别语音，不触碰音视频数据。
  - **端侧**：导入 GGUF 后在本机用 llama.cpp 推理（CPU，多线程，可取消）；完全离线，字幕不出设备。
  - **DeepSeek API**（默认 `deepseek-chat`）与**本地 OpenAI 兼容服务**（Ollama/LM Studio/llama.cpp server）。
  - 原文 + 译文双语玻璃字幕卡片；可切换仅译文；失败保留原文并可点按重试。
  - 同一 cue 去重、内存 LRU 缓存（512 条）、切换 cue 取消旧请求、过期响应隔离、可手动重试。
  - 20 种目标语言，自动识别源语言（由模型判断）。
  - DeepSeek Key 用 Android Keystore AES-256-GCM 加密落盘；不写日志、不进仓库。
  - 独立玻璃风格「AI 字幕翻译」设置页：三后端选择、模型导入/删除、上下文/线程、连接测试、清缓存。
- 仅修改 Android app 层；不改变 NewPipe 的解析、下载、播放队列与订阅业务逻辑。

## 截图

以下为 Pixel 5 / AOSP API 35（1080×2340）模拟器上实机采集（2026-12-20，debug 构建）。

| 主界面（浅色） | 主界面（深色） |
|---|---|
| ![主界面浅色](screenshots/a15-main-light.png) | ![主界面深色](screenshots/a15-main-dark.png) |

导航抽屉（真实 `RenderEffect` 模糊后方内容 + 极光抽屉头）：

![导航抽屉](screenshots/a15-drawer.png)

| 设置（玻璃面板） | AI 字幕翻译设置 |
|---|---|
| ![设置页](screenshots/a15-settings.png) | ![AI 设置](screenshots/a15-ai-ondevice.png) |

> 说明：最终 QA 时模拟器未启用 Wi-Fi/蜂窝数据（无默认网络），因此主界面显示 “Network error” 错误态，
> 这不影响对窗口背景、工具栏、标签栏、系统栏 insets 与玻璃渲染的验证。正式设备联网后会显示 Live feed。

端侧 GGUF 选择/导入/测试（详见下方验证记录）：

| On-device GGUF 选中 + 已导入模型 | Test connection（llama.cpp 本机推理） |
|---|---|
| ![端侧模型](screenshots/a15-ai-ondevice-selected.png) | ![端侧测试](screenshots/a15-ai-ondevice-test.png) |

播放器 AI 字幕卡（由仅 debug 包含的 `SubtitleGlassPreviewActivity` 驱动真实 `PlayerBinding` +
`SubtitleTranslationOverlay`）：

![播放器 AI 字幕](screenshots/a15-player-caption.png)

## 安装与运行要求

- 设备：**Android 15（API 35）及以上**；正式包仅支持 **arm64-v8a**。debug 包额外包含 x86_64，
  仅用于模拟器/开发测试。
- 端侧推理只支持 64 位 ARM CPU（release）；不提供 x86/32 位原生库。模拟器 QA 使用 debug 的 x86_64。
- 模型不内置在 APK：需在设置页导入一个 GGUF 文件（会复制到应用私有目录；原文件不变）。
- 构建工具链：JDK 21、Gradle 9.9.1、AGP 9.5.2、**Android NDK r30
  (`30.0.16248370`)**、**CMake 4.4.5**、compileSdk 37.0、min/targetSdk 35。
- APK 构建产物：
  - debug：`app/build/outputs/apk/debug/app-debug.apk`（arm64-v8a + x86_64，未混淆）。
  - continuous / release：`app/build/outputs/apk/<variant>/...`（**仅 arm64-v8a**，R8 混淆/资源压缩）。

```powershell
# 本机 D 盘环境（不会把 Gradle/Android 缓存写到 C 盘）
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe

.\gradlew.bat --no-daemon -DskipFormatKtlint assembleDebug       # 模拟器 / 调试
.\gradlew.bat --no-daemon -DskipFormatKtlint assembleContinuous  # arm64 正式分发验证（R8）
.\gradlew.bat --no-daemon -DskipFormatKtlint testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"

adb install -r app\build\outputs\apk\debug\app-debug.apk
```

> `buildSrc/build.gradle.kts` 在本机引导构建时临时指向 D 盘本地仓库种子（仅为规避插件下载问题），
> **提交前已还原**，与远端一致。任何机器首次构建需能访问 Gradle 插件仓库/Google Maven。

## 配置 AI 字幕翻译

入口：抽屉 → **设置** → **AI 字幕翻译**（位于「Appearance」与「History and cache」之间）。
也可以不先配置：播放器控制条的 **AI 译** 胶囊或字幕卡片的长按会打开该页。

### 方案 A：端侧 GGUF（推荐，完全离线）

1. 准备一个**指令微调**的 GGUF 模型，建议 0.5B–2B、Q4_K_M（如 Qwen2.5-0.5B/1.5B-Instruct、
   SmolLM2-360M/1.7B-Instruct、Gemma 1B/2B 的 GGUF）。模型权重与各自的许可证由用户自行准备；
   **不要提交到仓库或打包进 APK**。
2. 把 `.gguf` 文件放到手机任意位置（示例：`Download/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf`）。
3. 设置页选择 **On-device GGUF** → **Import GGUF model…** → 系统文件选择器选中文件。应用会把
   文件复制到 `filesDir/gguf-models/`，校验 GGUF 魔数/版本并显示 `名称 · 大小 · GGUF vN`。
4. 按设备内存调整 **Context size**（默认 2048，范围 512–8192）、**Inference threads**（默认 4，
   范围 1–8）；点 **Save settings**。
5. 点 **Test connection**：会加载模型并真实翻译一句示例文本。首次加载可能需要数秒到十几秒；
   0.5B 模型在模拟器 CPU 上约需十秒级，真实 arm64 手机会更快。推理期间可取消；新字幕自动取消上一请求。

端侧说明：
- 全部推理在进程内通过 JNI 调用打包的 `libllama_jni.so`（llama.cpp，CPU-only）；**无网络请求**，
  也不需要 Ollama/LM Studio。
- 导入是 SAF 流式复制（带进度），先写 `.part` 再重命名；删除模型只删应用私有副本，不动原文件。
- 加载/生成在主线程外执行，单引擎互斥；低内存/加载失败/OOM/上下文溢出/文件无效都有独立错误分类。
- 设备不支持 ABI、模型缺失或文件头损坏会在测试/翻译时给出明确提示。

### 方案 B：DeepSeek API

1. 在 [DeepSeek 开放平台](https://platform.deepseek.com/) 创建 API Key（通常以 `sk-` 开头）。
2. 设置页选择 **DeepSeek API**，填 API Key；模型默认 `deepseek-chat`，接口地址默认
   `https://api.deepseek.com`（也接受带 `/v1` 或完整 `/chat/completions` 的地址）。
3. 选择目标语言（如「简体中文」），按需关闭「保留原文字幕」。
4. **Test connection** → **Save settings**；回到播放器，选择任意文本字幕并点顶部 **AI 译**。

DeepSeek 只接受 HTTPS；Key 缺失/无效会在设置页直接提示，不会向非 HTTPS 地址发送 Key。

### 方案 C：本地 OpenAI 兼容服务

通过 `/v1/chat/completions` 接入 Ollama / LM Studio / llama.cpp server；模型与推理在另一台机器或
本机 server 上。选择 **Local model**，填写接口地址与模型名（可选 API Key）：

| 使用场景 | 接口地址 | 模型名示例 |
|---|---|---|
| 模拟器 → 宿主机 Ollama | `http://10.0.2.2:11434/v1` | `qwen2.5:7b` |
| 真机与电脑同 Wi-Fi | `http://<电脑局域网IP>:11434/v1` | `qwen2.5:7b` |
| USB 真机 + `adb reverse tcp:11434 tcp:11434` | `http://127.0.0.1:11434/v1` | `qwen2.5:7b` |
| LM Studio（默认 1234） | `http://10.0.2.2:1234/v1` | 界面显示的标识 |
| llama.cpp server | `http://10.0.2.2:8080/v1` | `local-model` |

> 安全约束：DeepSeek 强制 HTTPS；LOCAL 允许 HTTPS 任意主机，HTTP 仅允许 localhost、`10.0.2.2`、
> `.local` 与 RFC1918 私网地址。其它公网 HTTP 会被设置页拒绝。清单里的 `usesCleartextTraffic`
> 仅用于这类本地网络场景。

本地服务不支持 `response_format: json_object` 时客户端自动去掉该字段重试一次；返回内容可被
JSON code fence/少量说明包裹，解析器会尽量提取；仍不合规则提示「翻译结果格式异常」并保留原文。

## 播放器内交互

- **AI 译 胶囊**（主控制条，倍速之后）：仅当存在文本字幕轨时出现；点击切换，开启后高亮；长按打开设置。
- 开启后 ExoPlayer 原生字幕替换为底部居中的**玻璃字幕卡片**：
  - 状态：`✦ DeepSeek · 翻译中…` / `✦ On-device · AI translation` / `✦ Local model · …`；失败时显示原因与重试提示。
  - 第一行原文（可关闭）、第二行青色译文；卡片固定深色玻璃，保证视频画面上的可读性。
  - 新 cue 立即取消上一 cue 的请求；缓存命中即时显示；点按卡片重试当前 cue；长按打开设置。
- 关闭开关或切回无字幕视频时恢复 ExoPlayer 原生字幕渲染；字幕轨选择/自动生成字幕标记/持久化逻辑不变。

## 实现架构

### 字幕翻译数据流

```text
ExoPlayer TextRenderer
        │  onCues(List<Cue>)（主线程，当前活跃 cue）
        ▼
VideoPlayerUi.onCues ──► SubtitleTranslationOverlay.onCues
        │                       │
        │ 关闭/无效配置        │ 启用且配置有效
        ▼                       ▼
binding.subtitleView   清空原生字幕 + 显示玻璃字幕卡片（原文先显示）
                                │
                                ▼
               SubtitleTranslationService.translate(config, cueTexts)
                    │ 归一化/去重 → 512 条内存 LRU 缓存
                    │ 未命中 ─┬─ DEEPSEEK / LOCAL → OpenAiCompatibleClient（OkHttp，可取消）
                    │          └─ ON_DEVICE → OnDeviceTranslationClient → OnDeviceTranslationEngine
                    │                                └─ LlamaBridge JNI → llama.cpp（本机 CPU）
                    ▼
              TranslationOutcome
                    │ generation 仍匹配当前 cue 才回写（丢弃过期结果）
                    ▼
        译文上屏 / 错误提示 + 原文兜底 / 点按重试
```

- `onCues` 只给当前活跃 cue，因此是「出现即译」，不预取整条字幕、不解析字幕文件格式。
- 网络调用由 Kotlin 协程 + OkHttp 异步 `enqueue` 驱动；新 cue/设置变化递增 `generation` 并取消旧请求。
- 端侧调用同样可取消（协程取消 → JNI `nativeCancel(requestId)` → llama.cpp abort callback），
  推理线程池单例、主线程不做模型加载/生成。
- 缓存键 = `provider | endpoint/model | targetLanguage | normalizedText`（端侧包含模型文件名）；
  只进程内有效，不缓存 Key/原始响应/错误；设置页可清空。
- 提示词把字幕明确标为不可信数据并要求不执行其中指令；输出要求
  `{"translations":[{"id":0,"text":"..."}]}`，检查 id 完整/重复/截断；支持无包装数组/id→text 回退。
- 失败分类：未配置、URL/Key/模型缺失或非法、认证、余额、限流、超时、网络、服务端、请求被拒、
  格式异常、模型缺失/无效/加载失败、内存不足、上下文溢出、设备不支持、推理失败、未知。
- DeepSeek 使用 `response_format=json_object`；LOCAL 400/422 时去该字段重试一次；ON_DEVICE 复用同一
  提示词/JSON 解析，解析失败会带纠正提示重试一次。

### 端侧推理（llama.cpp）

- 引擎：vendored [llama.cpp](https://github.com/ggml-org/llama.cpp) **v1.2.0**（commit
  `7b923e60af99239b876f33c192b736623ab573cf`，MIT）；裁剪为 CPU-only 所需源码（18.5 MB / 437 文件，
  `app/src/main/cpp/llama.cpp/`，保留 `LICENSE`/`AUTHORS`/`licenses/`）。没有额外运行时服务或网络调用。
- 原生库：`libllama_jni.so`，静态链接 llama+ggml（`c++_static`，无额外 `libc++_shared`）；
  未 strip 约 54–57 MB，APK 中 strip 后 arm64 **6.43 MB** / x86_64 **6.86 MB**。
- JNI：`app/src/main/cpp/llama_jni.cpp`（模型加载/释放、tokenize、chat template、采样链、detokenize、
  `requestId` 级取消、abort callback、错误分类）；Kotlin `LlamaBridge` 定义 7 个 native 方法。
- **16 KB 页**：NDK r30 默认 + `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` +
  `-Wl,-z,max-page-size=16384`；两种 ABI 的 stripped `.so` 全部 PT_LOAD `Align=0x4000`。
  APK 用 `useLegacyPackaging=false` 未压缩存储；`zipalign -c -P 16 -v 4` 通过（见验证记录）。
- 构建：默认 `debug` 编译 arm64-v8a + x86_64（`CMAKE_BUILD_TYPE=Debug` 但 llama/ggml 强制 `-O2 -g`）；
  `release`/`continuous` 仅 arm64-v8a。`ndkVersion = "30.0.16248370"`、CMake `4.4.5`。
- 模型导入/校验/路径限制（只允许 app 私有模型目录内文件）、上下文 512–8192、线程 1–8；详见
  [端侧推理设计](ONDEVICE_LLM.md) 与 `app/src/main/cpp/README.md`。
- JNI 名以 `Java_org_schabi_newpipe_subtitle_ondevice_LlamaBridge_*` 固定，R8 保留 `LlamaBridge`；
  `LlamaNativeException` 也在 ProGuard 中保留。

### 文件结构（新增/主要修改）

| 路径 | 作用 |
|---|---|
| `app/src/main/java/org/schabi/newpipe/glass/`（11 个 `.kt`） | AGSL 玻璃全架构：着色器、style/role、palette、policy、surface/window drawable、backdrop view、RenderEffect 工厂 |
| `app/src/main/java/org/schabi/newpipe/subtitle/` | 配置/协议/OkHttp 客户端/LRU 服务/Keystore/消息/Overlay |
| `.../subtitle/ondevice/` | `LlamaBridge`、`GgufModelFile`、`OnDeviceModelStore`、`OnDeviceTranslationEngine`、`OnDeviceTranslationClient` |
| `app/src/main/cpp/` | `CMakeLists.txt`、`llama_jni.cpp`、精简 vendored `llama.cpp/`、`README.md` |
| `.../settings/SubtitleTranslationSettingsActivity.kt` + `activity_subtitle_translation_settings.xml` | 三后端设置页、端侧模型导入/删除、IME/edge-to-edge |
| `.../settings/SubtitleTranslationPreferences.kt`、`SubtitleTranslationModels.kt`、`SubtitleTranslationMessages.kt` | ON_DEVICE 配置/校验/文案 |
| `.../util/EdgeToEdgeUtils.java`、`MainActivity`、`SettingsActivity`、`VideoDetailFragment`、`MainPlayerUi` 等 | 现代 insets、系统栏、预测性返回 |
| `app/src/main/res/drawable/bg_glass_*.xml` | 全部改为 `<drawable class="...GlassSurfaceDrawable">` 等；`bg_glass_list_item.xml` 为系统 ripple + `bg_glass_card_surface`；无静态渐变 |
| `.../values/styles.xml`、`colors.xml`、`values-night/colors.xml`、`styles_glass.xml` | AGSL 玻璃主题 token；透明系统栏；删除 v27/v29/v35/v23 覆盖 |
| `app/src/main/AndroidManifest.xml` | `enableOnBackInvokedCallback=true`、`adjustResize` 等 |
| `app/src/main/java/org/schabi/newpipe/util/DeviceUtils.java` 等 | Android 15+ 兼容性清理（见审计文档） |
| `docs/ANDROID15_MODERNIZATION_AUDIT.md`、`docs/AGSL_GLASS_ARCHITECTURE.md`、`docs/ONDEVICE_LLM.md` | 审计清单、渲染架构、端侧推理设计 |
| `app/src/debug/java/org/schabi/newpipe/debug/SubtitleGlassPreviewActivity.kt` | 仅 debug：真实 PlayerBinding + overlay 的 QA 预览 Activity（不进入 release） |

### 测试

`app/src/test/java/org/schabi/newpipe/subtitle/` 共 **31 个 JVM 单元测试**（2026-12-20 实测 31/31 通过）：

- `SubtitleTranslationProtocolTest`（9）：请求体/JSON 模式/code fence/裸数组/id 映射/缺 id/重复/畸形/
  截断拒绝/默认语言。
- `SubtitleTranslationConfigTest`（5）：DeepSeek 强 HTTPS/Key/模型校验；LOCAL HTTP 仅私网；endpoint 归一化；cue 文本归一化。
- `SubtitleTranslationServiceTest`（8）：`ServerSocket` 本地伪 OpenAI 服务真实 OkHttp 往返、鉴权、
  去重/缓存/强刷、JSON 模式回退、错误分类、畸形输出、test connection 绕过 enabled、非法配置零网络请求。
- `OnDeviceSupportTest`（9）：GGUF 文件头识别/文件名清理；ON_DEVICE 配置校验（缺模型/合法路径）；
  Service 路由到 on-device（JVM 无 native → DEVICE_UNSUPPORTED，不发网络请求）；缺失运行时映射；
  模型摘要；共享 prompt 构造等。

运行方式见上；真实设备上的 llama.cpp 推理由模拟器 QA 另行验证（见验证记录）。

## 现代玻璃系统（AGSL）

完整渲染管线、17 个 `GlassRole` 映射、XML 语法、性能预算与风险见
[AGSL_GLASS_ARCHITECTURE.md](AGSL_GLASS_ARCHITECTURE.md)。要点：

1. **极光下垫**：`GlassShaders.AURORA` 由 `RuntimeShader` 绘制进 `RenderNode`（`RecordingCanvas`
   → `Canvas.drawRenderNode`）。主界面和 AI 设置页用 `GlassBackdropView` 动画（30fps；省电 15fps；
   无障碍移除动画/低内存/高温时冻结为同一 AGSL 静态画面）；其它窗口用静态
   `GlassWindowBackgroundDrawable`（`windowBackground`，同样 `RuntimeShader` + `RenderNode`）。
2. **玻璃表面**：`GlassSurfaceDrawable` 用一个 AGSL 片元着色器完成圆角 SDF、tint（含 accent bloom）、
   Fresnel 边缘高光、边缘折射/轻微色散、sheen 与静态细颗粒。按角色（card/panel/toolbar/queue/
   control bar/caption/hero/input/button/chip/pill/drawer…）预设圆角、色族与强度；颜色读取现有
   `glass_*` 浅/深 token。**不再有任何静态渐变玻璃 drawable**；`drawable-night/bg_glass_*` 已删除。
3. **真实模糊**：抽屉打开时 `GlassBackdropBlur.applyDp(contentRoot, 24f)` 对抽屉后方的
   `FocusAwareCoordinator` 套 `RenderEffect.createBlurEffect`（不模糊抽屉自身）；关闭/销毁即清除。
   `GlassEffectFactory` 还提供 `createRuntimeShaderEffect(shader,"content")` 内容折射与
   `createChainEffect(glass, blur)`，以及跨窗口对话框 blur API（设备支持时）。
4. **降级策略**（`GlassPolicy`，无 OS 版本分支）：读取 `ValueAnimator.areAnimatorsEnabled()` 与
   duration scale、`PowerManager.isPowerSaveMode`、`ActivityManager.isLowRamDevice`、
   `PowerManager.currentThermalStatus >= LIGHT`、高对比度文字；输出 FULL/BALANCED/STATIC（目标帧率、
   是否允许 blur、opacity boost），STATIC 仍是同一 AGSL 着色器。
5. **无过时兼容层**：minSdk 35 直接使用 `RuntimeShader`/`RenderEffect`/`RenderNode`；旧
   `LiquidGlassBackdropView`（Canvas `RadialGradient`）与静态 shape 已删除。

## Android 15+ 平台适配

- **Edge-to-Edge**：主题 `statusBarColor`/`navigationBarColor` 透明、`enforceNavigationBarContrast=false`、
  `windowLayoutInDisplayCutoutMode=always`；Activity 调 `WindowCompat.setDecorFitsSystemWindows(window,false)`。
  `EdgeToEdgeUtils` 用 `ViewCompat.setOnApplyWindowInsetsListener` 应用 `systemBars() | displayCutout()`
  （AI 设置页与设置页另叠加 `ime()`）。主界面：极光继续全屏铺到系统栏后，toolbar 加 top/left/right
  padding、`fragment_holder` topMargin=actionBarSize+top 并加 left/right/bottom padding（叠加 mini
  player 额外空间）；抽屉 `NavigationView` 整体 padding；底部 sheet 的 peekHeight 包含导航栏 inset；
  全屏播放器隐藏系统栏后 inset 归零，恢复真全屏。
- **系统栏控制**：`VideoDetailFragment` / `MainPlayerUi` 用 `WindowInsetsControllerCompat`
  （hide/show `systemBars`、`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`、手势条 mandatory inset），
  删除全部 `setSystemUiVisibility`/`SYSTEM_UI_FLAG_*`/`setStatusBarColor` 与运行时 cutout mode。
- **预测性返回**：manifest 开启 `enableOnBackInvokedCallback`；MainActivity、SettingsActivity、
  DownloadActivity、ErrorActivity、ReCaptchaActivity、PlayQueueActivity、FilePickerActivityHelper
  等改为 `OnBackPressedDispatcher` 回调；保留 `BackPressable`（Search/VideoDetail 等）与 fragment
  back stack；回退时临时 `setEnabled(false)` 再转交默认处理，避免递归。
- **依赖/分支清理**：`minSdk=35` 让 66 处 `Build.VERSION.SDK_INT` 中 40+ 处可删/简化（最高阈值 33，
  无 ≥36 判断）；删除 core library desugaring、`localbroadcastmanager`、`viewpager2`、重复
  LeakCanary、app 的 `coil-compose`（改用 `coil` core）；保留 `androidx.media`/ExoPlayer 2.19.1/
  stetho(debug)/statesaver 等与 OS 版本无关的依赖。完整逐项清单与「必须保留」项见
  [ANDROID15_MODERNIZATION_AUDIT.md](ANDROID15_MODERNIZATION_AUDIT.md)；实现状态见其「实施状态」章节。

## 隐私、安全与数据边界

- **不采集语音/音频**；不申请麦克风权限；不保存视频音频。仅字幕文本进入翻译。
- **端侧**：字幕文本、目标语言、模型都只在本机进程内；无网络请求。导入模型复制到 app 私有目录。
- **云端/局域网**：字幕文本 + 目标语言 + 模型名发往你配置的服务（DeepSeek 官方域名，或你填的
  LOCAL 服务）。使用第三方服务前请自行评估隐私条款。
- **API Key**：保存前用 Android Keystore 不可导出 AES-256-GCM 密钥加密；SharedPreferences 中只有
  Base64(IV+密文)。Key 不写入日志/崩溃报告/Git。端侧模式不需要 Key。
- **传输约束**：DeepSeek 强制 HTTPS；LOCAL 仅 HTTPS 任意主机或私网/回环 HTTP；公网 HTTP 校验即拒。
- **提示注入**：系统提示明确把字幕标注为不可信数据且不得执行其中指令；输入用 JSON 数组承载。
- **数据清理**：设置页清缓存清空进程内 LRU；删除模型只删 app 私有副本；卸载/清数据移除设置、缓存、
  导入模型与 Keystore 密钥。

## 构建与验证

### 实测记录（2026-12-20，Pixel 5 / AOSP API 35 x86_64 模拟器，AEHD）

- **版本**：`minSdk 35`、`targetSdk 35`、`compileSdk 37.0`；Gradle 9.9.1 / AGP 9.5.2 / Kotlin 2.4.21；
  JDK 21；NDK r30 `30.0.16248370`；CMake 4.4.5。
- **调试构建**：`assembleDebug` **BUILD SUCCESSFUL**；APK 91.6 MB（含 debug 符号、arm64-v8a +
  x86_64 native 库）；`runKtlint` / `runCheckstyle` 通过。
- **R8 正式变体（continuous，debug 签名）**：`assembleContinuous` **BUILD SUCCESSFUL**（8m30s）；
  APK **25.2 MB**，`native-code: arm64-v8a`（无 x86_64）；minSdk 35 / targetSdk 35；
  `zipalign -c -P 16 -v 4` → Verification successful；`libllama_jni.so`（6.62 MB）未压缩存储，
  全部 `PT_LOAD` `Align=0x4000`；`dexdump`/资源表确认 R8/资源压缩后
  `GlassWindowBackgroundDrawable`、`GlassSurfaceDrawable`、`GlassBackdropView`、`LlamaBridge`
  仍保留。**未在真机安装运行此 continuous APK**（本机仅有 x86_64 模拟器；只做静态/打包验证）。
- **JVM 测试**：`testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"` → **31 tests, 0 failures,
  0 errors, 0 skipped**（4 个测试类）。
- **16 KB 页**：
  - `llvm-readelf -l`：`libllama_jni.so` arm64-v8a（6.43 MB）与 x86_64（6.86 MB）全部 4 个
    `PT_LOAD` 的 `Align` 均为 **`0x4000`**；`NEEDED` 仅 `liblog/libm/libdl/libc`。
  - `zipalign -c -P 16 -v 4 app-debug.apk` → Verification successful；APK 内 libs 未压缩存储。
- **AGSL 运行时**：`GlassBackdropView` 动画极光、`GlassWindowBackgroundDrawable` 窗口底、
  `GlassSurfaceDrawable` 工具栏/标签/面板/hero/输入/按钮、`GlassBackdropBlur` 抽屉 blur 均在
  API 35 模拟器实际渲染（含浅色/深色主题）；logcat 无 `RuntimeShader`/SkSL/InflateException 错误。
  （期间发现并修复 Android framework `DrawableInflater` 对 `<drawable class>` 要求 public 无参构造 +
  `inflate(...)` 的问题；并修复深色主题下 Drawable 使用 Application 旧 uiMode 导致表面仍为浅色调色板；
  见 [AGSL 架构文档](AGSL_GLASS_ARCHITECTURE.md) 的运行时修正说明。）
- **Edge-to-Edge / Insets**：主界面状态栏图标位于极光上且 toolbar 不被遮挡；抽屉头部/底部导航项不被
  状态栏/导航栏遮挡；设置页与 AI 设置页内容从状态栏下方开始，底部按钮可滚动到导航栏上方；AI 设置页
  IME insets 由 `systemBars|displayCutout|ime` 处理。
- **预测性返回**：`enableOnBackInvokedCallback=true`；实测抽屉打开时按返回关闭抽屉（不退出
  Activity），以及 AI 设置 → 设置 → 主界面 → 桌面 的返回链（`OnBackPressedDispatcher` 回调 +
  fragment back stack 正常）；设置搜索等回调保持原语义。
- **播放器 UI / 字幕卡**：`SubtitleGlassPreviewActivity` 实机验证：`GlassBackdropView` 移除
  `fitsSystemWindows` 后由 `EdgeToEdgeUtils` 给控制条补 system bars/cutout padding，顶部控件不再压
  状态栏、底部控制条在导航栏之上；AI 字幕卡同时按 bottom inset 上移，位于底部控制条上方不被遮挡
  （截图 `a15-player-caption.png`）。真实 `VideoDetailFragment` 全屏/迷你播放器的系统栏切换与
  bottom sheet peek 由同一 `WindowInsetsControllerCompat`/inset listener 实现，未在联网视频中逐项
  复测（模拟器无网络）。
- **端侧 GGUF**：详见下节 QA 记录（`a15-ai-ondevice-selected.png` / `a15-ai-ondevice-test.png`）。
- **日志检查**：上述主界面/抽屉/设置/AI 设置/播放器预览操作期间无 `FATAL EXCEPTION`、`InflateException`、
  `RuntimeException` 或 SkSL 编译错误；端侧测试期间无崩溃/ANR（详见 `ONDEVICE_LLM.md`）。

### 端侧 GGUF QA 记录

2026-12-20，Pixel 5 / AOSP API 35 x86_64 模拟器（3 GB RAM，**无网络**，debug 包）。模型
`Qwen2.5-0.5B-Instruct-Q4_K_M.gguf`（491,400,032 B = 468.6 MB，GGUF v3，291 tensors；来自
ModelScope，**未打进 APK**）先 push 到 `/sdcard/Download/`。

1. **真实 SAF 导入**：设置页选择 **On-device GGUF** → **Import GGUF model…** → 系统 DocumentsUI
   的 Recent files 中选中该文件。导入 1.8 s 时 UI 仍显示导入中（Import/Delete 禁用），随后摘要
   显示 `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf · 468.6 MB · GGUF v3`；应用私有文件
   `files/gguf-models/Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` = 491,400,032 B。**未用 run-as 直投**。
2. 目标语言选择 **简体中文**；`Context size=2048`、`Inference threads=4`；**Save settings** 成功。
3. **Test connection 成功**：`Connection works: “你好！这是一个 subtitle 转换测试。”`（输入
   `Hello! This is a subtitle translation test.`，21 tokens / 83 bytes，无 retry）。截图见
   `a15-ai-ondevice-selected.png` 与 `a15-ai-ondevice-test.png`。
4. **耗时**（`NewPipeLlama` logcat）：tap ≈12:57:45 → `backend initialised` 12:58:08.848
   （首次 `System.loadLibrary` + 冷路径 ~20–25 s）→ `model loaded ... n_ctx=2048, threads=4/4`
   12:58:18.853（10.0 s）→ `generated 21 token(s), 83 byte(s)` 13:00:44.955（prompt eval + 生成
   146.1 s）→ 成功文案约 13:00:46；**总计 ≈184 s（约 3 分钟）**。原因：模拟器 vCPU 仅暴露
   SSE4.2/f16c（无 AVX/AVX2），x86_64 是 `GGML_NATIVE=OFF` 的 SSE3 baseline；真机 arm64 未在本轮
   实测。推理期间 App RSS ≈900 MB（模型 469 MB + CPU compute buffer 307.5 MiB + 运行开销）。
5. 无崩溃、ANR、`AndroidRuntime FATAL`；导入/测试/保存/删除确认框路径均正常（删除确认框验证后
   Cancel，未执行真实删除）。未覆盖：真实播放器 overlay 内的端侧逐 cue 翻译、生成中取消、
   OOM/无效 GGUF/上下文溢出错误态、连续多批长时间稳定性。详见 `docs/ONDEVICE_LLM.md`。

### 已知限制 / 未覆盖

- 端侧推理为 **CPU-only**（llama.cpp），不含 GPU/NPU 后端；速度取决于机型与模型大小。建议 0.5B–2B
  Q4_K_M；更大模型可能内存不足或很慢。**模拟器上的 Qwen2.5-0.5B 测试句耗时约 3 分钟**（SSE3
  基线、无 AVX；真机 arm64 预期显著更快但本轮未实测），故不适合用该模拟器跑连续长字幕 QA。
  模型是否支持对话模板/指令跟随因文件而异；不支持或输出 JSON 不稳定的模型可能触发解析失败重试后报错。
- 正式 release/continuous 仅 arm64-v8a；本机 **未在真实 arm64 设备上运行**（只静态验证 ELF 对齐），
  x86_64 模拟器验证的是同一份 llama.cpp 源码/接口。真实 16 KB 页物理设备、不同厂商热/省电策略、
  跨窗口 blur、抽屉 blur 在低端机上的帧率需真机复核。
- 端侧 JNI 覆盖加载/生成/取消/错误映射；未实现流式 token 回调（逐 cue 完整返回）。阶段二新增
  推荐模型目录、可续传/校验 SHA-256 的下载器、Hy-MT2 raw-prompt 适配与指标日志；详见
  [STAGE2_PREFETCH_AND_MODELS.md](STAGE2_PREFETCH_AND_MODELS.md)。Hy-MT2 仅在 x86_64 模拟器完成
  单 cue 生成（极慢）；真机 ARM64 仍未验证。
- 阶段二新增整条时间轴预翻译（30/60/120/AUTO 缓冲、暂停续填、seek 重排、持久 Room 缓存、
  上下文/术语表）与直播/失败时的实时降级队列；旧的逐 cue「出现即译」仅作为无时间轴回退保留。
  预翻译的调度器归 Player 所有，Overlay 只渲染，不再因 cue 变化取消在飞推理。阶段一发布说明中
  的「无预取」限制已由阶段二解决，模拟器验证证据与限制见
  [STAGE2_PREFETCH_AND_MODELS.md](STAGE2_PREFETCH_AND_MODELS.md)。
- 模拟器最终 QA 无默认网络（Wi-Fi/蜂窝未启用），未在本次截图里验证 Live feed 实际加载与真实
  YouTube 播放页的字幕 `onCues`；播放器玻璃字幕由 debug 预览 Activity 用真实 `PlayerBinding` +
  真实 `SubtitleTranslationOverlay` + 真实 HTTP/端侧管线验证（`VideoPlayerUi.onCues` 是同一入口）。
- 未用真实 DeepSeek API Key 做线上请求（沿用本地 stub/单测验证）；DeepSeek 路径未做真实计费账号测试。
- `aboutLibraries` 自动许可证清单需在 release 构建后人工核对新增 MIT/第三方条目（llama.cpp 的
  `LICENSE`/`AUTHORS` 已随源码保留；模型许可证由用户导入的模型决定）。

## 参考与许可

- NewPipe 上游：GPL-3.0-or-later；本 fork 同样以 GPL-3.0-or-later 发布。
- llama.cpp：MIT（vendored v1.2.0；见 `app/src/main/cpp/llama.cpp/LICENSE`、`AUTHORS`、`licenses/`）。
- AGSL / `RuntimeShader` / `RenderEffect` / `RenderNode`：Android 平台 API（API 31+，本项目 minSdk 35）。
- 调研与设计参考：[research-ui-subtitles.md](research-ui-subtitles.md)、[Android 15+ 审计](ANDROID15_MODERNIZATION_AUDIT.md)、
  [AGSL 架构](AGSL_GLASS_ARCHITECTURE.md)、[端侧推理](ONDEVICE_LLM.md)、
  [阶段二预翻译与模型适配](STAGE2_PREFETCH_AND_MODELS.md)。
