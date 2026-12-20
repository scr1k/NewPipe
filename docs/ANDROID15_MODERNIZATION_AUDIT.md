# NewPipe Android 15+ 现代化审计（minSdk 35）

- 对象：本仓库 `NewPipe/`（本机工作区 `D:\NEWPIPE\NewPipe`），分支 `feat/liquid-glass-ai-subtitles`，**基线 HEAD `c5bf0502d1bb03f67ecec7b8f725232373013d32`**。
- 性质：只读静态审计；未运行 Gradle。报告行号默认是 **HEAD `c5bf050`** 的行号；app 的 Java/Kotlin 在审计时未被本地改动，因此与工作树一致。
- 并发改动说明：审计期间 lead 已把 `minSdk` 改为 35、删除 v35 edge-to-edge opt-out、合并 `values-v27/v29/v35`、`drawable-v23*`、`mipmap-anydpi-v26`、`values-night/styles.xml`，并简化 `shared` 的 4 个 `Android*Actions` 与 `NotificationUtil/NotificationPlayerUi/MediaSessionPlayerUi`。这些在 §1、§4、§5 中标注为 **「已处理（工作树）」**；其行号可能与 HEAD 不同，其余条目行号仍为 HEAD。若再变，以 `git diff` 为准。
- 依据：静态 grep/读码 + 官方行为变更文档（§9 引用）。未编译、未真机验证的结论标注「需验证」。

---

## 实施状态（2026-12-20 收尾，基于工作树实测）

本审计是改造前的静态基线；下列建议已在同一工作树落地并经过构建/模拟器验证，完整验证命令与结果见
[LIQUID_GLASS_AI_SUBTITLES.md](LIQUID_GLASS_AI_SUBTITLES.md) 的「构建与验证」：

- **版本/资源（§1、§7）**：minSdk 35；`values-v27/v29/v35`、`drawable-v23*`、
  `mipmap-anydpi-v26`、`values-night/styles.xml` 已合并/删除；`windowOptOutEdgeToEdgeEnforcement` 删除；
  `mipmap-*/ic_launcher.png`、`glass_status_bar` 色值、旧 `LiquidGlassBackdropView` 已删除。
- **SDK 分支/废弃 API（§2、§3）**：`SDK_INT` 从 66 处降到 1 处（仅 `ErrorActivity` 展示用字符串）；
  `@RequiresApi/@TargetApi` 清零；`showApi23RequirementDialog` 与 41 个语言文件的
  `api23_requirement_dialog_*` 已删；`DeviceUtils` 旧 TV 黑名单/R- 回退、通知槽旧分支、SAF 旧分支、
  `YoutubeHttpDataSource.maybeTerminateInputStream`、`NewPipeRecyclerView.tryFocusFinder`、
  `Localization` 旧计数回退等已删/简化。`NotificationSlot` 只保留第 4/5 个可配通知动作（Android 13+
  行为）。**保留**：无 SDK 条件的设备名黑名单、SettingMigrations/Localization 数据迁移、AndroidX
  compat helper（`WindowInsetsCompat`/`NotificationCompat`/`ServiceCompat`…）、`ErrorActivity` 版本展示。
- **Edge-to-Edge/Insets/预测性返回（§4、§5）**：`EdgeToEdgeUtils` + `WindowInsetsCompat` 应用到
  Main/Settings/SubtitleTranslationSettings/Download/Error/ReCaptcha/PlayQueue/FilePicker、player 控制条、
  VideoDetail bottom sheet 与 mini player；`WindowInsetsControllerCompat` 替换旧 system UI flags；
  manifest 开启 `enableOnBackInvokedCallback`；全部 Activity 的旧 `onBackPressed()` 迁移到
  `OnBackPressedDispatcher`（含 BackPressable/抽屉/搜索/back stack 语义）。
- **依赖（§6）**：core library desugaring 已删（minSdk 35 原生 API 足够）；`localbroadcastmanager`、
  `viewpager2`、重复的旧 LeakCanary、app 的 `coil-compose` 已删；app 改用 `io.coil-kt.coil3:coil`
  （`SingletonImageLoader` 所在 artifact，由 `coil-compose` 传递依赖改为显式声明）；`cardview` 暂保留
  （7 个 layout 仍用 `androidx.cardview.widget.CardView`，可后续迁 `MaterialCardView`）。
  `navigation3/webkit/work` 的过时 minSdk 24 注释已删。
- **未纳入本轮**：`dataSync` 前台服务的 `onTimeout` 回调、`StoredFileHelper` 非 SAF 旧大分支、
  `DownloadSettingsFragment`/`NewPipeSettings.saveDefault*` 的不可达旧分支、`cardview → MaterialCardView`、
  `ErrorActivity` 评论框 IME（其 manifest 无 `adjustResize`）；已在 §8 标注为后续事项。
- **新增能力**：AGSL 玻璃（见 [AGSL_GLASS_ARCHITECTURE.md](AGSL_GLASS_ARCHITECTURE.md)）与端侧
  llama.cpp GGUF 推理（见 [ONDEVICE_LLM.md](ONDEVICE_LLM.md)）。

> 下文的逐文件行号与「未处理」状态为**审计时基线**记录，供追溯；实际状态以上述清单和当前 `git diff`
> 为准。特别是 §5 的「本轮先不加重写」建议已被更彻底的 `OnBackPressedDispatcher` 迁移取代。

---

## 0. 一页结论（TL;DR）

1. **minSdk 35 直接消掉 66 处 `Build.VERSION.SDK_INT` 中绝大多数**：app 59 处 + shared 7 处（shared 已由 lead 简化）。按「恒真/恒假」可分为 40+ 处可删/可简化；**没有 >= 36 的判断**（最高到 `TIRAMISU`=33）；未来新增的 `>= 36`/`>= 37` 判断在 minSdk 35 下**必须保留**（仍有 API 35 设备）。
2. **最值钱的删除**：`MainActivity.showApi23RequirementDialog()`（Android 5 淘汰弹窗，永远 early-return）；`NewPipeSettings.useStorageAccessFramework()` 恒 true 的整条 <Q 兼容链；`NotificationUtil`/`MediaSessionPlayerUi` 的 <33 通知槽兼容（lead 已做一部分）；`DeviceUtils` 的 6 台旧设备黑名单 + R- fallback；`ShareUtils` 3 个旧分支；`YoutubeHttpDataSource.maybeTerminateInputStream`（只服务 API 19/20）；`NewPipeRecyclerView.tryFocusFinder`（仅 <P）。
3. **最大真实风险不是删分支，而是 edge-to-edge**：lead 删掉 `windowOptOutEdgeToEdgeEnforcement` 后，targetSdk 35 在 Android 15 上强制 edge-to-edge。当前 `statusBarColor`（`styles.xml` 的 `@color/glass_status_bar`）在 Android 15 上**无效果**，而 `activity_main`/`toolbar_layout`/`settings_layout`/`PlayQueueActivity`/新 `SubtitleTranslationSettingsActivity` **没有系统栏 insets 处理**，会画到状态栏/导航栏下；同时 `setSystemUiVisibility`/`setStatusBarColor`/`setNavigationBarColor`/`layoutInDisplayCutoutMode` 都是已废弃 API。这是本轮必须处理（或显式登记为已知缺陷）的第一优先级。
4. **返回键**：全仓 0 处 `OnBackPressedDispatcher`/`enableOnBackInvokedCallback`；`onBackPressed()` 重写 7 个 Activity/Fragment + 2 个 Dialog + 2 处调用。targetSdk 35 未 opt-in 预测性返回时仍走 legacy（所以现在不炸）；Android 15 已取消预测性返回开发者开关、**Android 16 target 36 起预测性返回默认开启**且 `windowOptOutEdgeToEdgeEnforcement` 失效。建议作为 targetSdk 36 的前置迁移项，本轮可只登记方案。
5. **依赖**：desugaring（`isCoreLibraryDesugaringEnabled` + `desugar_jdk_libs_nio 2.1.5`）在 minSdk 35 下可删（所有用到的 Java 8–11 API 均已原生：`java.time`/`java.nio.file` API 26、`List.of/Map.of/Set.of` API 30、`String.isBlank`/`Collectors.toUnmodifiable*`/`Objects.requireNonNullElse` API 33；`record` 由 D8 语言 desugar 处理）。另可删未使用的 `localbroadcastmanager`、`viewpager2`、app 的 `coil-compose`、重复的 LeakCanary 家族之一；`cardview` 可迁 `MaterialCardView` 后删；`navigation3/webkit/work` 的 “new versions require minSdk 24” 版本上限注释可解除。`androidx.media`、ExoPlayer 2.19.1、stetho(debug)、statesaver、RxJava 栈不因 minSdk 35 可删。
6. **Android 15 其他**：`dataSync` 前台服务有 **6h/24h 超时**（`Service.onTimeout`），`FeedLoadService`/`DownloadManagerService`/`RouterActivity$FetcherService`/WorkManager 的 `SystemForegroundService` 均声明 `dataSync`；当前无 `onTimeout` 重写 → 超时后系统默认停服务，建议补 `onTimeout` 清理。`usesCleartextTraffic="true"`（manifest:40）与本地 HTTP 翻译后端的取舍需登记安全评审。无 `jniLibs/*.so`，但 `androidx.sqlite:sqlite-bundled` 等 AAR 可能带 native，需对最终 APK 验证 16 KB page size 对齐。
7. **资源**：lead 的 4 组合并正确（原 `Base.V27/V29/V35` 无外部引用；v23 splash 的 80dp 版本才是被选中的；anydpi 自适应图标覆盖 35，manifest 只用 `@mipmap/ic_launcher`）；**必须保留** `values-night/*`（含新玻璃深色配色）、`drawable-night/*`（12 个玻璃/夜色 drawable）、density/locale/land/sw600dp/w820dp 资源；`mipmap-*/ic_launcher.png` 旧 legacy 图标可删（`ic_launcher_foreground.png`、`newpipe_tv_banner.png` 保留）。

---

## 1. 构建配置与版本现状

