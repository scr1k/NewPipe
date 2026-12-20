# NewPipe · Liquid Glass + AI 字幕翻译

这是 [TeamNewPipe/NewPipe](https://github.com/TeamNewPipe/NewPipe) 的一个个人定制 fork，维护在
[scr1k/NewPipe](https://github.com/scr1k/NewPipe)。目标是把 NewPipe 做成「液态玻璃（Liquid Glass）」
视觉风格，并加入**只针对已有字幕的 AI 翻译**：不识别语音，不上传音频，不修改视频本身。

> 字幕翻译支持两种后端：**DeepSeek API**（云端）与**本地模型**（Ollama / LM Studio / llama.cpp
> 等 OpenAI 兼容服务）。两者共用同一套字幕管线、缓存与玻璃字幕卡片。
>
> 分支：[`feat/liquid-glass-ai-subtitles`](https://github.com/scr1k/NewPipe/tree/feat/liquid-glass-ai-subtitles)
> · 提交：[`d8d1baa`](https://github.com/scr1k/NewPipe/commit/d8d1baa06fd269f2180fd1052eaeefe4d1ac7f78)

## 特性一览

- **Liquid Glass 视觉系统**
  - 极光渐变窗口底 + 缓慢流动的柔光光晕（`LiquidGlassBackdropView`，遵循系统“移除动画”设置）。
  - 半透明高光描边玻璃工具栏、悬浮胶囊标签栏、玻璃抽屉与深色极光抽屉头。
  - 视频列表 / 频道 / 播放列表 / 评论 / 搜索结果统一为圆角玻璃卡片（保留 ripple 与「新内容」高亮）。
  - 视频详情页信息面板、播放器顶部/底部控制条、AI 字幕设置页、对话框、播放队列面板均为玻璃表面。
  - 浅色（珍珠极光）、深色（午夜极光）、纯黑（沿用午夜极光）三套主题均自动适配。
- **AI 字幕翻译**
  - 只翻译 ExoPlayer 已加载的**文本字幕轨**；不需要语音识别，不触碰音视频数据。
  - DeepSeek API（默认 `deepseek-chat`，可改模型与接口地址），也支持本地 OpenAI 兼容服务。
  - 原文 + 译文双语玻璃字幕卡片；可切换为仅译文；失败时自动保留原文并给出可点按重试的提示。
  - 同一 cue 去重、内存 LRU 缓存（512 条）、切换 cue 时取消旧请求、过期响应隔离、可手动重试。
  - 20 种目标语言，自动识别源语言（由翻译模型判断）。
  - API Key 用 Android Keystore 的 AES-256-GCM 加密后落盘，不写入日志、不进入仓库。
  - 独立的玻璃风格「AI 字幕翻译」设置页，含实时连接测试、字段校验和翻译缓存清理。
- 仅修改 Android app 层；不改变 NewPipe 的服务解析、下载、播放队列与订阅逻辑。

## 截图

以下截图均在 Pixel 5 / AOSP API 35（1080×2340）模拟器上实机采集（2026-12-20，debug 构建）。

### 主界面：浅色与深色

| 浅色主题（Live feed 实测加载） | 深色主题（同一入口，冷启动后） |
|---|---|
| ![浅色主界面](screenshots/01-main-liquid-glass.png) | ![深色主界面](screenshots/01b-main-liquid-glass-dark.png) |

左侧抽屉（玻璃抽屉 + 深色极光头部、圆形选中导航）：

![导航抽屉](screenshots/02-drawer-liquid-glass.png)

### 设置与 AI 字幕翻译设置

![设置列表](screenshots/03-settings-liquid-glass.png)

| 设置页顶部：引擎选择与本地模型表单 | 向下滚动：播放与显示、测试连接成功 |
|---|---|
| ![AI 设置顶部](screenshots/04-ai-settings-local-model.png) | ![AI 设置底部](screenshots/05-ai-settings-actions.png) |

第二张截图中的 `Connection works: “你好！这是一条字幕翻译测试。”` 是 App 内 **Test connection**
按钮通过真实 OkHttp 客户端请求本地 OpenAI 兼容测试服务返回的结果，随后 **Save settings** 也返回成功提示。

### 播放器玻璃字幕卡

![播放器 AI 字幕](screenshots/06-player-ai-translation.png)

> 这张播放器截图由 **仅 debug 构建包含** 的 `SubtitleGlassPreviewActivity` 采集：它 inflate 真实
> `player.xml` / `PlayerBinding`，用真实的 `SubtitleTranslationOverlay` 和真实 OkHttp 客户端向
> 本地 OpenAI 兼容 stub 发请求并显示译文（`Hello, everyone! Welcome back to the channel.` →
> `大家好！欢迎回到频道。`）。画面中的渐变“视频”与标题是 QA 占位内容，不是实际 YouTube 视频；
> 真正播放时 `VideoPlayerUi.onCues` 会把 ExoPlayer 的当前 cue 原样交给同一个 overlay。
> 该预览 Activity 不进入 release 构建，也不随正式应用面向用户暴露。

## 安装与使用

构建产物为 debug APK（`applicationId` 带后缀，可与官方 NewPipe 共存）：

```powershell
# 本机（D 盘环境；不会把 Gradle/Android 缓存写到 C 盘）
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe
.\gradlew.bat --no-daemon -DskipFormatKtlint assembleDebug

# 安装到已连接的模拟器 / 真机
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

通用环境（Linux / macOS 或已配置 Android SDK 的 Windows）：

```bash
cd NewPipe
./gradlew -DskipFormatKtlint assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

> 首次启动后，打开左侧抽屉 → **设置** → **AI 字幕翻译**，完成下面的后端配置。

## 配置 AI 字幕翻译

入口：`设置 → AI 字幕翻译`（位于「外观」与「历史记录」之间）。

也可以不先配置：在播放器控制条上点 **AI 译** 会直接打开该设置页；长按 **AI 译** 或长按字幕卡片也会打开设置页。

### 方案 A：DeepSeek API

1. 在 [DeepSeek 开放平台](https://platform.deepseek.com/) 创建 API Key（通常以 `sk-` 开头）。
2. 打开应用内 `设置 → AI 字幕翻译`，选择 **DeepSeek API**。
3. 填入 API Key；模型默认 `deepseek-chat`，接口地址默认 `https://api.deepseek.com`
   （也接受带 `/v1` 的地址或完整 `/chat/completions` 地址）。
4. 选择目标语言（如「简体中文」），按需关闭「保留原文字幕」。
5. 点 **测试连接**：会使用当前表单（未保存也可）真实请求一句示例文本并显示译文/错误。
6. 点 **保存设置**。回到播放器，在字幕轨中选择任意字幕，点顶部 **AI 译** 即可开启。

DeepSeek 只接受 HTTPS 接口；Key 缺失或无效时会在设置页直接提示，不会向非 HTTPS 地址发送 Key。

### 方案 B：本地模型

本地模型通过 OpenAI 兼容的 `/v1/chat/completions` 接口接入，模型权重和推理都在你自己的机器上。

#### Ollama（推荐，跨平台）

```bash
# 在运行模型的电脑上（模型示例：qwen2.5:7b，可按需换更小/更大的模型）
ollama pull qwen2.5:7b
OLLAMA_HOST=0.0.0.0 ollama serve
```

在应用设置页选择 **本地模型**，填写：

| 使用场景 | 本地接口地址 | 本地模型名称 |
|---|---|---|
| Android 模拟器 → 宿主机 | `http://10.0.2.2:11434/v1` | `qwen2.5:7b` |
| 真机与电脑在同一 Wi-Fi | `http://<电脑局域网IP>:11434/v1` | `qwen2.5:7b` |
| USB 真机 + `adb reverse` | `http://127.0.0.1:11434/v1`（先执行 `adb reverse tcp:11434 tcp:11434`） | `qwen2.5:7b` |
| 直接跑在手机上的本地服务 | `http://127.0.0.1:11434/v1` | 已安装的模型名 |

> 本地接口支持 HTTP 的前提：地址必须是 localhost、`10.0.2.2`、`.local`、回环/私网 IPv4
> （10/8、172.16/12、192.168/16），或 HTTPS 任意主机。其它公网 HTTP 地址会被设置页拒绝，
> 避免 API Key 或字幕被明文发到公网。Android 清单开启了 `usesCleartextTraffic` 以允许本地
> HTTP；DeepSeek 后端在代码中强制 HTTPS。

#### LM Studio / llama.cpp

- **LM Studio**：加载模型 → Developer / Local Server → Start，默认 `http://127.0.0.1:1234/v1`；
  模型名填 LM Studio 中显示的模型标识；模拟器用 `http://10.0.2.2:1234/v1`。
- **llama.cpp server**：`llama-server -m model.gguf --port 8080`，地址
  `http://10.0.2.2:8080/v1`，模型名可填 `local-model`（或服务端要求的名字）。

本地服务若不支持 `response_format: json_object`，客户端会自动去掉该字段重试一次；返回内容允许
被 JSON code fence 或少量前后说明包裹，解析器会尽量提取。仍然不符合要求时会显示
「翻译结果格式异常」并保留原字幕。

## 播放器内交互

- **AI 译 胶囊**（主控制条，位于倍速之后）：仅当当前视频存在文本字幕轨时出现。
  - 点击开启/关闭翻译；开启后胶囊变为青色高亮。
  - 尚未配置时点击会打开设置页；长按总是打开设置页。
- 开启后，ExoPlayer 自带字幕会被替换为底部居中的**玻璃字幕卡片**：
  - 顶部状态：`✦ DeepSeek · 翻译中…` / `✦ 本地模型 · AI 译文`；失败时显示原因并提示「点按重试」。
  - 第一行原文（可在设置中关闭）；第二行青色译文。
  - 字幕出现即请求翻译，新 cue 会取消上一条 cue 的请求；缓存命中时瞬时显示。
  - 失败时保留原文；点按卡片重试当前 cue；长按卡片打开设置。
- 关闭「启用 AI 字幕翻译」或切回无字幕的视频时，自动恢复 ExoPlayer 原生字幕渲染，不破坏原本的
  字幕选择、自动生成字幕标记和 `caption_user_set_key` 持久化逻辑。

## 实现架构

### 数据流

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
                    │ 未命中 → OpenAiCompatibleClient.translate (挂起、可取消)
                    │             └─ DeepSeek / 本地 /v1/chat/completions
                    ▼
              TranslationOutcome
                    │ generation 仍匹配当前 cue 才回写（丢弃过期结果）
                    ▼
        译文上屏 / 错误提示 + 原文兜底 / 点按重试
```

关键点：

- `onCues` 只给**当前时刻活跃的 cue**，不提供未来时间轴。因此本实现是「出现即译」，不在后台
  预取整条字幕文件。好处是完全不依赖字幕格式解析、不额外下载资源；代价是第一条字幕会经历一次
  网络往返延迟，期间显示原文与「翻译中…」。
- 网络调用由 Kotlin 协程 + OkHttp 异步 `enqueue` 驱动；每次新 cue/设置变化递增 `generation` 并
  取消上一请求（取消协程会取消底层 OkHttp `Call`）。回调只在 `generation` 匹配时写 UI。
- 请求不阻塞主线程；UI 写入统一在 `Dispatchers.Main.immediate`。
- 缓存键 = `provider | endpoint | model | targetLanguage | normalizedText`。不缓存 API Key、
  原始响应或错误；仅进程内有效，可在设置页手动清除。
- 请求提示词明确把字幕文本标注为**不可信数据**，要求模型不要执行字幕中出现的指令。
- 输出要求为 `{"translations":[{"id":0,"text":"..."}]}`，并检查 id 完整性、重复、截断
  （`finish_reason == "length"`）、非字符串/非法 JSON。支持无包装数组与 id→text 映射等兼容回退。
- 失败分类：未配置、URL 非法、Key 缺失、模型缺失、401/403、402 余额不足、429 频率限制、
  超时、网络、5xx、400/422 请求被拒、格式异常、未知。所有提示均本地化且不含请求细节。
- DeepSeek 发送 `response_format={"type":"json_object"}`；本地服务若以 400/422 拒绝该字段，
  自动去掉它重试一次。

### 文件结构（新增/主要修改）

| 路径 | 作用 |
|---|---|
| `app/src/main/java/org/schabi/newpipe/subtitle/SubtitleTranslationModels.kt` | 配置、语言列表、Provider、错误分类、URL/私网校验、endpoint 归一化 |
| `.../subtitle/SubtitleTranslationProtocol.kt` | OpenAI chat-completions 请求构造、内容提取、健壮 JSON 解析 |
| `.../subtitle/SubtitleTranslationClient.kt` | OkHttp 异步客户端、超时/取消、HTTP 错误映射、JSON 模式回退 |
| `.../subtitle/SubtitleTranslationService.kt` | 去重、候选缺失计算、LRU 缓存、连接测试、统一 outcome |
| `.../subtitle/SubtitleTranslationPreferences.kt` | SharedPreferences 读写、默认值、打开设置页 |
| `.../subtitle/SubtitleSecretStore.kt` | Android Keystore AES-256-GCM 加解密 API Key |
| `.../subtitle/SubtitleTranslationMessages.kt` | 错误/状态本地化映射 |
| `.../subtitle/SubtitleTranslationOverlay.kt` | 播放器内全部翻译交互：开关、卡片、状态、重试、取消、偏好监听 |
| `.../settings/SubtitleTranslationSettingsActivity.kt` | 玻璃风格设置页：表单、校验、语言选择、测试连接、清缓存 |
| `.../views/LiquidGlassBackdropView.kt` | 缓慢流动的极光光晕（可被系统移除动画关闭） |
| `.../App.kt` | 冷启动时在首个 Activity 之前应用用户选择的日夜模式，确保深色主题的 night 资源生效 |
| `app/src/main/res/layout/activity_subtitle_translation_settings.xml` | AI 字幕翻译设置页布局 |
| `app/src/main/res/values/strings_glass.xml`、`values-zh-rCN/strings_glass.xml` | 新界面英文默认 + 简体中文文案 |
| `app/src/main/res/drawable*/bg_glass_*.xml` | 浅/深色玻璃窗口、面板、列表卡、工具栏、输入框、按钮、字幕卡等 |
| `.../styles_glass.xml`、`.../styles.xml`、`.../colors.xml`、`.../values-night/colors.xml` | 玻璃主题 token、主题与 alertDialog 样式 |
| `.../VideoPlayerUi.java`、`player.xml` | 将 onCues / onTextTracksChanged / destroy 接到覆盖层；新增 AI 胶囊与玻璃字幕卡 |
| `.../MainFragment.java`、`fragment_main.xml`、`fragment_channel.xml` | 悬浮玻璃标签栏（XML 与运行时覆盖同步修改） |
| `.../FeedFragment.kt` | 新内容高亮改用玻璃虚线边框 drawable，保持默认玻璃卡片 |
| `.../MainSettingsFragment.java`、`main_settings.xml`、`AndroidManifest.xml` | 设置入口、Activity 注册 |
| `app/src/test/java/org/schabi/newpipe/subtitle/*` | 协议、配置校验、真实 HTTP 往返、缓存、错误映射测试 |
| `app/src/debug/java/org/schabi/newpipe/debug/SubtitleGlassPreviewActivity.kt` | 仅 debug：QA 预览宿主（真实 PlayerBinding + overlay + 本地 stub），用于截图/联调 |

### 测试

新增三组 JVM 单元测试（不依赖模拟器/真实 API Key）：

- `SubtitleTranslationProtocolTest`：请求体结构、JSON 模式、code fence/前缀/裸数组/id 映射解析、
  id 缺失/重复/畸形拒绝、截断响应拒绝、默认目标语言。
- `SubtitleTranslationConfigTest`：DeepSeek 强 HTTPS/Key/模型校验；本地 HTTP 仅限私网主机；
  endpoint 归一化；cue 文本归一化。
- `SubtitleTranslationServiceTest`：用 `ServerSocket` 启本地伪 OpenAI 服务，验证真实 OkHttp
  往返、Authorization、去重/缓存/强制刷新、JSON 模式 400 回退、401/402/422/429/5xx 分类、
  畸形输出、缺失 cue、测试连接绕过 enabled、非法配置零网络请求。

运行：

```powershell
Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass -Force
. D:\NEWPIPE\build-env.ps1
Set-Location D:\NEWPIPE\NewPipe
.\gradlew.bat --no-daemon -DskipFormatKtlint testDebugUnitTest
```

## 液态玻璃视觉系统

### 设计原则

1. **光在玻璃后面流动**：窗口底为多层径向/线性渐变的极光；主界面与 AI 设置页额外叠一层极慢的
   柔光 blob 动画。没有使用昂贵的逐帧模糊或整屏截图，低端机与省电模式仍可用。
2. **玻璃有边与有高光**：每个玻璃表面是半透明渐变 + 1dp 高光描边 + 22–28dp 大圆角；
   强调交互（AI 胶囊激活/选中导航）用青色/蓝色填充与更亮描边。
3. **不牺牲阅读**：正文仍跟随 AppCompat DayNight 文字色；玻璃卡片后是浅色或深色极光，
   深/浅两种主题都保持高对比。播放器（视频画面之上）固定使用深色玻璃，不随浅色主题变白。
4. **不覆盖功能**：保留 NewPipe 原有服务色语义、图标、文案、无障碍与现有交互路径；
   主题通过 DayNight 资源切换，Light/Dark/Black 三套主题复用同一套 `glass_*` token。

### 覆盖范围

- **窗口与主界面**：`bg_glass_window`（浅/深）→ 极光底；`LiquidGlassBackdropView` 在内容下方；
  玻璃工具栏；玻璃悬浮标签；玻璃抽屉（`NavigationView` 圆角选中胶囊 + 高亮色 selector）。
- **列表**：`list_stream_item/card/grid`、channel/playlist 的 item/card/grid、评论项、频道与
  播放列表项均为 `bg_glass_list_item`（ripple + 渐变 + 描边 + 外间距）；`FeedFragment` 新内容
  高亮使用 `bg_glass_list_item_new`（玻璃 + 青蓝虚线描边）。
- **视频详情**：信息头/操作区套玻璃面板；底部胶囊标签栏；缩略图保留沉浸式黑底；overlay 保持
  可读性。竖向与 `layout-large-land` 双布局同步。
- **播放器**：顶部/底部控制条渐变玻璃；队列面板换成 `bg_glass_queue`；AI 胶囊与字幕卡片固定
  深色玻璃；保留亮度/音量 scrim、全屏/旋转逻辑与原有 ExoPlayer 控件行为。
- **设置**：设置列表放在大玻璃面板内；分类头去掉实色条；新增 AI 字幕翻译设置页（极光背景 +
  hero 卡片 + 玻璃表单卡 + 渐变主按钮/玻璃次按钮）。
- **对话框**：Light/Dark/Black 的 dialog 主题、`alertDialogTheme` 与默认 AlertDialog 使用
  圆角玻璃窗口底（`bg_glass_dialog`）；带 `windowLightStatusBar` 适配。
- **系统栏**：`statusBarColor` 随浅/深主题映射到极光顶部同色系；`showSystemUi` 不再把状态栏
  恢复成服务品牌色。

### 为什么不做整屏实时模糊

Android 的原生背景模糊只在 Android 12+ 且设备/窗口允许时可用；NewPipe 的 `minSdk` 为 23，
播放器还使用独立的 `SurfaceView`（整屏 `RenderEffect` 无法模糊视频画面且可能产生黑块）。
本项目选择在**低于 12 的设备也一致**的方案：极光渐变 + 半透明渐变玻璃 + 高光描边 + 轻量柔光动画。
这符合 Liquid Glass 的光感与层次，同时避免对列表逐项模糊的性能/兼容性代价。

## 隐私、安全与数据边界

- **不采集语音/音频**；不申请麦克风权限；不保存视频音频。仅字幕文本进入翻译请求。
- **只发文本**：字幕文本与目标语言、模型名称发往你配置的服务（DeepSeek 官方域名或你的本地
  服务）。字幕中如含个人信息，请自行评估是否使用本地模型。
- **API Key**：保存前用 Android Keystore 中不可导出的 AES-256-GCM 密钥加密；`SharedPreferences`
  中只有 Base64(IV + 密文)。设备恢复后若 Keystore 密钥丢失，会安全地返回空值而非崩溃；重新输入即可。
  API Key 不写入日志、不进入崩溃报告、不进入 Git。
- **传输约束**：DeepSeek 强制 HTTPS；本地后端允许 HTTPS 任意主机，HTTP 仅允许回环、模拟器宿主、
  `.local` 和 RFC1918 私网 IPv4。公网 HTTP 在设置页校验阶段即拒绝。
- **提示注入**：系统提示明确要求把字幕当作不可信数据且不得执行字幕里的指令；输入以 JSON 数组
  承载而不是拼进指令模板。
- **清除数据**：设置页「清除翻译缓存」会清空进程内 LRU；卸载应用或清除应用数据会同时移除
  设置与 Keystore 加密的 Key（卸载时系统清除 Keystore 条目）。

## 构建与验证

- 基线：`TeamNewPipe/NewPipe` `dev` @ `d7c503642a919a7c1575d0d981384d32ab1bc750`（2026-12-19）。
- 工具链：JDK 21、Gradle 9.9.1、AGP 9.5.2、compileSdk `37.0`、minSdk 23、targetSdk 35。
- 本机全部新缓存 / SDK 在 `D:\NEWPIPE`：`tools/android-sdk`、`.gradle`、`.android`、`.tmp`；
  未向 C 盘安装 SDK 或 Gradle 依赖（仅工具原有少量状态与 0 字节目录残留）。

验证结果：

| 项 | 结果 |
|---|---|
| `assembleDebug -DskipFormatKtlint` | **BUILD SUCCESSFUL**；`runKtlint`、`runCheckstyle`、`checkDependenciesOrder`、资源链接、Kotlin/Java 编译、打包全部通过 |
| 单元测试（`testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"`） | **22 / 22 通过**（Config 5、Protocol 9、Service 8），0 failures / 0 errors |
| APK | `app/build/outputs/apk/debug/app-debug.apk`，40,357,360 bytes，SHA-256 `8965d42a6d32df58ac5dec918c4c5aca9f02926431cbc1ccf0c14dda014f54cf`；另有便于下载的副本 `D:\NEWPIPE\dist\NewPipe-LiquidGlass-AI-debug.apk` |
| 安装 / 启动 | API 35 AOSP x86_64 模拟器（AEHD 2.2 加速）`adb install -r` 成功；主界面真实加载 YouTube Live feed，无 FATAL EXCEPTION；抽屉、设置、AI 设置全部可正常打开 |
| AI 设置页 | 本地后端 + 本地 OpenAI 兼容 stub：**Test connection** 成功返回中文译文，**Save settings** 成功；真实请求成功经过应用内 OkHttp 客户端、设置校验、缓存与结果解析 |
| 播放器覆盖层 | debug QA 预览中真实 `SubtitleTranslationOverlay` 收到 cue → 请求本地 stub → 显示「Local model · AI translation」、原文、`大家好！欢迎回到频道。`；真实 AI 胶囊可见并处于激活态 |
| 深色主题 | 通过 `App.onCreate` 预应用日夜模式修复了「系统为浅色 + 用户选深色」冷启动时文字白、背景浅的问题；修复后冷启动与切换系统深浅色均显示正确的深色极光、白色文字与深色玻璃卡 |
| 真实 DeepSeek 账户调用 | **未执行**（没有可用的 DeepSeek Key）；DeepSeek 的请求格式、Authorization、JSON 模式、401/402/422/429/5xx 错误映射由本地真实 HTTP 测试覆盖，仍需用户填入自己的 Key 后实际验证一次 |
| 真实带字幕视频的 ExoPlayer `onCues` | **未在本次模拟器验证中完成**；覆盖层入口已在 `VideoPlayerUi` 接好并通过真实 overlay 直调验证。建议首次使用选一个有英文字幕的视频点 **AI** 确认播放器字幕轨回调 |

构建日志：`D:\NEWPIPE\.tmp\build-debug.log`；单测日志：`D:\NEWPIPE\.tmp\test-debug.log`。
环境脚本：`D:\NEWPIPE\build-env.ps1`（仅本机 D 盘路径，不在仓库内）。

详细记录见本文件末尾「验证记录」。

## 已知限制

- 仅支持**视频已有的文本字幕轨**；硬编码在画面里的字幕、图片字幕无法翻译。
- 由于 `onCues` 只给当前 cue，首次显示存在网络往返延迟（通常 DeepSeek 0.5–3 秒；本地模型取决
  于模型与硬件）。已显示原文并标注「翻译中…」，不会空白。
- 自定义玻璃字幕卡固定底部居中，不继承原字幕的顶部/中部定位；多行/最多 4 行会按可用宽度截断。
- 翻译质量取决于所选模型与提示词；长字幕可能被截断或不够口语化。原文始终可保留以便核对。
- 本地后端是 **OpenAI 兼容服务**（Ollama、LM Studio、llama.cpp），不内置模型文件；需自行准备
  模型与推理服务。可运行在手机本地、局域网电脑或经 `adb reverse` 的 USB 主机。
- Android 模拟器若没有硬件虚拟化会非常慢；本项目只在 API 35 AOSP 镜像上做最终安装冒烟，不保证
  所有 OEM 的实时字幕行为。
- 剪切/旋转/换视频时依赖 ExoPlayer 重新派发 `onCues`；若某设备在切换瞬间不派发，翻译卡片可能
  延迟到下一条 cue 才出现。
- 仅新增英文与简体中文界面文案；其余语言回退英文。

## 调研与设计参考

- 基线代码的 UI/字幕调研报告（精确行号、完整页面矩阵、风险清单）：
  [research-ui-subtitles.md](research-ui-subtitles.md)
- 新增设置页：`app/src/main/java/org/schabi/newpipe/settings/SubtitleTranslationSettingsActivity.kt`
- 翻译引擎：`app/src/main/java/org/schabi/newpipe/subtitle/`
- 播放器覆盖层：`app/src/main/java/org/schabi/newpipe/subtitle/SubtitleTranslationOverlay.kt`
- 极光视图：`app/src/main/java/org/schabi/newpipe/views/LiquidGlassBackdropView.kt`
- 单元测试：`app/src/test/java/org/schabi/newpipe/subtitle/`

## 许可证与致谢

本项目是 NewPipe 的非官方 fork，沿用上游 **GPL-3.0-or-later**。NewPipe 是 NewPipe e.V. 的注册
商标；本 fork 不使用官方签名，不发布到 Google Play，也不代表上游立场。

- 上游：<https://github.com/TeamNewPipe/NewPipe>
- 本 fork：<https://github.com/scr1k/NewPipe>
- 设计/实现：2026 年 NewPipe contributors（本 fork 修改）

## 验证记录

采集时间：2026-12-20（Asia/Shanghai）。工作树基线：`d7c503642a919a7c1575d0d981384d32ab1bc750`。

### 构建与测试

- 最终 `assembleDebug -DskipFormatKtlint`：**BUILD SUCCESSFUL**；Kotlin/Java 编译、KSP/KAPT、
  DataBinding、AAPT 资源链接、`runKtlint`、`runCheckstyle`、`checkDependenciesOrder`、打包全部通过。
- `testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"`：**22 tests / 0 failures / 0 errors**
  （Config 5、Protocol 9、Service 8）。Service 测试使用真实 loopback `ServerSocket` 伪 OpenAI 服务
  走真实 OkHttp 请求，不是 mock HTTP 客户端。
- 最终 APK：`app/build/outputs/apk/debug/app-debug.apk`（40,357,360 bytes，SHA-256
  `8965d42a6d32df58ac5dec918c4c5aca9f02926431cbc1ccf0c14dda014f54cf`）。
  debug 包名 `org.schabi.newpipe.debug.featliquidglassaisubtitles`，versionName `0.29.3`，
  minSdk 23 / targetSdk 35 / compileSdk 37.0，debug 签名；可与官方 NewPipe 共存。
- 首轮构建曾遇到并修复：
  - `runKtlint` 29 处格式问题 → 运行 `:app:formatKtlint`。
  - `runCheckstyle` 2 处未用 `ThemeHelper` import → 删除。
  - Kotlin `object` 方法 Java 侧不可静态调用 → `SubtitleTranslationPreferences` 加 `@JvmStatic`。
  - debug 预览使用了 legacy ExoPlayer 中不存在的 `Cue.Builder#setStartTime` → 移除。
  - 本机 Gradle 首次下载 `kotlin-compiler-embeddable` 经本地代理极慢 → 直连 Maven 并手工放入
    `D:\NEWPIPE\.gradle\local-repo`；构建机上的 `buildSrc/build.gradle.kts` 临时加过本地仓库行，
    **提交前已回滚**，最终提交不包含任何本机路径或构建环境改动。

### 模拟器实测

- 环境：Pixel 5 AVD `newpipe_glass`，AOSP API 35 x86_64，1080×2340 @ 440dpi；Windows 11 上安装
  Google AEHD 2.2 硬件加速驱动（`emulator -accel-check`：`AEHD (version 2.2) is installed and usable.`）。
- `adb install -r` 成功；首启请求通知权限，允许后 Live feed 真实加载到视频缩略图/标题（网络可达）。
- 浅色主界面、深色主界面、抽屉、设置列表、AI 设置页顶部/底部均实机截图，见[截图](#截图)。
- AI 设置页（本地后端）：
  - 表单显示已保存的本地 endpoint `http://127.0.0.1:18080/v1`、模型 `qa-fake-qwen`、目标 `简体中文`。
  - 点击 **Test connection** → 请求经 `adb reverse tcp:18080 tcp:18080` 命中宿主机 OpenAI 兼容 stub
    → 状态栏显示 `Connection works: “你好！这是一条字幕翻译测试。”`（截图 05）。
  - 点击 **Save settings** → 状态显示 `Settings saved. Pick a subtitle track in the player and tap AI.`；
    设置写入独立 `subtitle_translation_preferences` SharedPreferences。
- 播放器玻璃字幕（debug QA 预览）：
  - 真实 `SubtitleTranslationOverlay` + `PlayerBinding` + `SubtitleTranslationService` 向本地 stub
    发出 `POST /v1/chat/completions`（`model=qa-fake-qwen`，1307 bytes JSON request），650ms 延迟后
    显示英文原文与 `大家好！欢迎回到频道。`；AI 胶囊为激活态；截图 06。
  - QA 宿主机 stub 脚本位于仓库外 `D:\NEWPIPE\qa\fake-local-model-server.js`；请求日志
    `D:\NEWPIPE\.tmp\fake-local-model.log`。stub 只用于验证协议与 UI，不代表真实模型质量。
- 深色主题回归：
  - 发现「系统浅色 + 用户选择 Dark」冷启动时，`values-night` 资源未在首个 Activity 生效：白色文字
    落在浅色极光底上。修复：`App.onCreate` 中、首个 Activity 创建前调用
    `ThemeHelper.setDayNightMode(this)`。
  - 修复后：把 `theme=dark_theme` 写入偏好、系统夜间模式关闭、冷启动 → 正确显示深色极光、白色
    文字、深色玻璃卡（截图 01b）；把系统夜间模式在 yes/no 之间切换时应用保持深色；改回
    `light_theme` 冷启动 → 正确浅色主题（截图 01）。

### 本次未覆盖 / 建议真机复核

1. **真实 DeepSeek API Key**：没有可用 Key，因此未向 `api.deepseek.com` 发起真实计费请求。
   请求格式、鉴权头、JSON 响应解析、截断/畸形处理与 HTTP 错误分类均由本地真实 HTTP 测试覆盖；
   请在设置页填入自己的 Key 后点一次 **Test connection**。
   本次也未在 UI 中输入并保存真实 DeepSeek Key，因此 Android Keystore 加密保存/读取路径尚未做
   设备级实测（代码使用 AES-256-GCM，不写入日志）。
2. **真实带字幕视频的 `TextRenderer.onCues` 路径**：已把 `VideoPlayerUi.onCues`、
   `onTextTracksChanged`、`destroy` 接到 overlay 并通过编译；overlay 本身在 QA 预览中用真实
   `Cue` 直调验证。本次没有在模拟器里完成「打开一个带英文字幕的视频 → 选择字幕 → AI 译」的
   端到端操作。首次真机使用时请确认这一点；若字幕出现但 AI 胶囊不显示，请反馈 `onTextTracksChanged`
   的可用字幕轨信息。
3. 真实本地模型（Ollama/LM Studio/llama.cpp）仅验证了 OpenAI 兼容 stub 协议的请求与响应形状；
   未下载/运行真实模型权重（本项目不打包权重）。
4. 未在 release/continuous 构建（R8）下验证；APK 是 debug 构建。