| 项 | 现状 | 说明 |
|---|---|---|
| minSdk | `buildSrc/src/main/kotlin/ProjectConfig.kt:8` `NEWPIPE_VERSION_SDK_MIN`（HEAD 23 → 工作树 35） | app `app/build.gradle.kts:45-47` 与 shared `shared/build.gradle.kts:56-58` **共用同一常量** → shared 的 Android target 同步 35；desktopApp 是 JVM，不受影响 |
| targetSdk | `ProjectConfig.kt:9` = 35 | 仍是 35，所以：Android 15 的 edge-to-edge 强制生效；预测性返回默认 **未** opt-in（target 36 才默认开启） |
| compileSdk | `ProjectConfig.kt:6-7` = 37.0 | 可编译 API 36/37，但运行时仍可能跑在 API 35 → **`>= 36` 的 guard 必须保留** |
| AGP / Gradle | `gradle/libs.versions.toml:10` = 9.5.2；wrapper 9.9.1 | — |
| Java | toolchain 21（app:31 / shared:36）；app `compileOptions` 未显式 `sourceCompatibility` | `record` 已在 `PlayerHelper.java:529` 使用；由 AGP/D8 语言 desugar 处理，不依赖 coreLibraryDesugaring |
| edge-to-edge opt-out | HEAD `values-v35/styles.xml:6` `windowOptOutEdgeToEdgeEnforcement=true`；**工作树已删除并合并 styles** | 下一步必须补 insets（§4） |
| shared Android 目标 | `shared/build.gradle.kts:49-58`（android{} 块，minSdk 35） | shared AndroidManifest 只有 `ComposeActivity`；其 Compose 页面目前仅 About/设置远期迁移 |

> 注意：`buildSrc/build.gradle.kts` 里 lead 曾在**构建期间临时**加入本机 D 盘本地仓库种子用于引导构建；
> 该行已在最终提交前还原（`git diff buildSrc/build.gradle.kts` 只有 `ProjectConfig.kt` 的版本变更），
> 未进入提交。

---

## 2. SDK_INT / @RequiresApi / 旧 API 分支完整清单（分类：可删 / 可简化 / 必须保留）

统计：`app/src/main` **59** 处（`Build.VERSION.SDK_INT` 58 + `Util.SDK_INT` 1），`shared/src/androidMain` **7** 处（已由 lead 简化）。`@RequiresApi` 3 处（`SimpleWindowCallback.kt:26,31`、`FocusOverlayView.java:272`）。无 `@TargetApi`、无 `tools:targetApi`、无 `BuildCompat.isAtLeast*`。

图例：**删** = 整段不可达可删除；**简** = 去掉恒真/恒假 if、保留唯一分支（通常仍要改相邻 import）；**留** = 与 SDK 版本无关的必须保留；**已** = lead 工作树已处理。

### 2.1 `DeviceUtils.java`（10 处，全部可删/简）

| 行 | 现状 | 建议 |
|---|---|---|
| 55-56 `HI3798MV200` | `SDK_INT == 24 && DEVICE…` | **删常量 + `shouldSupportMediaTunneling()` (:337-349) 中该项**（min 35 永假） |
| 61-62 `CVT_MT5886_EU_1G` | `== 24` | 删（同上） |
| 67-68 `REALTEKATV` | `== 25` | 删（同上） |
| 73-74 `PH7M_EU_5596` | `SDK_INT >= 26 && DEVICE…` | **简**：`>=26` 恒真，保留 `Build.DEVICE.equals("PH7M_EU_5596")`（该设备可跑 35） |
| 79-80 `QM16XE_U` | `== 23` | 删（min 35 不可安装；该设备无法运行） |
| 86-87 `BRAVIA_VH1`、94-95 `BRAVIA_VH2` | `== 29` | 删（同上） |
| 162-169 `isTv()` | `if (SDK_INT >= N)` | **简**：去 if，恒执行电池缺失判断（API 24+ `getSystemService(BatteryManager.class)` 已可用） |
| 299-301 `isInMultiWindow()` | `SDK_INT >= N && activity.isInMultiWindowMode()` | **简**：`return activity.isInMultiWindowMode();`（callers VDF:1336,1359,2028 不用改；也可后续内联删 helper） |
| 310-322 `getWindowHeight()` | `if (SDK_INT >= R) … else getDefaultDisplay().getSize()` | **简**：只留 R+ `getCurrentWindowMetrics()` 分支；删 `else`（其中 `getDefaultDisplay` 已废弃）与 `android.graphics.Point` import（:10） |

**必须保留**：`BRAVIA_ATV2`(:102)、`BRAVIA_ATV3_4K`(:110)、`TX_50JXW834`(:115)、`HMB9213NW`(:122)、`LONAVLA`(:127)、`G10`(:132) 的纯设备名黑名单（无 SDK 条件）；`PH7M_EU_5596` 设备名；`isTv` 的其它判定。**不要**按“旧设备”把它们一并删掉。

### 2.2 通知 / 媒体通知

| 文件:行 | 现状 | 建议 |
|---|---|---|
| `NotificationUtil.java:103-108` | `< TIRAMISU` 才 `initializeNotificationSlots/setShowActionsInCompactView` | **删**整块（Android 13+ 动作由 MediaSession 派生）；方法 `initializeNotificationSlots()` :231-251 失去唯一调用 → 删；`updateActions()` :253-259 仅 :140 调用 → 删；`addAction()` :261-272 仅被 updateActions 调用 → 删 |
| `NotificationUtil.java:140-144` | `< TIRAMISU` 才 `updateActions` | **删**整块 |
| `NotificationUtil.java:212-214` | Q 三目 → DATA_SYNC / 0 | **简** 为常量 `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`（:214 保留 `ServiceCompat.startForeground`） |
| `NotificationUtil.java:148-174` `shouldUpdateBufferingSlot()` | 读 `notificationSlots[1..2]` + `notificationBuilder.mActions`；`notificationSlots` 原由 `initializeNotificationSlots` 初始化 | **需联动**：删 `initializeNotificationSlots` 后 `notificationSlots` 永远停在字段默认 `SLOT_DEFAULTS.clone()`；`NotificationPlayerUi.java:52-56` 的 `onBuffering` 调用它。建议：要么一并删掉 `shouldUpdateBufferingSlot` + `onBuffering` 的通知更新（33+ 由 MediaSession 刷新），要么保留 `notificationSlots` 的默认值初始化。**lead 已改 NotificationUtil/NotificationPlayerUi/MediaSessionPlayerUi，按工作树为准。** |
| `MediaSessionPlayerUi.java:188-194` | `< TIRAMISU` early-return | **删**（33+ 的 `updateMediaSessionActions` 成为唯一路径） |
| `NotificationPlayerUi.java:52-56` | 依赖 buffering slot | 见上；若 `shouldUpdateBufferingSlot` 保留，注意 `notificationSlots` 语义 |
| `NotificationSlot.java:72-79` | `SDK < 33 || i >= 3`：前 3 槽在 33+ 隐藏 | **简**：条件变 `i >= 3`（只显示 4/5 槽）；删 else 隐藏分支（或保留但无意义） |
| `NotificationSlot.java:89-97` | 33+ 隐藏 compact CheckBox 并 return；下面的 `setChecked`/OnClick 是 <33 逻辑 | **删** 91-97 的 `if` 与 99-102 的 <33 代码；`onToggleCompactSlot` 字段/构造参数 :52,:65 与 `NotificationActionsPreference.java:36,71-110` 的 `compactSlots` 随之简化（**涉及设置 UX：只保留 2 个动作，建议本轮做安全简化，不强行删 layout 节点**） |
| `NotificationActionsPreference.java:47-50` | 33+ 改 Android13 摘要 | **简**：直接 `setText(R.string.notification_actions_summary_android13)`，删 if；`onToggleCompactSlot` :79-84 若 compact 清理则删 |
| `NotificationConstants.java:178-196` `getCompactSlotsFromPreferences` | 仅旧通知槽用 | 若删 compact 逻辑，一并删；`SLOT_PREF_KEYS/SLOT_DEFAULTS` (:96-106) **必须保留**（`MediaSessionPlayerUi.java:203-206` 仍读第 4/5 槽） |
| `NotificationHelper.kt:151-164`（`areNotificationsEnabledOnDevice`） | O 分支恒真 | **简**：保留 O+ channel 逻辑；删 else（read `155-164` 确认 else 文案/逻辑） |
| `NotificationHelper.kt:179-190`（`openNewPipeSystemNotificationSettings`） | O 分支恒真 | **简**：恒用 `ACTION_APP_NOTIFICATION_SETTINGS + EXTRA_APP_PACKAGE`；删 else `ACTION_APPLICATION_DETAILS_SETTINGS` |
| `NotificationsSettingsFragment.kt:118-122` | TIRAMISU 恒真 | **简**：只留 `streamsNotificationsPreference?.isEnabled = enabled`；删 else `preferenceScreen.isEnabled` |
| `NotificationWorker.kt:89-90`、`SubscriptionExportWorker.kt:87-88`、`SubscriptionImportWorker.kt:191-194` | Q 三目/when → DATA_SYNC/0 | **简**：恒 `FOREGROUND_SERVICE_TYPE_DATA_SYNC` |
| `MediaSessionPlayerUi.java:188` | 见上 | 已列 |

### 2.3 存储 / 设置 / 分享 / 权限

| 文件:行 | 现状 | 建议 |
|---|---|---|
| `NewPipeSettings.java:105-118` `useStorageAccessFramework` | `>=Q → true`；否则 FireTV / `storage_use_saf` prefs | **简**：恒 `return true`；删除 :82-93 的 <Q 默认下载目录保存分支（`saveDefaultDirectory` 整段死）、:108-117 的 FireTV/prefs 分支；`getDir`/`getNewPipeChildFolderPathForDir` 失去调用可删 |
| `DownloadSettingsFragment.java:62-68` | Q 恒真 → `setEnabled(false)` + api_29 摘要 + no_saf_notice 摘要 | **简**：去 if；保留 disabled 摘要（或按 UX 直接删除 SAF 开关行 `download_settings.xml` 中的 `storage_use_saf`） |
| `DownloadSettingsFragment.java:171-178` | 点击 `storageUseSafPreference` 恒走 else（清空路径）；`saveDefault*DownloadDirectory` 永不调用 | **简/删**：若移除 SAF 开关 preference，则连同该点击分支删；`useStorageAccessFramework` 恒 true 的调用点 `StoredDirectoryHelper.java:389`、`StoredFileHelper.java:486,514,540`、`DownloadDialog.java:804,825`、`PermissionHelper.java:31` 可后续内联（低收益，可暂留） |
| `StoredFileHelper.java:545-549` | `>=O` 恒真 → `EXTRA_INITIAL_URI` | **简**：直接 `intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialPath)`（`if (initialPath==null) return intent` 保留） |
| `NoFileManagerSafeGuard.java:32-38` | `>=Q` 恒真 → android_10 文案 | **简**：恒用 `no_appropriate_file_manager_message_android_10`；删 else 与 `downloads_storage_use_saf_title` 引用（该 string 若其它处不用可清，需 grep） |
| `ShareUtils.java:186-191` | `>=N` 才 `EXTRA_EXCLUDE_COMPONENTS` | **简**：无条件 `putExtra`；删 if |
| `ShareUtils.java:253-255` | `>=Q && …` | **简**：去 `SDK_INT >= Q` 条件，保留 imagePreview 判断 |
| `ShareUtils.java:327-330` | `<33` 才 Toast「已复制」 | **删**整块（Android 13+ 自带提示；min 35 永不弹） |
| `PermissionHelper.java:88-91` | TIRAMISU 保护 POST_NOTIFICATIONS | **简**：去 `SDK_INT >= TIRAMISU`（保留 `App.getInstance().getNotificationsRequested()` 逻辑） |
| `PermissionHelper.java:120-131` | `<R` 用 `ACTION_MANAGE_OVERLAY_PERMISSION(package:)`；else R+ 引导对话框 | **删** 120-130 的 `<R` 分支；只保留 R+ 的 `AlertDialog`（131-…）路径（`ActivityNotFoundException`/`Uri` import 随之检查） |
| `Localization.java:185-210` `shortCount` | `>=N` 恒真 → `CompactDecimalFormat`；else 是手写 billion/million/thousand | **简**：保留 186-189 三行；删 191-209（`short_billion/million/thousand` 资源仅此用则清，需 grep） |
| `Localization.java:468-473` | `>=TIRAMISU` 才 remove 旧 `app_language_key` | **简**：无条件 `sp.edit().remove(appLanguageKey).apply()`；**迁移逻辑 474-485 必须保留**（旧数据升级） |
| `ContentSettingsFragment.java:41-70` | TIRAMISU 恒真 → Android13 分支；else 是旧 `app_language_key` 监听 | **删** 63-69 旧监听；只留 44-60（可去掉 if 本身）。`R.string.app_language_key` 仍被 Localization 迁移读、`app_language_android_13_and_up_key` 仍用 → 不要删 key；`app_language_pref` 仅 `setVisible(false)`（或从 `content_settings.xml` 移除，需确认 registry） |
| `MainActivity.java:1030-1056` + 调用 `:207` | `showApi23RequirementDialog()`：`>=M` 立即 return → 整方法死 | **删**方法 + 调用 + `settings_keys.xml:14` + `strings.xml:905-907` 与各语言 `api23_requirement_dialog_*`（Weblete 翻译批量清，或用脚本删 key） |
| `ErrorActivity.kt:52-56` | `>=M` 读 `Build.VERSION.BASE_OS` | **简**：`val osBase = Build.VERSION.BASE_OS.ifEmpty { "Android" }` |
| `RouterActivity.java:768-776` | `<Q` 的 bring-to-front 技巧 | **删**整块（lead 负责） |
| `MainActivity.java:1031` | 同上 | 见上 |
| `DownloadSettingsFragment.java:64` | 见上 | 见上 |

### 2.4 播放器 / 数据源 / 杂项

| 文件:行 | 现状 | 建议 |
|---|---|---|
| `PopupPlayerUi.java:270-276` | `>=R` 恒真 → `getCurrentWindowMetrics()`；else 分支（旧 display 指标）在下方 | **简**：只留 R+ 路径；检查方法尾部 `else`（:277-…）与 `getDefaultDisplay/getMetrics`（:280）一并删除 |
| `PopupPlayerUi.java:546-550` | `>=S` 才设 `alpha=MAXIMUM_OPACITY_ALLOWED_FOR_S_AND_HIGHER` | **简**：无条件设置（删 if） |
| `PopupPlayerUi.java:558-562` | `<O` → `TYPE_PHONE`，否则 `TYPE_APPLICATION_OVERLAY` | **简**：恒 `TYPE_APPLICATION_OVERLAY`；`popupLayoutParamType()` 可内联/删 |
| `YoutubeHttpDataSource.java:846-850` | `Util.SDK_INT < 19 || > 20` 才继续；min 35 恒 false | **删** `maybeTerminateInputStream`（846-…，到方法尾）与唯一调用 `:513`（需确认 `HttpURLConnection` import 仍被其它地方用） |
| `Utility.java:220-228` | `>=N` 恒真 → `getContentLengthLong()`；else parse header | **简**：只留 `return connection.getContentLengthLong();`（:221-223）；删 try/catch（:225-...） |
| `MissionAdapter.java:378-380` | `<=O_MR1` 才设 chooser title | **删**整块（`Intent.EXTRA_TITLE` 行） |
| `SubscriptionImportWorker.kt:184-188` | `>=N` setSubText else setContentInfo | **简**：恒 `setSubText(progressText)`；删 else |
| `SubscriptionExportWorker.kt:87-88`、`NotificationWorker.kt:89-90` | Q 三目 | **简** 为常量 |
| `FeedLoadService.kt:170` | `<N` setContentInfo(null) | **删**（永假）；`:176-184` `>=N` 恒真 → 只留 N 分支；**顺手修 :171-172 重复 `setContentText` 两行**（明显笔误，勿带进后续重构） |
| `NavigationHelper.java:706-708` | `<N` 才 add `FLAG_ACTIVITY_NEW_TASK` | **删**整块；直接 `return intent`（`:704-710`） |
| `ErrorActivity.kt:57` | `Build.VERSION.SDK_INT` 显示在错误报告 | **留**（诊断信息，不是分支） |
| `LiquidGlassBackdropView.kt:52-53` | `SDK_INT < O || areAnimatorsEnabled()` | **简**：`val animationsEnabled = ValueAnimator.areAnimatorsEnabled()`（API 26+）；`Build` import 若无其它用则删 |
| `NewPipeRecyclerView.java:132-135, 144-149` | `>=P` 恒 true → `tryFocusFinder` 恒 false；方法内是旧 FocusFinder hack | **删** 144-149 方法 + `:132-135` 调用 if（`dispatchUnhandledMove` 简化）；`FocusFinder` import 清理 |
| `FocusOverlayView.java:261-263` | `<O` 才 return；恒 false | **删** guard；`:272 @RequiresApi(O)`、`:42` import 删（`clearFocusObstacles` 保留） |
| `SimpleWindowCallback.kt:26,31` | `@RequiresApi(O)` onPointerCaptureChanged、`@RequiresApi(N)` onProvideKeyboardShortcuts | **删** 两 annotation + `:13` import；override 保留 |
| `MainActivity.java:1031` | 见上 | — |
| `VideoDetailFragment.java:1996-1999, 2016-2019` | `>=P` → 设置 `layoutInDisplayCutoutMode` | **不单删**：`P` 判断恒真可去，但这 2 处是 Android 15 已改变语义的废弃窗口 API；随 §4 的 edge-to-edge 迁移一起改（`ALWAYS` / insets），不要只删 if 保留旧写法 |

### 2.5 shared 7 处（**已处理，工作树**）

`AndroidPopupPermissionActions.kt:21`（`needsPermissionGuide` 恒 true）、`AndroidNotificationActions.kt:26,29`（恒 true）、`:38`（O 恒真）、`AndroidDownloadStorageActions.kt:38`（`isStorageAccessFrameworkConfigurable` 恒 false）、`AndroidContentActions.kt:35,38`（TIRAMISU 恒真）。lead 已改为常量/去分支并删 imports；结论正确。注意 `usesSystemAppLanguageSettings`/`isPlayerNotificationExempt`/`hasSystemMediaControls` 在 commonMain 接口仍保留（其它平台实现仍需要，别删接口）。

### 2.6 明确「必须保留」清单

- **未来 `>= 36` / `>= 37` 分支**：当前 0 处；minSdk 35 不等于 target 35 以上，API 35 设备仍要正确分支。
- **与 SDK 无关的设备/厂商兼容**：`DeviceUtils` 纯设备名黑名单、Samsung DeX 反射（:181-249）、`HI3798MV200` 等之外的电视特判、`BRAVIA_ATV2/ATV3_4K` 等。
- **数据迁移**：`SettingMigrations`（含 MIGRATION_2_3 写 `storage_use_saf` 的旧数据迁移）、`Localization.migrateAppLanguageSettingIfNecessary` 的迁移主体、Room migrations、`NewPipeSettings` 旧默认路径兼容清理（如保留 pref 键以读旧数据）。这些不是「旧 OS 运行分支」，删了会影响老用户升级。
- **AndroidX 兼容 helper**：`ContextCompat.getSystemService/getColor/registerReceiver`、`NotificationCompat`、`PendingIntentCompat`、`ServiceCompat.startForeground`、`ActivityCompat.requestPermissions`、`WindowInsetsCompat`、`ViewCompat`、`IntentCompat.getParcelableExtra/getSerializableExtra`。它们保证跨 OEM/版本行为一致，不属于「因 minSdk 低而存在的分支」，**不要因 minSdk 35 批量删除**；`@RequiresApi` 仅用于它们的注解才可清。
- **平台回退兼容**：ExoPlayer 内部的 `Util.SDK_INT` 之外的 ExoPlayer 版本判断（库内部，不改）；`WebView` 探测、`MediaSessionCompat`/`androidx.media`（`android.support.v4.media.*` 包名是 androidx.media 的 API，不是旧 support 库）。
- **`Build.VERSION.SDK_INT` 用于诊断展示**（`ErrorActivity.kt:57`）保留。
- **`ErrorActivity.kt:52-56` 的 `Build.VERSION.BASE_OS`** 是 API 23+ 字段，min 35 可直接用；不要删整个 `osBase`。

---

## 3. 旧 API / 废弃 API 审计（不只看 SDK_INT）

### 3.1 系统栏 / 窗口 flags（**高优先级**）

| 文件:行 | 调用 | 状态/建议 |
|---|---|---|
| `VideoDetailFragment.java:2000` | `setSystemUiVisibility(0)` | API 30 废弃 → 改 `WindowInsetsControllerCompat.show(systemBars())` + `setSystemBarsAppearance`；同时 `clearFlags(FLAG_FULLSCREEN)` 改 `WindowCompat.setDecorFitsSystemWindows` 无关（全屏用 controller） |
| `VideoDetailFragment.java:2020-2032` | `SYSTEM_UI_FLAG_LAYOUT_STABLE/FULLSCREEN/HIDE_NAVIGATION/IMMERSIVE_STICKY` | 迁 `WindowInsetsControllerCompat.hide(systemBars())` + `systemBarsBehavior = BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`；`isInMultiWindow` 判断保留 |
| `VideoDetailFragment.java:2002-2003, 2035-2036` | `setStatusBarColor/setNavigationBarColor` | Android 15 target 35：`setStatusBarColor` 无效果（文档明确）；`setNavigationBarColor` 对 3-button nav 仍可能有效但已废弃 → 不再依赖；改由 toolbar/根容器 insets padding + 背景延伸 |
| `MainPlayerUi.java:478-489` | `showSystemUIPartially` 的 `setStatusBarColor/setNavigationBarColor/setSystemUiVisibility` | 同上迁移；`MainPlayerUi.java:190-206` 的 `mandatorySystemGestures` insets 逻辑保留 |
| `VideoDetailFragment.java:1996-1999, 2016-2019` | `layoutInDisplayCutoutMode = DEFAULT/SHORT_EDGES` | Android 15 对 target 35 把 DEFAULT/SHORT_EDGES/NEVER 解释为 `ALWAYS`；改用 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` + 让内容按 insets 避让（或直接删这两段，依赖强制 edge-to-edge 默认） |
| `styles.xml`（HEAD :33/:62；合并后 :26/:……） | `android:statusBarColor=@color/glass_status_bar`、`windowLightStatusBar` | `statusBarColor` 在 A15 无效；`windowLightStatusBar` 可继续作为图标外观初值（推荐同时用 `WindowInsetsControllerCompat.isAppearanceLightStatusBars`）；`glass_status_bar` 色可作为顶部 scrim/padding 底色 |
| `styles.xml`（合并后）`navigationBarColor=transparent`、`enforceNavigationBarContrast=false`、`windowLightNavigationBar` | 合并自 v27/v29 | 可保留（3-button nav 透明/对比度在 A15 仍有语义；`windowLightNavigationBar` 仍用于图标）；但不要指望靠它实现 edge-to-edge 避让，需 insets |
| `FocusAwareCoordinator.java:89-103` | `onApplyWindowInsets` 只给 `playbackControlRoot` 设 systemBars padding | edge-to-edge 下需扩展或改为通用 insets 分发；注意与 `MainPlayerUi.java:193-206`、`player.xml:140 fitsSystemWindows=true` 可能重复 padding（需真机核） |
| `CustomCollapsingToolbarLayout.java:39` | 消费所有 insets（`-> insets`）以避免子 view fitsSystemWindows | 需复核：若在 detail 顶部加 insets 处理，此消费可能吃掉；保留语义、测 |
| `DeviceUtils.java:310-322` | `getDefaultDisplay().getSize` | 已列，删 else |
| `PopupPlayerUi.java:280` | `getDefaultDisplay().getMetrics` | 在 R 分支已不走；随 ：270 简化删 else 后应无调用 → 删 import/method 残留 |

### 3.2 其它废弃 / 旧 API 模式

| 模式 | 位置（HEAD 行） | 建议 |
|---|---|---|
| `onBackPressed()` 重写 | 见 §5 清单 | target 35 仍有效（未 opt-in）；target 36 前迁 `OnBackPressedDispatcher`；`Dialog.onBackPressed` 尤其注意 |
| `startActivityForResult/onActivityResult` | `VideoDetailFragment.java:441`、`SearchFragment.java:344`、`ErrorPanelHelper.kt:75`、`ReCaptchaActivity` 相关等 ~24 命中 | 新代码已用 ActivityResult API；旧处属渐进迁移，非 minSdk 阻塞。若触碰这些 Fragment 可顺手迁 |
| `getSerializableExtra/getParcelableExtra` | `MainActivity.java:822,879`、`RouterActivity.java:943`、`Player.java` 已用 `IntentCompat` | 可改 `IntentCompat.getSerializableExtra`（API 33+ typed API 已可直用）；低优先 |
| `registerReceiver` 无 export flag | 均走 `ContextCompat.registerReceiver`（`VideoDetailFragment:1462`、`Player:870`、`MainActivity:907`、`FeedLoadService:207`） | **保留**（AndroidX 兼容且已处理 RECEIVER_NOT_EXPORTED）；不需改 |
| `PendingIntent` | 均用 `PendingIntentCompat` | 保留 |
| `getParcelableExtra` 等 | 部分用 `IntentCompat` | 保留 |
| `Html.fromHtml` | `PermissionHelper.java:146` | API 24+ 的 `FROM_HTML_MODE_COMPACT` 已用；无需改 |
| `getDefaultDisplay/getRealSize/getMetrics` | `DeviceUtils:319`（死）、`PopupPlayerUi:280`（死） | 随 §2 删除 |
| `android:usesCleartextTraffic="true"` | manifest:40（新加） | 安全评审：翻译后端若允许 `http://` 本地/局域网，建议用 `networkSecurityConfig` 仅放行 loopback/私网，而非全局 cleartext（不是 Android 15 强制项） |

---

## 4. Edge-to-Edge / WindowInsets / 系统栏现状与需要改动的文件（**本轮第一优先级**）

### 4.1 事实（Android 15 / targetSdk 35，已核对官方文档）

- targetSdk 35 的 App 在 Android 15 上**强制 edge-to-edge**，可用 `android:windowOptOutEdgeToEdgeEnforcement="true"` 临时 opt-out（仅 A15；Android 16 target 36 起该 opt-out **废弃并禁用**）。
- 状态栏：默认透明；**顶部 offset 被禁用** → 未处理 insets 的内容画到状态栏后面；`setStatusBarColor` 与 `R.attr#statusBarColor` **废弃且无效果**；`setStatusBarContrastEnforced` 废弃但仍有效。
- 手势导航：手势条透明；底部 offset 禁用 → 内容画到手势条后面，除非应用 insets。
- 3-button nav：默认 80% 不透明、颜色可能匹配 window background；`setNavigationBarColor`/`R.attr#navigationBarColor` 废弃但**仍会影响 3-button nav**；`setNavigationBarContrastEnforced` 废弃但仍有效。
- 刘海：target 35 上 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES/NEVER/DEFAULT` 被当作 `ALWAYS`。
- 窗口背景需为 color drawable 才应用默认状态栏背景匹配（本 app 的 `bg_glass_window` 是 layer-list/gradient —— 不影响 edge-to-edge 本身，只影响 3-button nav 默认色匹配，需真机确认）。
- 参考：[Android 15 behavior changes](https://developer.android.com/about/versions/15/behavior-changes-15)、[Android 16 behavior changes](https://developer.android.com/about/versions/16/behavior-changes-16)、[Predictive back](https://developer.android.com/guide/navigation/custom-back/predictive-back-gesture)。

### 4.2 当前实现盘点

| 位置 | 现状 | 影响（强制 edge-to-edge 后） |
|---|---|---|
| `values-v35/styles.xml:6`（HEAD） | `windowOptOutEdgeToEdgeEnforcement=true` → **lead 已删并合并** | 现在完全 edge-to-edge；无 opt-out 缓冲 |
| `styles.xml`（合并后） | `statusBarColor=@android:color/transparent`、`navigationBarColor=transparent`、`enforceNavigationBarContrast=false`、`windowLightStatusBar`、`windowLightNavigationBar` | 透明栏 + 内容仍从 (0,0) 起？**需要 insets padding**；`statusBarColor` 不再给 `glass_status_bar` 着色 |
| `activity_main.xml` | 根 `FocusAwareDrawerLayout` → `FocusAwareCoordinator` → `fragment_holder`（`layout_marginTop=?attr/actionBarSize`）+ `toolbar_layout` + `fragment_player_holder`；**根/Coordinator 无 `fitsSystemWindows`、无 insets listener** | toolbar 顶到状态栏下被遮挡/重叠；`fragment_holder` topMargin 仅 actionBarSize；列表底部画到 nav bar 后面 |
| `toolbar_layout.xml` | 无 `fitsSystemWindows`，`Toolbar` 高 `?attr/actionBarSize` | 同上；需要 `paddingTop += statusBars.top`（并把根背景延伸到状态栏） |
| `FocusAwareCoordinator.java:89-103` | 只给 `playbackControlRoot` 设 padding；`onApplyWindowInsets` 返回 super | 不覆盖 toolbar/内容 |
| `FocusAwareDrawerLayout` | 只做焦点管理；无 insets | DrawerLayout 需自己处理/由根处理；`drawer_header.xml:25` 有 `fitsSystemWindows=true`（可保） |
| `settings_layout.xml:10-22` | RelativeLayout + include toolbar + `fragment_holder` marginTop=`?attr/actionBarSize`；无 insets | 同 MainActivity；SettingsActivity 内 PreferenceFragment 的 RecyclerView 底部/顶部 |
| `activity_subtitle_translation_settings.xml`（新） | 根 FrameLayout 无 `fitsSystemWindows`；`SubtitleTranslationSettingsActivity.kt:47-59` onCreate 仅 setTheme/setContentView；back 按钮 `:97 finish()` | 新页面同样需 insets；它用了 `windowSoftInputMode=adjustResize`（manifest:100），需处理 `ime()` insets 以免键盘遮挡 |
| `activity_player_queue_control.xml:8` + `layout-land/...:8` | 根 `fitsSystemWindows=true` | 可能已自动避开系统栏；**需真机验证** fitsSystemWindows 在强制 edge-to-edge 下是否足够（官方推荐显式 insets；且 `fitsSystemWindows` 不会自动处理 IME/手势区） |
| `fragment_channel.xml:20,27` | `fitsSystemWindows=true`（header/collapsing） | 需验证；与 `CustomCollapsingToolbarLayout` 消费 insets 的交互（`CustomCollapsingToolbarLayout.java:34-39`） |
| `player.xml:140` | `playbackControlRoot` `fitsSystemWindows=true` | 与 `FocusAwareCoordinator.onApplyWindowInsets` 手动 padding、`MainPlayerUi.java:193-206` 的 `mandatorySystemGestures` 叠加 → **可能重复 padding**，需核 |
| `VideoDetailFragment.java:1986-2039` | `showSystemUi`/`hideSystemUi` 用旧 flags；show 设 `statusBarColor=glass_status_bar`（A15 无效） | 全屏进入/退出与系统栏颜色不生效；改 WindowInsetsController |
| `MainPlayerUi.java:478-489` | `showSystemUIPartially` 旧 flags + 透明色 | 同上 |
| `DrawerLayout` 状态栏 | `drawer_header.xml` `fitsSystemWindows=true`，header 用图片 + 白字 | 若根没给 drawer 顶部 inset，header 图会顶到状态栏（有 fits 可能 OK） |
| Dialog 窗口 | 浮动窗口（非 non-floating）不受 edge-to-edge 强制；`windowBackground` 玻璃 drawable 自带 inset | 一般不用改；若 dialog 非 floating 需另测 |
| `Activity` 清单 | `MainActivity` (`activity_main`)、`SettingsActivity`、`SubtitleTranslationSettingsActivity`、`PlayQueueActivity`、`DownloadActivity` (`activity_downloader.xml`)、`ErrorActivity` (`activity_error.xml`)、`ReCaptchaActivity` (`activity_recaptcha.xml`)、`RouterActivity`（透明）、`SubtitleGlassPreviewActivity`（debug）、`PanicResponder/ExitActivity`（NoDisplay） | 逐一评估；`NoDisplay`/translucent 不需；新/主页面最需要 |

### 4.3 推荐改造（最小侵入）

1. **统一 helper**（新 `util/EdgeToEdgeHelper` 或 `views/WindowInsetsHelper`，Kotlin/Java 均可）：
   ```kotlin
   // Activity.onCreate 里，setContentView 之后
   WindowCompat.setDecorFitsSystemWindows(window, false) // 若使用 enableEdgeToEdge() 也会做
   // 给根 view 或 toolbar 设 listener：
   ViewCompat.setOnApplyWindowInsetsListener(toolbar) { v, insets ->
       val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
       v.updatePadding(top = bars.top)
       insets
   }
   ```
   同 Activity 用 `enableEdgeToEdge()`（androidx.activity）或 `WindowCompat.setDecorFitsSystemWindows(window,false)`（AppCompat 依赖已含 activity）即可，但**之后必须自己消费 insets**。`enableEdgeToEdge()` 也会根据主题自动设状态栏/导航栏图标外观（比 `windowLightStatusBar` 更可靠）。
2. **MainActivity**：`activity_main.xml` 的 `FocusAwareCoordinator` 上加 `fitsSystemWindows=false`（默认）；给 `toolbar_layout` 根（或 `Toolbar`）加 `statusBars.top + displayCutout.top` 的 top padding，并把 `toolbar_layout` 的背景延伸到状态栏（根背景玻璃画到顶部）；给 `fragment_holder` 的 `layout_marginTop` 变成 `actionBarSize + statusBarTop`（用 `ViewCompat.setOnApplyWindowInsetsListener` 动态设，或在 Coordinator 上统一给两个 child 设 top margin/padding）。**底部**：给 `fragment_holder` 内列表（或 RecyclerView `clipToPadding=false` + bottom padding）加 `navigationBars.bottom + ime` 的 padding；`fragment_player_holder` 的 mini player 需相应 offset，避免被手势条遮。`toolbar` 最好用 `android:fitsSystemWindows="false"` + 手动 padding，不要指望 fits。
3. **SettingsActivity**：同 MainActivity：toolbar 顶部 padding、`settings_fragment_holder` 顶部/底部 insets；`PreferenceFragmentCompat` 的 `RecyclerView` 底部加 `navigationBars.bottom`（`BasePreferenceFragment.onViewCreated` 可设 padding）。`SubtitleTranslationSettingsActivity` 同理（新页面 + IME）。
4. **PlayQueueActivity / DownloadActivity / ErrorActivity / ReCaptchaActivity**：保留各自 `fitsSystemWindows` 或改显式 insets；`activity_player_queue_control` 的 `fitsSystemWindows=true` 先实测，若不生效则改 listener。
5. **Fragment 层**：`VideoDetailFragment` 不需要 top inset（它在 MainActivity 的 fragment_holder 内已扣掉 toolbar+status）；其 `CustomCollapsingToolbarLayout` 顶部缩略图要允许画到状态栏（沉浸）时，需给 collapsing 内容单独 `statusBars.top` padding / 保留黑底；`hideSystemUi` 已隐藏 bars，无需 padding；`showSystemUi` 恢复后由 Activity 层 insets 处理。`fragment_channel` 的 fits 逻辑待验证。
6. **全屏播放器**：`VideoDetailFragment.showSystemUi/hideSystemUi` + `MainPlayerUi.showSystemUIPartially` 改用 `WindowInsetsControllerCompat`：
   ```java
   WindowInsetsControllerCompat c = WindowCompat.getInsetsController(window, window.getDecorView());
   c.setSystemBarsBehavior(BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
   c.hide(WindowInsetsCompat.Type.systemBars()); // / show(...)
   c.setSystemBarsAppearance(flag, mask); // 图标深浅
   ```
   移除 `setStatusBarColor`/`setNavigationBarColor` 着色；`MainPlayerUi.java:193-206` 与 `FocusAwareCoordinator.onApplyWindowInsets` 的 padding 逻辑保留但需去重（只在全屏用 gestureBottom 增大 bottom padding）。
7. **全屏/刘海**：不再用 `layoutInDisplayCutoutMode=DEFAULT/SHORT_EDGES` 做避让；统一按 `displayCutout` insets 给内容 padding（`WindowInsetsCompat.Type.displayCutout()`）；全屏可直接 `ALWAYS`。
8. **验证**：手势导航 + 3-button nav、横竖屏、挖孔屏、分屏/多窗口、TV、IME（翻译设置页/搜索框）、全屏进出、mini-player 展开/收起、`Enable edge-to-edge` 关闭对照（API 34 模拟器不可用，min 35）。

> 风险：`fitsSystemWindows`、`FocusAwareCoordinator.dispatchApplyWindowInsets`、`CustomCollapsingToolbarLayout` 的消费 insets 组合敏感，**不要**在根上盲目同时用 `fitsSystemWindows=true` + 手动 padding；先真机看是否双倍。`enableEdgeToEdge()` 与 `android:windowLightStatusBar` 可能冲突（前者会覆盖外观）→ 统一用 `enableEdgeToEdge` 的 `SystemBarStyle.auto` 或明确 controller。

---

## 5. 返回键 / 预测性返回现状

**0 处** `OnBackPressedDispatcher` / `OnBackPressedCallback` / `OnBackInvokedCallback` / `onBackInvokedDispatcher` / `enableOnBackInvokedCallback`（grep 全 app+shared+manifest）。当前走 legacy。

| 位置 | 行为 |
|---|---|
| `MainActivity.java:583-595` `onKeyDown` | TV 上把按键（含 BACK）交给当前 player fragment（`OnKeyDownListener`），当 bottomSheet 未折叠 |
| `MainActivity.java:597-650` `onBackPressed` | 核心：TV 上先关 drawer；bottomSheet 隐藏/折叠 → 当前 fragment 若 `BackPressable` 调 `onBackPressed()`；`CommentRepliesFragment` 特殊展开；否则 bottomSheet 可见时 `fragmentPlayer.onBackPressed()` 或把 sheet 折叠；`backStackEntryCount==1` → `finish()`，否则 `super.onBackPressed()` |
| `VideoDetailFragment.java:696-701` `onKeyDown` | 转发给 `VideoPlayerUi.onKeyDown` |
| `VideoDetailFragment.java:703-739` `onBackPressed` | 全屏退出/暂停；剧集历史 `playQueue.previous()`；历史栈回退；否则 false → MainActivity 折叠 mini player |
| `VideoPlayerUi.java:1552-1589` `onKeyDown` | TV：`KEYCODE_BACK` 时若 controls 可见则 hideControls 并消费；方向键/DPAD 处理 |
| `SearchFragment.java:743-754` `onBackPressed` | 建议面板 visible 时隐藏建议、恢复搜索文本并消费 |
| `SettingsActivity.java:139-146` `onBackPressed` | 搜索激活时退出搜索态 |
| `ReCaptchaActivity.java:128-132` `onBackPressed` | `saveCookiesAndFinish()`（用 `@SuppressLint("MissingSuperCall")`） |
| `FilePickerActivityHelper.java:47-56` | （第三方 file picker 包装；**lead 说 edge 在改，本轮不要动**） |
| `FeedGroupDialog.kt:120-127` `Dialog.onBackPressed` + `:215-225` `BackPressable` | 自定义 Dialog 拦截 back 处理多屏表单（BackPressable 返回 true 表示消费） |
| `DownloadActivity.java:84-93`（`:88` `onBackPressed()`） | home 菜单 → 调已废弃的 `onBackPressed()`，可直接 `finish()` |
| `ErrorActivity.kt:116-121`（`:119` `onBackPressed()`） | home 菜单 → 同上（`finish()` 或 dispatcher） |
| `BackPressable.java` | 自定义接口（`boolean onBackPressed()`），被 MainActivity / VDF / Search / FeedGroupDialog 实现；不是 `OnBackPressedCallback` |
| `OnKeyDownListener.java` | 自定义 TV 按键接口；不是系统 back API |

**现状判断**：
- targetSdk 35 且 manifest 无 `enableOnBackInvokedCallback` → 默认 false（API 35 及以下仍是 legacy 行为；`onBackPressed()` 仍被调用）。**所以现在不是编译/运行时破坏**。
- Android 15：系统已取消预测性返回的开发者开关；只有 opt-in（manifest `enableOnBackInvokedCallback="true"` 或按 activity）才会出现返回主屏/跨任务/跨 Activity 动画（[Predictive back](https://developer.android.com/guide/navigation/custom-back/predictive-back-gesture)）。
- **Android 16 / targetSdk 36**：预测性返回默认启用；`onBackPressed()` 不再被调用；`windowOptOutEdgeToEdgeEnforcement` 失效（[Android 16 behavior changes](https://developer.android.com/about/versions/16/behavior-changes-16)）。compileSdk 37 已可编译 36，若 lead 计划 bump target 到 36，这是**阻塞项**。

**推荐迁移（本轮可不做，target 36 前置）**：
1. MainActivity：`getOnBackPressedDispatcher().addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() { ... } })`；把 `onBackPressed` 逻辑搬入；逻辑末尾的 `super.onBackPressed()` 改为：`isEnabled = false; onBackPressedDispatcher.onBackPressed()`（防止递归），或拆一个低优先级 callback 专做 `finish()`/FragmentManager pop。`BackPressable` 接口可保留（fragment 逻辑），在 callback 里调用。
2. VDF/Search/Settings 等 Fragment：用 `requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, callback)`；`VideoDetailFragment` 的 `BackPressable` 可保留或改 callback；搜索面板/history 的 `isEnabled` 随状态切换（`onResume` 设置）。
3. Dialog：`FeedGroupDialog` 不要依赖 `Dialog.onBackPressed`；改为 `dialog.setOnKeyListener` 或（API 33+）`dialog.onBackInvokedDispatcher` / `OnBackPressedDispatcher` 机制；`DialogFragment` 场景用 `requireActivity().onBackPressedDispatcher` 时注意 dialog window 优先接收。
4. `KeyEvent.KEYCODE_BACK`（TV 控制条收起）保留 `onKeyDown`；但补 `OnBackInvokedCallback`（TV 预测性返回也可能走它）。
5. manifest 加 `android:enableOnBackInvokedCallback="true"`（application 级；API 33+ 属性可放 manifest 不报错——minSdk 35 无兼容问题），然后按上面迁移；`androidx.appcompat 1.8.0` + `activity` 1.13.0 已支持 `OnBackPressedDispatcher` 的预测性返回。
6. 验收：系统返回手势中途（predictive）不崩溃、动画正常；3-button back、TV 遥控 back、Drawer 打开时 back 先关 drawer、mini player back 折叠、全屏 back 退出、搜索面板 back、Dialog 表单 back、ReCaptcha back 保存 cookies。

---

## 6. 依赖审计

### 6.1 desugaring —— **可删（推荐）**

- 配置：`app/build.gradle.kts:109-113`（`compileOptions { isCoreLibraryDesugaringEnabled = true … }`）、`:219-220`（`coreLibraryDesugaring(libs.android.desugar)`）；`gradle/libs.versions.toml:24`（desugar=2.1.5）、`:85`（`desugar_jdk_libs_nio`）。仅 app 使用；shared 没启用。
- 理由：minSdk 35 下本项目用到的 Java 8–11 API 全部原生：
  - `java.time`（17 处，如 `LocalItemHolder` 等）— API 26+
  - `java.nio.file`（10 处：`StoredDirectoryHelper.java:28-30,58,87,167,232,236,274,282`、`StoredFileHelper.java:111-112,128,246,271,285,325,335`、`ShareUtils.java:400`、`ZipHelper.java:49,101`）— API 26+
  - `java.util.stream`（30 处）、`java.util.function`（30 处）、`java.util.Optional`（22 处）— API 24+
  - `List.of`（32）、`Map.of`（3）、`Set.of`（1）— API 30+；`String.isBlank`（2）、`Collectors.toUnmodifiable*`（5）、`Objects.requireNonNullElse`（1）— API 33+（均 ≤ 35）
  - `record Formatters`（`PlayerHelper.java:529`）— Java 语言特性，由 D8 处理，不依赖 core library desugaring
- 未发现 `Path.of`/`readString`/`Stream.toList()`（Java 11/16 API）调用（grep 0 命中）；`PreferenceParser.readString` 是自定义方法，不算。
- 动作：删 `isCoreLibraryDesugaringEnabled` 块、`:220`、toml 两条目；跑 `./gradlew :app:assembleDebug :app:lintDebug`（NewApi）确认。若 lint 报某 API 缺失则只保留该 API 或恢复 desugar。
- 风险：低（纯构建/体积优化）；若某些三方 AAR 依赖 desugar 的 java.time 行为在 API 35 无差别；回滚只需恢复 3 处配置。

### 6.2 可删除 / 可简化依赖

| 依赖 | 位置 | 结论 / 依据 |
|---|---|---|
| `androidx.localbroadcastmanager:localbroadcastmanager:1.1.0` | `app/build.gradle.kts:242`；toml:44,99 | **未使用**：全仓库 `LocalBroadcastManager` 0 命中（app+shared+debug）→ 删依赖（并可删 toml 两行） |
| `androidx.viewpager2:viewpager2:1.1.0` | `app/build.gradle.kts:251`；toml:79,111 | **未使用**：只有 `FragmentStatePagerAdapterMenuWorkaround.java:36-57` 的注释提到，无 import/`<androidx.viewpager2...>`（实际用 `androidx.viewpager.widget.ViewPager`）→ 删 |
| app 的 `coil-compose` | `app/build.gradle.kts:290` | app 源码 0 个 `androidx.compose` import（App 仅 View/XML；Coil compose 只在 shared 使用 `coil3.compose`，shared 自己声明）→ 从 app 删，保留 `coil-network-okhttp`（app 用 `coil3.SingletonImageLoader/ImageRequest/…`，由它传递） |
| `com.android.tools.studio.leakcanary:leakcanary:1.1.0` | `libs.versions.toml:155`（`leakcanaryVersion`）、`app/build.gradle.kts:230` | 与 `com.squareup.leakcanary:*:2.14`（:315-317，`leakcanary=2.14`）**两套并存**。`DebugApp.kt:6,15` 用 `leakcanary.LeakCanary`，通常由 squareup `leakcanary-android-core` 提供 → 建议删除 Android Studio 旧 fork 依赖（debug），以编译验证；若确实需要 Studio 集成再保留并去掉 squareup |
| `androidx.cardview:cardview:1.0.0` | `app/build.gradle.kts:235`；toml:17,89 | 仅 7 个 layout 用 `androidx.cardview.widget.CardView`：`feed_group_add_new_grid_item.xml`、`feed_group_add_new_item.xml`、`feed_group_card_grid_item.xml`、`feed_group_card_item.xml`、`feed_group_reorder_item.xml`、`item_instance.xml`、`list_choose_tabs.xml`（各 2 命中）→ 迁 `com.google.android.material.card.MaterialCardView`（material 1.11 已在依赖中）后删 CardView；**视觉 QA**（圆角/描边/elevation），非本轮必须 |
| `navigation3 = "1.1.2" # New versions require minSdk 24` | toml:51 | 版本上限约束源自 minSdk <24 → min 35 后可解除并升级（非必须）；同样 `webkit = "1.15.0" # New versions require minSdk 24`（:80）、`work = "2.11.2" # New versions require minSdk 24`（:81）注释可删、版本可升（升级需回归） |
| `material = "1.11.0" # TODO: update…`、`media = "1.7.1" # Keep at 1.7.1 for compatibility with exoplayer` | toml:46,48 | **保留**：前者是已知 bug 规避，后者与 ExoPlayer 2.19.1 绑定（不是 minSdk） |
| `evernote statesaver` + `android-legacy-kapt` | toml:65,118-119,183；app:265-266 | 注释已说 deprecated/incompatible KSP2；与 minSdk 无关。可另立任务迁移到 `Bridge`/`SavedStateHandle`（Bridge 已用 32 处）；本轮不删 |
| `stetho`（debug） | app:319-320；toml:66,120-121 | `DebugApp.kt:4-51` 真用（StethoInterceptor/debug bridge）；虽已停更，**保留**（另案替换） |
| `androidx.media:media:1.7.1` | app:243；toml:48,100 | 深度使用 `android.support.v4.media.*`（16 处 import，MediaSessionCompat/MediaButtonReceiver）；**保留**，与 ExoPlayer 2.19.1 绑定 |
| `androidx.browser` | shared:130；toml:16,88 | shared `AndroidShareHandler.kt:10,24` 用 `CustomTabsIntent` → **保留** |
| `androidx.activity:activity-compose` | shared:127 | shared `ComposeActivity` 用 `enableEdgeToEdge`/`setContent` → **保留** |
| ExoPlayer 2.19.1 全家桶 | app:276-283；toml:27,124-131 | legacy ExoPlayer 已 deprecated（Media3 接替）；与 minSdk 35 无直接关系，**本轮保留**，列为中期技术债（迁移 Media3 工作量大，另立任务） |
| `androidx.work`、`room3`、`preference`、`recyclerview`、`webkit`、`docs`… | app:246-255 | 均有实际使用，保留 |
| RxJava 栈（rxjava/rxandroid/rxbinding/coroutines-rx3）、`Bridge`、`Phoenix`、`jsoup`、`prettytime`、`markwon`、`groupie` | app:258-312 | 实际使用；非 minSdk 议题，保留 |

### 6.3 已确认「必须保留」的依赖/库

`androidx.appcompat`（AppCompat 主题 + `AppCompatActivity` + Preference）、`androidx.core`、`androidx.fragment`、`androidx.media`、`androidx.preference`、`androidx.recyclerview`、`androidx.constraintlayout`、`androidx.documentfile`、`androidx.swiperefreshlayout`、`androidx.sqlite-bundled`+room3、`androidx.webkit`、`androidx.work`、`androidx.browser`(shared)、`androidx.activity`(shared)、`coil-*`（coil-network-okhttp 与 shared coil-compose）、`material`、`exoplayer` 2.19.1、`okhttp`(5.5.1) + brotli、`kotlinx-coroutines-rx3`、`kotlinx-serialization-json`、`koin`/`kermit`/`settings`（shared）、`navigation3`、Compose 系列（shared）、`leakcanary`（至少一套，debug）、`acra`、`stetho`（debug）、`bridge`、`statesaver`、`phoenix`、`rx*`、`groupie`、`markwon`、`jsoup`、`prettytime`、`autoservice-*`（ACRA 用）。

### 6.4 依赖审计命令（本地/CI）

```powershell
# 未使用依赖静态核对（无 Gradle 也可先扫 import）
Get-ChildItem -Recurse app\src\main,app\src\debug -Include *.java,*.kt | Select-String -Pattern 'LocalBroadcastManager|ViewPager2|androidx\.compose'
# desugaring 删除后验证
./gradlew :app:assembleDebug :app:lintDebug
# 依赖树（确认无重复/冲突）
./gradlew :app:dependencies --configuration debugRuntimeClasspath
```

---

## 7. 资源覆盖审计

### 7.1 工作树已完成的合并（复核：正确，无遗留引用）

| 原文件 | 内容 | 合并后 | 复核 |
|---|---|---|---|
| `values-v27/styles.xml` | `navigationBarColor=transparent`（Base.V27）、`windowLightNavigationBar` true/false（Light/Dark） | `values/styles.xml`（合并后 :12-13, :27-28, :40, :68 等） | `Base.V27` 无任何外部引用（grep 全 res 0）；min 35 下恒生效 ✓ |
| `values-v29/styles.xml` | `Base.V29`：`enforceNavigationBarContrast=false` | `values/styles.xml`（:13/:28） | 同 ✓ |
| `values-v35/styles.xml` | `Base.V35`：`windowOptOutEdgeToEdgeEnforcement=true` | **应删除**（lead 已删，不合并） | 与 min 35 + edge-to-edge 目标一致；但需补 §4 insets ✓ |
| `drawable-v23/splash_background.xml`、`drawable-night-v23/...` | 80dp `splash_foreground` 的 layer-list | 覆盖 `drawable/splash_background.xml`、`drawable-night/splash_background.xml` | min 35 原 v23 版本恒胜出；旧 base 的 bitmap triangle 版本从未被 API 35 选中 ✓；`splash_foreground` 仍被 `drawer_header.xml:44` 等引用 ✓ |
| `mipmap-anydpi-v26/ic_launcher.xml` | adaptive-icon（background/foreground/monochrome） | `mipmap-anydpi/ic_launcher.xml` | manifest:35,37,421 只用 `@mipmap/ic_launcher`；anydpi 在 35 命中；`ic_launcher_foreground` 仍引用 ✓ |
| `values-night/styles.xml` | OpeningTheme nav bar 色 | 删除（`navigationBarColor` 在 A15 对 3-button nav 仅装饰；可接受） | `Base.OpeningTheme` 不再被 night override；`styles.xml:12` 的 light 色仍在；A15 下 nav bar 透明/80% 默认，影响低 ✓（如要 3-button 品牌色可保留，但已是废弃 API） |

### 7.2 必须保留（不是 SDK 版本限定，别顺手删）

- `values-night/colors.xml`：`contrastColor/defaultIconTint` + **glass 深色色板**（24 条）；`values/colors.xml` 的浅色/深色玻璃色。DayNight 主题依赖（`ThemeHelper.setDayNightMode`），minSdk 35 下仍要深浅切换。
- `drawable-night/*`：12 个（`bg_glass_*` 10 + `ic_heart` + `splash_background`）——玻璃深色资源目前依赖 night qualifier，必须保留（除非全部改 `?attr`，那是另一个重构）。
- `drawable-hdpi/mdpi/xhdpi/xxhdpi/xxxhdpi/*`：`ic_newpipe_triangle_white.png`、`ic_newpipe_update.png`、`volunteer_activism_ic.xml` 等密度资源；`mipmap-*/ic_launcher_foreground.png`、`newpipe_tv_banner.png`。
- `values-land/dimens.xml`、`values-sw600dp/dimens.xml`、`values-sw600dp-land/dimens.xml`、`values-w820dp/dimens.xml`、`layout-land/*`、`layout-large-land/*`、`values-sw/*`（语言）；`values-<locale>/*` 翻译（含 `strings_glass.xml` 的 zh-rCN 与默认）。
- `values-night/strings`? 没有；`drawable-night` 对 `splash_background` 与 glass 仍有意义。
- `mipmap-anydpi/ic_launcher.xml` 中的 `<monochrome>` 需 API 33+ —— minSdk 35 下合法，保留可给 themed icon。

### 7.3 可删的遗留资源（可选，低风险）

- `mipmap-{hdpi,mdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png`（旧 legacy 启动图标，min 35 永远被 anydpi adaptive icon 取代；manifest 的 `@mipmap/ic_launcher` 解析到 anydpi）。**不要删** `ic_launcher_foreground.png`（adaptive icon 引用）与 `newpipe_tv_banner.png`（manifest:34）。
- `values-*/strings.xml` 的 `api23_requirement_dialog_*`（随 §2 方法删除；约 60+ 语言 × 3 条）；`settings_keys.xml:14` 对应 key。
- 因 `NotificationUtil` 旧分支删除而失去引用的 `downloads_storage_use_saf_title` / `no_appropriate_file_manager_message`（<Q 版）等字符串：**先 grep 再删**（`DownloadSettingsFragment` 等仍可能用）。
- `short_billion/million/thousand`（若仅 `Localization.shortCount` fallback 使用）——先 grep。
- 不要删 `app_language_key`（Localization 迁移仍读）、`storage_use_saf`（SettingMigrations 仍写；除非连迁移一起停）、`glass_*` 新资源。

---

## 8. 其它 Android 15+ 行为项

| 项 | 现状/证据 | 建议 |
|---|---|---|
| **dataSync FGS 6h 超时** | manifest:109 `FeedLoadService`、:113 WorkManager `SystemForegroundService`、:147 `DownloadManagerService`、:401 `RouterActivity$FetcherService` 均 `foregroundServiceType="dataSync"`；无 `onTimeout(int,int)` 重写（grep 0） | Android 15 target 35：24h 内累计 6h 后系统回调 `Service.onTimeout(startId, fgsType)`，几秒内不 `stopSelf` 会被强停。给 `FeedLoadService`/`DownloadManagerService`/`RouterActivity$FetcherService`（以及 WorkManager 的封装行为）补 `onTimeout`：保存/取消任务并 `stopSelf()`。`mediaPlayback` 的 PlayerService 不受此 6h 规则，但受其它 FGS 规则；`FOREGROUND_SERVICE_DATA_SYNC`/`MEDIA_PLAYBACK` 权限已在 manifest:12-13 ✓ |
| **`dataSync` 启动限制** | 各 Service 由 app 内 startForegroundService 启动；Android 15 对 target 35 的 `BOOT_COMPLETED` 限制 dataSync 从 boot 启动（本 app 无 boot receiver？grep 无） | 无 boot 启动，影响低；WorkManager 调度仍受系统允许场景约束 |
| **预测性返回** | §5 | target 35 未 opt-in 安全；target 36 前迁移 |
| **edge-to-edge** | §4 | 必须补 insets |
| **16 KB page size** | `app/src` 无 `jniLibs`/`.so`；`androidx.sqlite:sqlite-bundled` 等 AAR 可能携带 native `.so` | 用 `apkanalyzer`/`zipalign -c -P 16` 或 `readelf -l` 检查 release APK 的 `lib/*/*.so` 对齐（Android 15 16KB 设备）；无则标注 |
| **`usesCleartextTraffic="true"`** | manifest:40（feature commit 新加） | 非 Android 15 强制；建议改 `networkSecurityConfig` 仅允许 loopback/局域网（翻译本地后端）或明确文档化风险；HTTPS-only 的 DeepSeek 路径不受影响（docs 说明） |
| **`SYSTEM_ALERT_WINDOW` / 画中画** | PopupPlayerUi 用 `TYPE_APPLICATION_OVERLAY`（§2）；`Settings.canDrawOverlays` | Android 15 对 overlay 无新 target 限制；保持权限引导（§2 PermissionHelper 简化） |
| **通知权限** | `POST_NOTIFICATIONS`（manifest:14）+ `PermissionHelper:88` TIRAMISU 分支；`NotificationHelper.kt:151` O 分支 | min 35 下恒走 33+ 分支，简化即可；运行时权限仍需请求（API 33+） |
| **`trimMemory`/内存** | 无新要求 | 略 |
| **`ForegroundServiceType` 新 `mediaProcessing`** | 不适用（无该类服务） | 略 |
| **compileSdk 37 新 API** | `compileSdk=37`；源码未用 `BuildCompat`/36 guard | 不要误删未来 36/37 分支（当前 0 处）；lint NewApi 只对 minSdk 35 生效后，若用 36 API 要显式 `@RequiresApi(36)`/检查 |

---

## 9. 外部依据

- [Behavior changes: Apps targeting Android 15 or higher](https://developer.android.com/about/versions/15/behavior-changes-15)（edge-to-edge 强制、状态栏透明/`setStatusBarColor` 无效、3-button nav 80%/`setNavigationBarColor` 仍有效、cutout `DEFAULT/SHORT_EDGES/NEVER → ALWAYS`、dataSync 6h timeout）
- [Behavior changes: Apps targeting Android 16 or higher](https://developer.android.com/about/versions/16/behavior-changes-16)（target 36：`windowOptOutEdgeToEdgeEnforcement` 失效、预测性返回默认开启）
- [Add support for the predictive back gesture](https://developer.android.com/guide/navigation/custom-back/predictive-back-gesture)（AndroidX `OnBackPressedCallback` / `OnBackInvokedCallback` 迁移；Android 15 取消验证用开发者开关）

---

## 10. 建议实施顺序与风险

1. **P0（本轮，安全、机械、低风险）**：按 §2 删/简 SDK 分支：`DeviceUtils` → `ShareUtils` → `PopupPlayerUi` → `YoutubeHttpDataSource` → 焦点 hack（NewPipeRecyclerView/FocusOverlayView/SimpleWindowCallback/LiquidGlassBackdropView）→ `NewPipeSettings/DownloadSettingsFragment/StoredFileHelper/NoFileManagerSafeGuard/PermissionHelper` → `ContentSettingsFragment/Localization` → `ErrorActivity/Utility/MissionAdapter/订阅&通知 Worker/FeedLoadService/NavigationHelper` → `MainActivity.showApi23RequirementDialog`（含清 i18n keys，需脚本）→ 通知槽残余（按 lead 已改部分对齐）。**每步小 PR/每文件编译**：`./gradlew :app:compileDebugKotlin :app:compileDebugJavaWithJavac`（或 lead 的构建命令）。
2. **P0（本轮的独立大 PR）**：edge-to-edge insets（§4）。先做 MainActivity/toolbar/settings 的最小正路径，再全屏 controller 迁移，再逐 Activity 回归。**不要在 SDK 清理同一 PR 混改**（`VideoDetailFragment`/`MainActivity` 既在 §2 又在 §4；建议先做 §2 的纯死码，再单独改窗口）。
3. **P1**：删除 desugaring（独立 PR，带构建验证）；删未使用依赖（localbroadcastmanager/viewpager2/coil-compose/LeakCanary 之一；cardview 迁移单列）；解除 `navigation3/webkit/work` minSdk 24 版本限制（升级 PR，可后置）。
4. **P1**：`dataSync` FGS `onTimeout`；`usesCleartextTraffic` 收敛；清理 `api23_*`/旧通知等字符串。
5. **P2（target 36 前置）**：预测性返回迁移（§5）；`windowOptOutEdgeToEdgeEnforcement` 已删；`layoutInDisplayCutoutMode` 改 `ALWAYS`/insets。
6. **P2（中期技术债）**：ExoPlayer 2.19.1 → Media3；statesaver → SavedStateHandle/Bridge；stetho 替换；Accent/Theme Material 化。

**风险点**
- 删 SDK 分支时容易「连带删 import/字符串/方法」造成编译失败或残留引用：每步 `grep` 引用后删；`NotificationUtil` 的 `shouldUpdateBufferingSlot`/`NotificationPlayerUi` 联动尤其要小心。
- `DeviceUtils.shouldSupportMediaTunneling` 删条目后逻辑仍须覆盖 `PH7M_EU_5596` 等设备名项；**别把无 SDK 条件的设备黑名单错删**。
- `NewPipeRecyclerView` 删除 `tryFocusFinder` 会改变 <P 设备的焦点行为——但 min 35 无此类设备，安全；TV 焦点需回归（`FocusOverlayView`、`FocusAware*`）。
- `ShareUtils:327` 去掉 <33 Toast 后，Android 13+ 系统自带复制提示仍在；不要误删 `msg_copied`（可能其它处用）。
- `StoredFileHelper`/`NewPipeSettings` 简化后 `storage_use_saf` 旧值仍在用户 prefs 中；**SettingMigrations/旧数据迁移不要删**。
- edge-to-edge：`fitsSystemWindows` + 手动 padding + `FocusAwareCoordinator` 手动 padding + `CustomCollapsingToolbarLayout` 消费 insets 可能双 padding / 丢 insets；**务必真机 + 手势/三键/挖孔/分屏验证**。
- `setStatusBarColor` 在 A15 已无效：不要为了「保留玻璃状态栏色」去继续调它；用 toolbar 背景延伸到状态栏 + insets。
- 预测性返回：迁移时 MainActivity 的 `super.onBackPressed()` 自递归风险；`Dialog.onBackPressed` 在 opt-in 后不回调。
- 依赖：`coil-compose` 从 app 删后可能因 shared 未传递暴露而缺 `coil-core`？app 仍声明 `coil-network-okhttp`（依赖 coil-core/api），需编译确认；`LeakCanary` 只留一套需 debug 编译确认 `DebugApp.kt` 的 `leakcanary.LeakCanary` 提供者；`cardview` 迁移会改变 CardView 默认 margin/圆角，需视觉回归。
- 本报告未运行 Gradle；`desugar` 删除与 unused deps 删除需用真实构建验证（lead 已有 5m2s 构建基线）。

---

## 11. 验证清单（实现后）

- [ ] `./gradlew :app:assembleDebug` / `:app:lintDebug`（NewApi 在 minSdk 35 下不再豁免已删 guard）；release R8 不报 missing class。
- [ ] grep 确认 `Build.VERSION.SDK_INT` 只剩：`DeviceUtils` 的 `>= 26` 已去、诊断输出、以及（未来）`>=36`；`@RequiresApi` 0 处；`@TargetApi` 0。
- [ ] 生命周期回归：冷启动 → Main（feed）→ drawer → channel（Tab/fits）→ search（back/IME）→ video detail（内嵌 → 全屏 → 退出）→ popup → mini player 展开/折叠 → queue activity → settings → 翻译设置（键盘）→ 下载/错误/ReCaptcha → 旋转/分屏/多窗口/TV。
- [ ] 手势导航（内容不顶状态栏、不压手势条）、3-button nav（底部按钮可点、不被 nav bar 盖）、挖孔屏、IME（翻译设置页输入框）、全屏进出图标/系统栏恢复、TV 遥控 back、Drawer 打开 back。
- [ ] 通知：Android 15 上播放器通知的自定义两个动作（4/5 槽）正常；buffering 更新正常；`FeedLoadService`/下载 `dataSync` 超时无 ANR/强杀（模拟 `onTimeout` 或 adb `am kill` 不可测，可用 `adb shell cmd activity ...` 或代码评审）。
- [ ] 资源：`aapt2 dump resources` 确认 `mipmap/ic_launcher` 仍解析到 adaptive icon；各 density 图标；night 切换后玻璃/夜间 drawable 生效；无 missing resource（尤其删掉 `v27/v29/v35`、旧 splash）。
- [ ] 依赖：`./gradlew :app:dependencies --configuration debugRuntimeClasspath | grep -E 'localbroadcast|viewpager2|cardview|leakcanary|desugar'` 确认已删；APK `apkanalyzer files list` 无意外库；APK 大小变化记录。
- [ ] 16KB：`zipalign -c -P 16 -v 4 app-debug.apk`（或 `readelf -l` 检查 lib/*.so）。
- [ ] 若做 predictive back：manifest `enableOnBackInvokedCallback=true`，Android 15 模拟器上 all back paths（含 Dialog、Drawer、mini player、全屏、搜索、ReCaptcha）无崩溃、动画正确。

---

## 12. 行号速查 / 附录

### 12.1 审计基线文件（HEAD `c5bf050`；`app/src/main` 下简写）

- SDK_INT（59）：`DeviceUtils.java:55,61,67,73,79,86,94,162,300,311`；`NotificationUtil.java:103,140,212`；`PopupPlayerUi.java:270,546,559`；`ShareUtils.java:186,253,327`；`PermissionHelper.java:88,120`；`Localization.java:186,471`；`VideoDetailFragment.java:1996,2016`；`MainActivity.java:1031`；`RouterActivity.java:770`；`NotificationSlot.java:73,91`；`NotificationHelper.kt:151,179`；`FeedLoadService.kt:170,176`；`SubscriptionImportWorker.kt:184,192`；`SubscriptionExportWorker.kt:87`；`NotificationWorker.kt:89`；`NotificationsSettingsFragment.kt:118`；`NotificationActionsPreference.java:47`；`ContentSettingsFragment.java:44`；`DownloadSettingsFragment.java:64`；`NewPipeSettings.java:106`；`StoredFileHelper.java:545`；`NoFileManagerSafeGuard.java:32`；`NavigationHelper.java:706`；`ErrorActivity.kt:52`；`Utility.java:221`；`MissionAdapter.java:378`；`YoutubeHttpDataSource.java:848`（`Util.SDK_INT`）；`LiquidGlassBackdropView.kt:52`；`NewPipeRecyclerView.java:145`；`FocusOverlayView.java:261`；`SimpleWindowCallback.kt:26,31`（`@RequiresApi`）。
- shared（7，已处理）：`AndroidPopupPermissionActions.kt:21`；`AndroidNotificationActions.kt:26,29,38`；`AndroidDownloadStorageActions.kt:38`；`AndroidContentActions.kt:35,38`。
- 返回键：`MainActivity.java:583-650`；`VideoDetailFragment.java:696-739`；`VideoPlayerUi.java:1552-1589`；`SearchFragment.java:743-754`；`SettingsActivity.java:139-146`；`ReCaptchaActivity.java:128-132`；`FilePickerActivityHelper.java:47-56`（edge 改，勿动）；`FeedGroupDialog.kt:120-127,215-225`；`DownloadActivity.java:88`；`ErrorActivity.kt:119`；`BackPressable.java`；`OnKeyDownListener.java`。
- 系统栏/insets：`styles.xml`（HEAD :33-34,:62-63,:139,:148,:173,:184；合并后见工作树）；`VideoDetailFragment.java:1986-2039`；`MainPlayerUi.java:193-206,478-489`；`FocusAwareCoordinator.java:89-103`；`CustomCollapsingToolbarLayout.java:39`；`fitsSystemWindows`：`activity_player_queue_control.xml:8`、`layout-land/activity_player_queue_control.xml:8`、`drawer_header.xml:25`、`fragment_channel.xml:20,27`、`player.xml:140`。
- 依赖：`app/build.gradle.kts:109-113,219-220,230,235,242,251,265-266,290,315-317`；`gradle/libs.versions.toml:17,24,41-42,44,48,51,65,79-81,85,89,99,111,155,172-174,183`。
- 资源：`values-v27/styles.xml`、`values-v29/styles.xml`、`values-v35/styles.xml`（均 HEAD 存在，工作树已删）；`drawable-v23/splash_background.xml`、`drawable-night-v23/splash_background.xml`（已删）；`mipmap-anydpi-v26/ic_launcher.xml`（已迁 `mipmap-anydpi/`）；`values-night/styles.xml`（已删）；`values-night/colors.xml`（留）；`drawable-night/*`（留）。
- Manifest：`app/src/main/AndroidManifest.xml:6-14`（权限）、`:31-42`（application：`usesCleartextTraffic` :40）、`:43-54`（MainActivity）、`:64-83`（PlayerService mediaPlayback）、`:96-100`（SubtitleTranslationSettings）、`:107-114`（dataSync services）、`:146-147`（DownloadManagerService）、`:399-402`（RouterActivity$FetcherService）。
- FGS：`FeedLoadService.kt`、`us/shandian/giga/service/DownloadManagerService.java`、`RouterActivity.java:399` 对应；无 `onTimeout`。
- 调试入口：`app/src/debug/java/org/schabi/newpipe/debug/SubtitleGlassPreviewActivity.kt:31-42`（debug-only，无 insets；manifest debug 已注册 exported=true，安全提醒：debug 构建才存在）。

### 12.2 变更后复核命令（示例）

```powershell
cd D:\NEWPIPE\NewPipe
# 残余 SDK_INT
Get-ChildItem -Recurse app\src\main\java,shared\src\androidMain -Include *.java,*.kt |
  Select-String -Pattern 'Build\.VERSION\.SDK_INT|Util\.SDK_INT|@RequiresApi|@TargetApi'
# 返回键旧实现
Get-ChildItem -Recurse app\src\main\java,shared\src\androidMain -Include *.java,*.kt |
  Select-String -Pattern 'onBackPressed|OnBackPressedDispatcher|onBackInvokedDispatcher|enableOnBackInvokedCallback'
# 系统栏旧 API
Get-ChildItem -Recurse app\src\main\java -Include *.java,*.kt |
  Select-String -Pattern 'setSystemUiVisibility|setStatusBarColor|setNavigationBarColor|layoutInDisplayCutoutMode'
```

### 12.3 本轮审计未做的事（诚实边界）

- 未运行 Gradle/未真机验证；`insets` 双 padding、fitsSystemWindows 行为、fitted cutout、FGS onTimeout、16KB page size 均为「需验证」。
- 未审计 `desktopApp`/`iosApp`（非 Android）。
- 未对所有 `androidx.*` 版本做升级评估（只给出版本上限注释解除项）。
- 未对 release 混淆/资源压缩后的 `api23_*` 等资源做 shrink 验证。
