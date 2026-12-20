# NewPipe Android UI 主题（液态玻璃）与字幕翻译管线调研报告

- 调研对象：`D:\NEWPIPE\NewPipe`，HEAD `d7c503642a919a7c1575d0d981384d32ab1bc750`（2026-12-19，upstream `dev`）。
- 性质：只读代码调研；未修改 NewPipe 源码、未编译、未跑设备。文中行号全部对应 **HEAD 提交 `d7c5036` 的原始文件**（调研时用 `git show HEAD:<path>` 复核过关键行）。
- ⚠️ 并发改动提示：调研进行中已有其他协作者修改工作树（截至落盘时 `git status` 约 59 个文件：`styles.xml`、`colors.xml`、`attrs.xml`、`player.xml`、`fragment_video_detail.xml`、`drawer_header.xml`、`VideoPlayerUi.java`、`MainFragment.java`、`FeedFragment.kt` 等）。**实现/评审时请以 `git show HEAD:<path>` 的本报告行号定位基线，再用 `git diff` 对齐当前改动**；本报告不代表工作树当前内容。
- 环境事实：AGP `9.5.2`、Gradle `9.9.1`、compileSdk 37 / minSdk 23 / targetSdk 35；本机没有 Gradle 依赖缓存，无法用 `javap` 验证三方类签名。ExoPlayer API 结论来自仓库内真实调用 + 官方 2.19.1 文档（见 §2.9 引用）；标「待验证」的项需实现时编译/真机确认。
- 阅读顺序：§0 一页结论 → §1 目标 A → §2 目标 B → §3 分阶段清单 → §4 验证清单 → §5 待确认项 → §6 行号速查。

---

## 0. 一页结论

### 0.1 实际打包的 UI 栈（先排除干扰项）

| 结论 | 证据 |
|---|---|
| `app` 模块是 **Java + Android View/XML + AppCompat**，Material Components 只用了少量控件（NavigationView、TabLayout、AppBarLayout、FAB、ShapeableImageView、Chip），**没有 Compose 页面**。`app/src` 下 `@Composable`/`androidx.compose`/`setContent` 命中数为 0。 | `app/build.gradle.kts:223-320` 依赖表；`app/src/main/res/layout` 113 个 XML；`MainActivity.java:169-180` 用 ViewBinding + `setContentView` |
| **不存在 `themes.xml`**。主题全部是 `app/src/main/res/values/styles.xml` 里的 `<style>`，基类为 **`Theme.AppCompat.DayNight.NoActionBar`**（不是 `Theme.MaterialComponents`/`Material3`），另有 `values-v27/29/35/styles.xml`、`values-night/styles.xml`、`styles_services.xml`、`styles_misc.xml`。 | `styles.xml:17`、`:26-47`、`:50-71`、`:74-87`；`values-v27/styles.xml`、`values-v35/styles.xml`；`styles_services.xml` |
| Compose 在 **`shared` KMP 模块**（52 个 `@Composable` 源文件，Material3 + Koin + Navigation3），`app` 依赖 `projects.shared` 只是复用其平台/设置能力；`shared` 声明的 `net.newpipe.app.ComposeActivity` 是 `exported=false`，app 里**只有 About 页面**通过 `NavigationHelper.java:686-688` → `ContextKt.navigateTo(Destination.About)` 进入 Compose。Settings 仍是 Java XML（`NavigationHelper.java:690-694` 明确 TODO）。`desktopApp`/`iosApp` 与本任务无关。 | `settings.gradle.kts` 末尾 `include(":app")/:desktopApp/:shared`；`shared/src/androidMain/AndroidManifest.xml:9-12`；`shared/src/androidMain/kotlin/net/newpipe/app/ComposeActivity.kt:23-56`；`NavigationHelper.java:686-694` |
| 因此 A 目标的「全局主题」= 改 `app/src/main/res/values*/styles.xml` + `ThemeHelper` + XML 布局/drawable，**不涉及** Compose。若要 About 页视觉一致，需要另外改 `shared/src/commonMain/kotlin/net/newpipe/app/theme/*`（`Color.kt`、`Theme.kt`、`ServiceTheme.kt`）——本报告不展开。 | 同上 |
| 播放器是 **legacy ExoPlayer 2.19.1**（`com.google.android.exoplayer2.*`），不是 Media3。字幕 View 直接是 `com.google.android.exoplayer2.ui.SubtitleView`。 | `gradle/libs.versions.toml` `exoplayer = "2.19.1"`；`player.xml:24-29`；`VideoPlayerUi.java:60` 等 import |
| 主题是**服务相关**的：`ThemeHelper.getThemeForService` 按 `serviceId` 选 `LightTheme.YouTube` / `DarkTheme.SoundCloud` 等 15 个 overlay，它们只覆盖 `colorPrimary/colorAccent`（`styles_services.xml`）。新增玻璃 token 放进 3 个基础主题即可被全部服务主题继承。 | `ThemeHelper.java:125-180`、`:416-435`；`styles_services.xml:4-19` 等 |
| 有 **Light / Dark / Black 三套**（`BlackTheme` 继承 `DarkTheme`，只覆盖背景/卡片色）；`values-night/colors.xml` 只覆盖 `contrastColor/defaultIconTint` 两个值。`ThemeHelper.setDayNightMode` 让 AppCompat 决定 uiMode；**新增颜色必须同时配 Light/Dark/Black 三份**，否则会漏。 | `styles.xml:26-87`；`values-night/colors.xml:4-5`；`ThemeHelper.java:322-333` |
| system bar 现状：主界面不是 edge-to-edge，`values-v35/styles.xml:6-7` 还显式 `windowOptOutEdgeToEdgeEnforcement=true`；全屏播放器单独操作 system UI flags。 | `values-v35/styles.xml:6-9`；`VideoDetailFragment.java:2001-2039`；`MainPlayerUi.java:479-487` |

### 0.2 两句话方案

- **A（液态玻璃）**：不改主题父级、不做全站 rebuild。先加一组 `glass_*` 主题属性（Light/Dark/Black 三套）+ 通用圆角半透明/高光描边 drawable；替换 6 类「表面」：窗口背景、toolbar/tab/drawer、列表项（17 个 `itemRoot` 布局 + 7 处 `CardView`）、视频详情两个 layout 变体、播放器控制层与队列、设置与 dialog/popup/bottom-sheet。**真模糊只做增强**：API 31+ 用 `RenderEffect` 做「背景快照模糊」小面积面板 / dialog window blur，API 23–30 和低端机自动退回多层半透明+渐变+描边——核心观感不依赖模糊。播放器始终用固定深色玻璃，不随浅色主题变白。预计 **~20–25 人日**（demo 可用 4–6 天，但全覆盖+可读性+回归才是大头）。
- **B（字幕翻译）**：**不要改 ExoPlayer 的选轨逻辑**。在 `VideoPlayerUi.onCues`（`1473-1476`）把原始 cues 交给一个挂在 `Player` 上的 `SubtitleTranslationController`；原文先原样 `setCues`（零延迟、不破坏现有行为），异步批量翻译完成后用 `Cue.buildUpon().setText(原文 + "\n" + 译文).build()` 生成展示 cues 再 `setCues`。controller 放在 `Player`/Player 持有的对象里（不在 Activity/Fragment/UI 里），负责 epoch 取消、LRU+可选 Room 缓存、状态机、主线程回写、UI 重连快照；UI 只做渲染和「翻译中/失败·重试」胶囊。核心约束：`onCues` **只给当前活跃 cues**（空列表=清除，不是全量时间轴），所以纯 UI 拦截是「出现即译」，批处理只能合并短窗口内/同 cue group 的文本；预翻译需另行预取字幕文件（Phase 3）。

---

## 1. 目标 A：液态玻璃（Liquid Glass）全局改造图景

### 1.1 现状：主题与颜色体系

**主题定义（`app/src/main/res/values/styles.xml`）**

| 行 | 内容 | 改造要点 |
|---|---|---|
| 3-14 | `OpeningTheme`（splash，`parent=Theme.AppCompat.DayNight.NoActionBar`，`windowBackground=@drawable/splash_background`） | 启动页保持；若要玻璃感，仅改 `values-night/styles.xml:4-7` 的 nav bar 与 splash 背景，优先级低 |
| 16-23 | `Base.V21`：`actionColor=@color/white`、`floatingActionButtonStyle`、`toolbarSearchColor=@color/white`、`colorControlActivated` | **`actionColor` 三套主题恒为白色**（被 `styles_misc.xml:71-79` `ToolbarTheme`、`:65-67` FAB、`mission_item*.xml` 使用）。所以浅色主题下 toolbar 一直是「彩色底 + 白图标」。做中性浅色玻璃 toolbar 必须先动这里，风险高（见 §1.7） |
| 26-47 | `LightTheme`：`colorPrimary=light_youtube_primary_color`(=`#e53935`)、`colorAccent`、`android:windowBackground=@color/light_background_color`(`#EEEEEE`)、`windowBackground`(自定义 attr，color)、`separator_color`、`contrast_background_color`、selector、`toolbar_shadow`、`progress_horizontal_drawable`、`card_item_background_color`、`card_item_contrast_color`、`border_color`、`dashed_border` | 在此追加全部 `glass_*` 新 attr；`android:windowBackground` 换新 `@drawable/bg_window_backdrop` |
| 50-71 | `DarkTheme`：`#222222` 底、`#313131` 卡片、`#474747` 对比色、`border #33FFFFFF` | 同上配深色玻璃 token |
| 74-87 | `BlackTheme`（`parent=DarkTheme`）：`#000000` 底、`#0F0F0F` 卡、`#202020` 对比色、`border #25FFFFFF` | 玻璃表面要显式配黑版，否则继承 Dark 的灰玻璃在纯黑上发灰 |
| 89-120 | `LightDialogTheme` / `DarkDialogTheme` / `*MinWidthTheme`：`windowBackground=@color/light_dialog_background_color`(`#EEEEEE`) / `dark_dialog_background_color`(`#424242`)，`colorPrimary/Accent` | 换 `@drawable/bg_glass_dialog`；这 4 个样式被 `ThemeHelper.getDialogTheme/getMinWidthDialogTheme` 全局引用（`DownloadDialog.java:215`、`PlaylistCreationDialog.java:50,55`、`FeedGroupDialog.kt:108`、`FeedGroupReorderDialog.kt:43`、`SelectChannelFragment.java:64`、`SelectFeedGroupFragment.java:64`、`SelectKioskFragment.java:49`） |
| 122-133 | `LightSettingsTheme/DarkSettingsTheme/BlackSettingsTheme`，只覆盖 `colorAccent` | 加 `preferenceTheme` / 玻璃设置页样式在这里挂 |
| 135-156 | RouterActivity 透明主题 | 不动 |

**主题解析入口（`app/src/main/java/org/schabi/newpipe/util/ThemeHelper.java`）**

- `setTheme`：`:59-76` → `context.setTheme(getThemeForService(...))`。调用方：`MainActivity.java:149-150`、`SettingsActivity.java:90`（走 `getSettingsThemeStyle`）、`DownloadActivity`、`PlayerService.java:93`、`PlayQueueActivity.java:93-95`、`ErrorActivity.kt:70-71`、`RouterActivity.java:121-122`、`ReCaptchaActivity.java:71`、`DownloadDialog.java:215` 等。
- `getThemeForService`：`:125-180`；Light/Dark/Black 选择在 `:134-153`，服务 overlay 拼名在 `:159-179`，映射表在 `:416-435`。
- `getSettingsThemeStyle`：`:183-213`；`getDialogTheme`：`:100-102`；`getMinWidthDialogTheme`：`:111-114`；`isLightThemeSelected`：`:84-91`；`resolveColorFromAttr`：`:222-231`；`setDayNightMode`：`:318-333`。
- 结论：**全局生效的注入点就是 `styles.xml` 的 3 个 base 主题 + `ThemeHelper` 的 1 个新 helper**；不需要在每个 Activity 里 `setTheme`。

**颜色资源（`app/src/main/res/values/colors.xml`）**

- Light：`:12-25`（底 `#EEEEEE`、dialog 底 `#EEEEEE`、卡 `#F8F8F8`、对比 `#E9E9E9`、边框 `#33000000`、ripple `#48868686`、selected `#2a868686`、shadow `#5a000000`）。
- Dark：`:27-41`（底 `#222222`、dialog `#424242`、卡 `#313131`、对比 `#474747`、边框 `#33FFFFFF`）。
- Black：`:43-50`。
- 杂项硬编码：`duration_background_color #aa000000`、`duration_text_color #EEFFFFFF`、`video_overlay_color #64000000`、`queue_background_color #af000000`、`drawer_header_font_color #F2FFFFFF`、`subscribe_*` 等（`:52-66`）。**注意这些硬编码在浅色页面上也是黑底白字**（列表缩略图时长、播放器）；不要全局替换成浅色。
- `values-night/colors.xml:4-5` 仅把 `contrastColor/defaultIconTint` 改成白；其余靠主题选色。

**自定义属性（`app/src/main/res/values/attrs.xml:4-20`）** 已有：`progress_horizontal_drawable`、`toolbar_shadow`、`selector`、`checked_selector`、`focused_selector`、`dashed_border`、`actionColor`、`separator_color`、`contrast_background_color`、`windowBackground`（**`format="color"`**）、`colorPrimary`、`toolbarSearchColor`、`card_item_background_color`、`card_item_contrast_color`、`border_color`。新 token 直接加在这里。

**API 级别增量（必须一起改，不然新主题会丢）**

- `values-v27/styles.xml:6-18`：nav bar 透明 + `windowLightNavigationBar`（Light true / Dark false / Black 继承 Dark）。
- `values-v29/styles.xml:5-19`：`android:enforceNavigationBarContrast=false`。
- `values-v35/styles.xml:6-9`：`android:windowOptOutEdgeToEdgeEnforcement=true`（target 35 的 opt-out）。**若要把 toolbar 做成真·内容上方悬浮玻璃（edge-to-edge），必须去掉这个 opt-out 并给所有页面补 insets；这一步单独排期，可放 Phase 2，不要和玻璃换肤混在一个 PR。**
- `values-night/styles.xml:4-7`：仅 OpeningTheme nav bar。

### 1.2 页面/布局清单（玻璃改造要覆盖的表面）

| 区域 | 关键文件:行 | 现状 | 玻璃目标 |
|---|---|---|---|
| 主界面壳 | `activity_main.xml:11-28`（`fragment_holder` 顶部 margin=`?attr/actionBarSize`；`fragment_player_holder` 是 `CustomBottomSheetBehavior` 的 mini/full player，`:21-28`） | 普通 Coordinator + 底部 sheet | 保留几何；窗口底换 backdrop + 玻璃 toolbar；player sheet 见下 |
| Toolbar | `toolbar_layout.xml:9-24`（`:13 android:background="?attr/colorPrimary"`、`:16 android:theme="@style/ToolbarTheme"`） | 服务纯色底 + 白字 | `@drawable/bg_glass_toolbar`（服务色半透明 + 高光描边）；**图标保持白**（`actionColor` 白）。如要中性浅玻璃，见 §1.7 风险 |
| 搜索栏 | `toolbar_search_layout.xml` | 内嵌在 toolbar | 跟随 toolbar；输入框背景改玻璃 pill |
| Drawer | `drawer_layout.xml:2-10`（`:8 android:background="?android:attr/windowBackground"`）；`drawer_header.xml`（`:7 background=?colorPrimary`、`:14 @drawable/background_header`、`:67 drawer_header_bottom_background`、`:103 箭头`） | 不透明 window 底；header 图片 + `#F2FFFFFF` 白字 | NavigationView 背景换 `@drawable/bg_glass_drawer`；加 `app:itemShapeAppearance` 圆角 pill、`app:itemShapeFillColor`（选中玻璃）、`itemTextColor/IconTint`、`itemRippleColor`；header 保留白字，在图片上加 scrim |
| Feed tabs | `fragment_main.xml:9-17`（`:13 background=?attr/colorPrimary`）；**`MainFragment.java:246-256` 运行时又覆盖** `tabLayout.setBackgroundColor(...)`、icon/indicator 颜色 | 顶部：colorPrimary + 白图标；底部：windowBackground + accent 图标（`MainFragment.java:248-256`） | **必须同时改 XML 和 Java**，否则运行时覆盖 XML。新 attr `glass_tab_background`：顶部服务色半透明玻璃，底部透明/玻璃条 |
| 列表项（17 个 `itemRoot` 布局） | `list_stream_item.xml:6-12`、`list_stream_card_item.xml:12-18`、`list_stream_grid_item.xml:7-13`、`list_channel_{card,grid,item,mini}_item.xml`、`list_playlist_{card,grid,item,mini}_item.xml`、`list_comment_item.xml:13`、`list_stream_playlist_{card,grid,item}.xml`、`list_channel_card_item.xml:6-12` 等；另有 `layout-land/list_stream_card_item.xml`、`layout-large-land/` 变体 | **普通列表项现在没有卡片底**，只有 `android:background="?attr/selectableItemBackground"`（ripple）；`card_item_*` 属性只用于 Feed Group 的 7 个 `CardView`（如 `feed_group_card_item.xml:2-13`、`feed_group_card_grid_item.xml:12,35`） | 用一个 `style/GlassListItem`（圆角背景 `bg_glass_card` + `foreground` ripple + 外边距 + `clipToOutline`）套到 17 个 item 根布局；Feed Group 的 `CardView` 改 `MaterialCardView`/调 `cardBackgroundColor=?attr/card_item_background_color`、`cardElevation=0`、圆角；`card_item_contrast_color`（`feed_group_*` 内部）随主题自动换 |
| 空态/评论/播放队列 | `list_empty_view.xml`、`list_empty_view_subscriptions.xml`、`fragment_comments.xml`、`list_comment_item.xml`、`play_queue_item.xml`、`activity_player_queue_control.xml:10-29` | 普通背景 | 空态可加玻璃卡片；播放队列是深色（白字 `PlayQueueItemTitle`，`styles_misc.xml:58-63`），只能深色玻璃 |
| 视频详情（竖屏） | `fragment_video_detail.xml`：`:8 windowBackground`；`:16-22 AppBarLayout 透明`；`:30-35` 缩略图黑底；`:144-147 player_placeholder`；`:153-158 detail_content_root_layout`；`:160-168` 标题；`:316` details_panel；`:403-408` 控制条；`:554-559` 分隔线；`:581-597` ViewPager/TabLayout（`:594 tabBackground=?attr/windowBackground`）；`:601-606 overlay_layout（`:605 alpha .9`，`:606 windowBackground`） | 扁平色块；详情区无卡片 | 详情头部（标题/上传者/数据）包一层 `bg_glass_panel`；控制条 `bg_glass_panel`；标题区外 margin/圆角；TabLayout 换玻璃底；overlay 保留 scrim 再叠玻璃 |
| 视频详情（大屏横屏） | `layout-large-land/fragment_video_detail.xml`（`:8`、`:155 player_placeholder`、`:166 detail_content_root_layout`、`:606-611 tab_layout`） | 独立布局，**必须同步改**，漏掉会在大屏破功 | 同竖屏，按双栏调 padding/圆角 |
| 播放器控制层 | `player.xml`（831 行）：`:7` 根黑底；`:24-29 SubtitleView`；`:31-45` 上/下 30dp 渐变阴影；`:58-62 playbackControlsShadow`（`video_overlay_color`）；`:96-300` 顶部/主控制；`:305-320 captionTextView`（`:310 selectableItemBackground`、`:317 白字`）；`:468-476 bottomControls`；`:489-499 章节 seekbar`；`:596-602 itemsListPanel`（`:600 @color/queue_background_color`）；`:718-726 player_overlays/loading_panel`；`:745+` 音量/亮度 oval | 深色渐变覆盖层；按钮/文字硬编码白（`player.xml` 24 处硬编码色） | **播放器永远用固定深色玻璃**（不随 Light 主题变白）：caption/quality/audio/resize/speed 等文字按钮改 `bg_glass_chip_dark`（`:310` 等 `selectableItemBackground` 移到 foreground）；`itemsListPanel` 改 `bg_glass_panel_dark`；底部控制条可加圆角玻璃条；seekbar/进度色保留 |
| 播放器 Java 硬编码 | `VideoPlayerUi.java:185-187`（seekbar 红）、`:859`/`:897`（loading 黑/透明）、`VideoDetailFragment.java:1598-1603`（时长底）、`:2108-2114`（控件背景设透明）、`MainFragment.java:248-256`、`ChannelFragment.java:392`（subscribe blend）、`MainPlayerUi.java:479-487` | 主题管不到 | 逐一核对，仅改与玻璃冲突的；不要动视频可读性底色 |
| 设置 | `settings_layout.xml:10-22`（include `toolbar_layout` + `settings_fragment_holder` marginTop）；`SettingsActivity.java:90-101`；`BasePreferenceFragment.java:22-48`（`PreferenceFragmentCompat`，`:38-40 setDivider(null)`）；`settings_category_header_layout.xml:7-17`（`:10 contrast_background_color`、`:15 toolbar_shadow`）；`AppearanceSettingsFragment.java` | 默认 AndroidX Preference 行，无自定义 `preferenceTheme`（全仓库 0 命中），纯 `windowBackground` + accent | 加 `preferenceTheme` overlay（或在 `BasePreferenceFragment.onViewCreated` 给 `getListView()` 设透明底 + `RecyclerView.ItemDecoration` 卡片间距）；`settings_category_header_layout` 改玻璃分隔；`settings_layout` 工具栏自动玻璃；新翻译设置页挂这里（见 §2.6） |
| Dialog | `styles.xml:89-133`；`PlaybackParameterDialog.java:146-152` 用 `AlertDialog.Builder(requireActivity())`（**不走** `getDialogTheme`，走 activity theme 的 `alertDialogTheme`）；`LoadingDialog.java:39` 同 | `windowBackground` 纯色 `#424242/#EEEEEE`；`AlertDialog` 用系统默认 | 4 个 `*DialogTheme` 换 `bg_glass_dialog`；**给 Light/Dark/Black base 主题加 `alertDialogTheme`** 指向玻璃 AlertDialog 样式，才能覆盖 PlaybackParameterDialog/LoadingDialog；`android:backgroundDimAmount` 调到 0.35–0.5 |
| PopupMenu | `styles_misc.xml:69 DarkPopupMenu`、`:78 ToolbarPopupTheme`、`:71 ToolbarTheme`；`VideoPlayerUi.java:189-195`：quality/audio/caption 用 `new PopupMenu(themeWrapper, ...)`（`themeWrapper=DarkPopupMenu`），但 **playbackSpeedPopupMenu 用 `new PopupMenu(context, ...)`**（`:194`） | 默认 popup 底 | 在 `DarkPopupMenu` 与 activity theme 的 `popupMenuStyle` 同时设 `android:popupBackground=@drawable/bg_glass_popup`；只改 `DarkPopupMenu` 会漏掉倍速菜单 |
| Bottom sheet / queue | 无 `BottomSheetDialogFragment`；mini/full player 是 `activity_main.xml:21-28` 的 `FragmentContainerView` + `CustomBottomSheetBehavior`，`VideoDetailFragment.java:2344-2364` 接管 `BottomSheetBehavior`；队列是 `player.xml:596-602` 的 `itemsListPanel`；`PlayQueueActivity` 是独立 Activity（`PlayQueueActivity.java:92-108`、`activity_player_queue_control.xml:10-29`） | 队列 panel 黑半透明 `#af000000` | 队列 panel 改深色玻璃（`bg_glass_panel_dark` + 可选背景快照模糊）；`PlayQueueActivity` 的 `Toolbar` 走 `ThemeHelper.setTheme`，改 styles 自动生效（`activity_player_queue_control.xml:23 background=?attr/colorPrimary` 需改成玻璃） |

### 1.3 推荐 token 与 drawable（最小侵入）

**新增 attrs（`values/attrs.xml`，沿用现有命名风格）**

```xml
<attr name="glass_surface_color" format="color"/>        <!-- 普通玻璃面板填充（Light: #B3FFFFFF, Dark: #B3262626, Black: #B30A0A0A） -->
<attr name="glass_surface_strong_color" format="color"/> <!-- 选中态/胶囊（Light: #CCFFFFFF, Dark: #CC333333） -->
<attr name="glass_border_color" format="color"/>         <!-- 高光描边（Light: #66FFFFFF, Dark: #33FFFFFF） -->
<attr name="glass_highlight_color" format="color"/>      <!-- 顶部 specular 渐变起点 -->
<attr name="glass_scrim_color" format="color"/>          <!-- 底部/顶部对比 scrim -->
<attr name="glass_toolbar_background" format="reference"/> <!-- drawable -->
<attr name="glass_tab_background" format="reference"/>
<attr name="glass_card_background" format="reference"/>
<attr name="glass_dialog_background" format="reference"/>
<attr name="glass_chip_background" format="reference"/>
<attr name="glass_popup_background" format="reference"/>
```

三套主题各配一份（Light/Dark/Black）。**注意**：`attrs.xml:13` 既有的自定义 `windowBackground` 是 `format="color"`，被 `fragment_video_detail.xml:44,606`、`:594 tabBackground` 当颜色用；**不要把它改成 drawable**。`android:windowBackground` 指向新 `@drawable/bg_window_backdrop`，旧 `windowBackground` 颜色保留。这是最容易踩的兼容坑之一。

**新增 dimens（`values/dimens.xml`）**：`glass_radius_sm 14dp`、`glass_radius_md 20dp`、`glass_radius_lg 28dp`、`glass_radius_pill 999dp`、`glass_stroke 1dp`、`glass_item_gap 8dp`、`glass_blur_radius 20dp`。

**新增 drawable（全部可用 `?attr/...` 引用主题色）**

- `bg_glass_panel.xml` / `bg_glass_panel_light.xml`：`<shape rectangle>` 圆角 `glass_radius_md`、`solid=?attr/glass_surface_color`、`stroke=glass_stroke ?attr/glass_border_color`。要顶部高光时用 `layer-list`：底层 shape + 上层纵向 `gradient`（`?attr/glass_highlight_color` → transparent）。
- `bg_glass_card.xml`：圆角 `glass_radius_sm/md`，用于列表项。
- `bg_glass_chip.xml` / `bg_glass_chip_dark.xml`：pill；后者固定深色（`#66000000` 填充 + `#33FFFFFF` 描边），播放器专用。
- `bg_glass_toolbar.xml`：白色/黑色基础 shape + `android:backgroundTint="?attr/colorPrimary"` 的技术路线可保留服务品牌色（`View.backgroundTint` 会同时乘 alpha；描边用 toolbar 的 `android:foreground` 单独一层高光）。**不要**在 `<solid>` 里直接写 `?attr/colorPrimary`（无 alpha 会变实色）。
- `bg_glass_nav_item.xml`：`<selector>`：`state_checked` → `?attr/glass_surface_strong_color` 圆角 pill；默认透明。
- `bg_glass_dialog.xml`：`<inset android:inset="16dp"><shape 圆角 glass_radius_lg + solid + stroke/></inset>`。
- `bg_glass_popup.xml`：圆角 `glass_radius_md` + 半透明 + stroke。
- `bg_window_backdrop_light/dark/black.xml`：`<layer-list>`：底层原 `light/dark/black_background_color`，叠一层低对比径向/线性渐变（中性色；避免把服务色写死在 drawable 里）。目的是给半透明表面提供可读的底，不喧宾夺主。
- 可选 `bg_glass_drawer.xml`、`bg_glass_toolbar_search.xml`。

**新增 Java/Kotlin（可选，用于模糊）**

- `org.schabi.newpipe.views.GlassBackdropHelper`（或 `util/GlassBlurHelper.kt`）：
  - `fun blurBehind(target: View, radiusPx: Float)`：API 31+ 才执行；取目标在根布局中的矩形 → 将背后的内容（**不含目标自身**）画/截成 Bitmap（`View.draw(Canvas)` offscreen 或 `PixelCopy`）→ 放到目标的 `ImageView` 背景（`setRenderEffect(RenderEffect.createBlurEffect(rx, ry, Shader.TileMode.CLAMP))`）→ 用 `ViewOutlineProvider` 圆角裁剪 → 上面盖半透明 tint + 描边。**仅在滚动停止/内容变化后节流刷新（例如 150–300ms debounce，或 onScrollStateChanged=IDLE 时）**；不要每帧重算。
  - `fun applyDialogBlur(dialog: Dialog)`：API 31+ 且 `windowManager.isCrossWindowBlurEnabled` 为 true 时，`dialog.window?.addFlags(FLAG_BLUR_BEHIND); setBackgroundBlurRadius(radius)`；否则空操作（drawable 本身已是半透明玻璃）。放在 dialog `onStart` 或统一 `GlassDialog` helper。
  - 低端/降级条件：`Build.VERSION.SDK_INT < 31`、`ActivityManager.isLowRamDevice`、省电模式、`isCrossWindowBlurEnabled=false` → 直接跳过，返回 fallback。
  - **不要**对 `player.xml` 根布局/含 `SurfaceView` 的 ViewGroup 调 `setRenderEffect`：SurfaceView 是独立 surface，快照拿不到视频内容，会出现黑块；播放器只做深色半透明+渐变，不做真模糊。
  - 性能：只给「少量大面板」（toolbar、dialog、queue panel、bottom sheet）做快照模糊；**列表项、每个 chip 一律不做**；`RenderEffect` 需硬件加速；避免在 `onDraw` 里分配 Bitmap；缓存 Bitmap 复用；退出释放。
  - 兼容：Android 12+ 的 `Window.setBackgroundBlurRadius` 平台本身可能被厂商/省电禁用（`WindowManager.isCrossWindowBlurEnabled()`），必须 false 时无感退化。

### 1.4 最小侵入、全局生效的改造步骤（按 PR 切分）

**Phase A0 — token 与 drawable（无视觉风险，先合）**
1. `values/attrs.xml` 加 §1.3 attrs；`values/dimens.xml` 加玻璃尺寸。
2. `values/styles.xml` 在 `Base.V21.LightTheme`（26-47）、`Base.V21.DarkTheme`（50-71）、`Base.V21.BlackTheme`（74-87）各加 token 值；`values-v27/29/35` 不需要加（继承）。
3. 新增 drawable 文件；`styles_misc.xml` 的 `ToolbarTheme`（71-79）不改色，保持白图标。
4. `ThemeHelper`：若需要按服务 accent 动态算 toolbar 玻璃色，可加 `resolveGlassToolbarColor(context)`；否则纯 XML 属性即可。保持 `getThemeForService` 逻辑不动。

**Phase A1 — 全局壳（toolbar / tabs / drawer / 窗口底）**
5. `styles.xml` 三套主题：`android:windowBackground` → `@drawable/bg_window_backdrop_*`。
6. `toolbar_layout.xml:13`：`android:background="@drawable/bg_glass_toolbar"`（视方案加 `android:backgroundTint="?attr/colorPrimary"` 或新 attr）；保持 `ToolbarTheme` 白图标；`toolbar_search_layout.xml` 输入框 pill。
7. `fragment_main.xml:13` + **`MainFragment.java:246-256`** 同步换 `?attr/glass_tab_background` 与图标/indicator（`Color.WHITE` 顶部 / `colorAccent` 底部不变）。
8. `drawer_layout.xml:2-10` 加 `app:itemShapeAppearance`、`app:itemShapeFillColor`、`app:itemTextColor`、`app:itemIconTint`、`app:itemRippleColor`、`android:background="@drawable/bg_glass_drawer"`；`drawer_header.xml:7` 换 scrim 背景（保留 `drawer_header_font_color` 白字）。
9. `values-v35/styles.xml` **暂不动**（保持非 edge-to-edge）。后续 Phase A1b 再做 edge-to-edge：去掉 opt-out、`fragment_holder` 去掉 `layout_marginTop`、按 insets 给 toolbar/fragment 加 padding，并逐个页面回归（TV/横屏/手势导航）。这是一个独立风险项。

**Phase A2 — 列表/卡片（面积最大，机械但多）**
10. 新增 `values/styles_glass.xml`：`style name="GlassListItem"`，包含 `android:background="@drawable/bg_glass_card"`、`android:foreground="?attr/selectableItemBackground"`、`android:clipToOutline="true"`、`android:layout_marginLeft/Right/Bottom`（或 start/end）+ `android:backgroundTint` 不用。**把原来根布局的 `android:background="?attr/selectableItemBackground"` 改成 foreground，否则 ripple 被覆盖。**
11. 逐个套到 17 个 `itemRoot` 布局（清单见 §1.2），以及 `layout-land/list_stream_card_item.xml`；列表项内部已有自己的 padding（如 `list_stream_item.xml:12`），style 只加外边距+底，不改内部。
12. 7 个 `androidx.cardview.widget.CardView`（`feed_group_*.xml`）→ 建议换 `com.google.android.material.card.MaterialCardView`（material 1.11 可用）用 `app:cardBackgroundColor="?attr/glass_card_background"` 无法直接引用 drawable，改为 `?attr/glass_surface_color`/`card_item_background_color` + `app:strokeColor="?attr/glass_border_color"` + `app:strokeWidth="1dp"` + `app:cardCornerRadius="@dimen/glass_radius_md"` + `app:cardElevation="0dp"`；或保留 CardView，只改 `cardBackgroundColor/cardCornerRadius/cardElevation`，少一层描边。内部 `?attr/card_item_contrast_color`（`feed_group_card_item.xml:34` 等）由主题自动换。
13. `list_empty_view*.xml`、`fragment_comments.xml` 头部、`play_queue_item.xml` 可加面板底；队列保持深色玻璃。

**Phase A3 — 视频详情**
14. `fragment_video_detail.xml`：给 `detail_content_root_layout`（153-158）内的头部/元信息包 `bg_glass_panel`；`detail_control_panel`（403-408）换圆角玻璃条（加 margin/padding）；`detail_meta_info_separator` 等（554-559）用 `?attr/glass_border_color`；`tab_layout`（588-597）`app:tabBackground="@drawable/bg_glass_tab_bar"`（同时保留 `tabIconTint=?attr/colorAccent`）；`overlay_layout`（601-606）半透明玻璃 + 保留 scrim 保证可读；`layout-large-land/fragment_video_detail.xml` 同步（`:8,155,166,606-611`）。
15. `VideoDetailFragment.java:2003-2004`（showSystemUi 设 statusBar=colorPrimary）与玻璃 toolbar 统一：要么保持 colorPrimary（最省），要么改透明+由主题 `windowLightStatusBar` 控制图标；`MainPlayerUi.java:479-487` 全屏时透明保持。`VideoDetailFragment.java:2108-2114` 会把若干 controls 背景设透明——如果那里加了玻璃 drawable，会被运行时代码清掉，需检查或改条件。
16. `VideoDetailPlayerCrasher`（`:76-78` 用 `LightTheme/DarkTheme` 直接 inflate）无需改，基础主题已含 glass token。

**Phase A4 — 播放器控制层 / 队列**
17. `player.xml`：`captionTextView`（305-320）、`resizeTextView`（287-291）、`qualityTextView`（196-200）、`audioTrackTextView`（174-179）、`playbackSpeed`（210-214）等把 `android:background="?attr/selectableItemBackground"` 改为 `bg_glass_chip_dark` + `android:foreground="?attr/selectableItemBackgroundBorderless"`；文字仍 `@android:color/white`。`itemsListPanel`（596-602）换 `bg_glass_panel_dark`。可选给 `bottomControls` 加一条圆角玻璃条。保留 `playbackControlsShadow`/`playerBottomShadow` 的渐变 scrim（视频亮背景时的对比保障）。
18. `activity_player_queue_control.xml:23`（toolbar 背景 `?attr/colorPrimary`）换玻璃；`play_queue_item.xml` 保持白字深色。
19. `VideoPlayerUi.java:185-187` 红 seekbar 保留（品牌），`:859/:897` 黑 loading 保留。
20. **主题无关原则**：播放器里的玻璃 token 用固定深色（不要引用 Light 主题的 `glass_surface_color`），否则浅色模式下控件变白、白字消失。可在 `player.xml` 里直接用 `@drawable/bg_glass_chip_dark`/`bg_glass_panel_dark`（无主题引用）。

**Phase A5 — 设置页**
21. 在 `styles.xml:123-133` 三个 SettingsTheme 加 `<item name="preferenceTheme">@style/GlassPreferenceTheme</item>`（或 `android:alertDialogTheme` 等）。新建 `GlassPreferenceTheme` parent `PreferenceThemeOverlay`：定制 `preferenceCategoryStyle`、`preferenceStyle`、`preferenceScreenStyle`（AndroidX Preference 只认这些有限 attr；要行背景/圆角最稳的是在 `BasePreferenceFragment.onViewCreated` 给 `getListView()` 设透明底并加 `RecyclerView.ItemDecoration`，或自定义 `preferenceStyle` 布局——工作量中等）。
22. `settings_category_header_layout.xml:7-17`：`:10 contrast_background_color`、`:15 toolbar_shadow` 改玻璃分隔；`settings_layout.xml` 的 toolbar 自动继承；可选把 `settings_fragment_holder` 背景设 backdrop。
23. 新增「字幕翻译」设置（见 §2.6.8）建议放 `appearance_settings.xml` 或新建 `subtitle_settings.xml`，`SettingsResourceRegistry` 注册（需查看注册表位置；`BasePreferenceFragment.addPreferencesFromResourceRegistry`，`BasePreferenceFragment.java:32-36`）。

**Phase A6 — dialog / popup / sheet**
24. `styles.xml:90-120` 四个 dialog theme：`android:windowBackground="@drawable/bg_glass_dialog"`、`android:backgroundDimAmount`、`android:windowMinWidthMajor/Minor`（保留原 MinWidth 语义）；新增 `GlassAlertDialogTheme`（parent `Theme.AppCompat.DayNight.Dialog.Alert`，同样 windowBackground）并在 Light/Dark/Black base 主题设 `<item name="alertDialogTheme">@style/GlassAlertDialogTheme</item>`，覆盖 `PlaybackParameterDialog`、`LoadingDialog`、`AlertDialog`。
25. `styles_misc.xml:69` `DarkPopupMenu` + 三套 base 主题 `android:popupMenuStyle` 设玻璃 popup（`android:popupBackground=@drawable/bg_glass_popup`）；确保 `VideoPlayerUi.java:194` 的 playbackSpeedPopupMenu 也被覆盖（它用 activity context）。
26. `GlassAlertDialogTheme` 与 dialog 的圆角/inset：用 `bg_glass_dialog` 的 `<inset>`；`windowIsFloating` 由 parent 决定；不要同时把 `windowBackground` 设成透明（会丢阴影/圆角）。Dialog 的 `windowBackground` 是整窗背景，需留 inset 才能看到圆角。
27. API 31+：在 dialog 展示时（例如统一 `GlassWindowHelper.applyDialogBlur(dialog)`，放各 DialogFragment `onStart`，或 base class）用 `Window.setBackgroundBlurRadius` + `FLAG_BLUR_BEHIND`；不支持自动退回 drawable。分阶段：Phase A6 先只做 drawable 玻璃；Phase A7 再加模糊。

**Phase A7 — API31+ 模糊与降级（可独立开关）**
28. 实现 §1.3 的 `GlassBlurHelper`；先给 `itemsListPanel`（队列）、dialog、drawer、toolbar 中 **1–2 个** 启用做性能实验；加 `BuildConfig`/资源 bool `glass_blur_enabled` 开关。
29. 不满足条件全部走无模糊 fallback（已具备 90% 观感）；设置里可加「减少透明/关闭模糊」无障碍/性能选项（可选）。

### 1.5 深色/浅色/黑色与服务主题、可读性

- **三套主题各自 token**：Light 用白玻璃（`#B3FFFFFF`~`#CCFFFFFF`，描边白 `#66FFFFFF`）+ 浅灰 backdrop；Dark 用 `#B3262626` + `#33FFFFFF` 描边；Black 用 `#B30A0A0A` + `#22FFFFFF` 描边。**别用 `values-night/` 做玻璃色**：`BlackTheme` 与 `DarkTheme` 都在 night 资源下，night 目录分不出两者；必须走 theme attr。
- **对比度**：玻璃上文字继续用 `?android:textColorPrimary` / `?android:textColorSecondary`（AppCompat 自动按浅/深切换）。Light 主题的玻璃填充 alpha 不要低于 ~65%（背景 `#EEEEEE` 上再透明会发灰、文字对比下降）；深色播放器用白字 + 深玻璃（alpha ≥ 55%）+ 保留底部 scrim。`duration_background_color #aa000000`、`video_overlay_color #64000000`、`queue_background_color` 是给「视频/缩略图上白字」用的，**不要**把它们改成浅色。
- **服务主题**：`styles_services.xml` 的 15 个 overlay 只覆盖 `colorPrimary/colorAccent`（如 YouTube Light `#e53935`、Dark `#992722`，其余见 `colors_services.xml`）。玻璃 token 不引用 `colorPrimary`（除 toolbar 的品牌 tint 外），所以天然继承。**风险**：有些服务（SoundCloud/PeerTube/Bandcamp）浅色 `colorPrimary` 本身是亮色，现有浅色主题白图标对比也一般；我们不改 `actionColor`，保持现状；若换成中性浅色玻璃则要全量核对 FAB/mission/搜索/toolbar 图标。
- **Drawer header**：`drawer_header.xml` 白字 `@color/drawer_header_font_color` 叠在 `background_header` 图片上；玻璃化时图片上加 30–40% 黑 scrim（`drawer_header_bottom_background` 已有底部渐变 `#4D000000`），别把 header 改成浅色底。
- **FAB**：`FloatingActionButtonTheme` 用 `tint=?attr/actionColor`（白），位于列表右下；浅色玻璃背景上白 FAB 可能看不清，但当前浅色主题 FAB 也是白 tint 叠在彩色 FAB 默认背景（Material FAB 默认 colorSecondary? 实际上 `Widget.Design.FloatingActionButton` 的 backgroundTint 默认来自 colorAccent/colorPrimary）。玻璃化列表后若把 FAB 换透明背景，需另给 `backgroundTint=?attr/colorAccent`，否则白 icon 消失——**别改 FAB 的 `tint` 除非同时改背景**。
- **RTL/大字号/TV**：圆角/边距用 start/end；`NewPipeTextView` 已有 autosize 的（drawer title）；列表 item 加 margin 后 `getGridSpanCountStreams`（`ThemeHelper.java:396-401`）仍按原宽度算，grid 列数不变，但每项实际可用宽度变小 → 长标题可能多截断，需回归 grid 模式。TV 焦点用 `FocusOverlayView`（`MainActivity.java:186-188`）自绘焦点框，玻璃 item 的圆角与焦点框可能重叠，需要把 focus overlay 的 rect 也考虑圆角或保持方角。
- **可读性兜底**：任何玻璃表面背后可能是亮图（视频缩略图/头像/backdrop），列表项下加 1px 高光描边 + 轻 scrim；必要时给 `detail_thumbnail_root` 上的 overlay 保留 alpha .9 的 scrim（`fragment_video_detail.xml:605`）。

### 1.6 工作量估算（A 目标）

| 阶段 | 内容 | 人日（单人） |
|---|---|---|
| A0 | attrs/dimens/drawable/三套主题 token | 1.5–2 |
| A1 | 窗口底、toolbar、tabs(XML+Java)、drawer/header、搜索栏 | 3–4 |
| A2 | 17 个 item 布局 + land 变体 + 7 个 CardView + 空态/评论/队列 | 3–4.5 |
| A3 | 视频详情 2 个布局变体 + Java 硬编码清理 | 2–3 |
| A4 | 播放器控制层、队列、PlayQueueActivity | 3–4 |
| A5 | 设置页 preference 主题/分隔/背景 | 2–3 |
| A6 | dialog/popup/alert dialog 主题与统一 helper | 2–3 |
| A7 | API31+ 快照模糊 / window blur / fallback / 开关 | 3–5 |
| QA | Light/Dark/Black × 主要页面、RTL、大字号、grid/list/card、横屏、TV、R8 | 3–4 |
| **合计** | | **~23–33 人日**（保守口径 20–28；仅换色/换底 demo 约 4–6 天，但覆盖全部页面+模糊+回归按上限排） |

> 「只换几个颜色」不够：硬编码色在 `player.xml`（24 处）、`fragment_video_detail.xml`（7 处）、`activity_player_queue_control.xml`（3 处）、`VideoPlayerUi`/`VideoDetailFragment`/`MainFragment`/`ChannelFragment` 都有；列表 17 个 item 布局 + 7 个 CardView；详情 2 个 layout 变体；settings 无 `preferenceTheme`。这些就是漏项来源。

### 1.7 目标 A 陷阱/风险清单

1. **主题父级**：当前 `Theme.AppCompat` 而非 MaterialComponents。直接换 `Theme.MaterialComponents`/`Material3` 会启用 MaterialViewInflater，`<Button>/<CheckBox>/<Switch>` 等全站变样，`preference`、`AlertDialog` 也会换皮 → 回归量巨大。**建议保留 AppCompat 父级**，用自定义 `glass_*` attr + drawable 显式引用；确实要 Material token 时只加 `colorSurface/colorOnSurface/colorOutline` 等值，不换 parent。
2. **actionColor 恒白**：`styles.xml:18` + `ToolbarTheme`（`styles_misc.xml:71-79`）。浅色玻璃 toolbar 若想变深字，必须同时处理 `actionColor`（还被 FAB/mission item 用）、`toolbarSearchColor`、`FloatingActionButtonTheme`、`drawer_header_font_color`、`PlayQueueItemTitle` 等。最省事：toolbar 保留服务色 tint 的玻璃（白字不变）。
3. **XML 被 Java 覆盖**：`MainFragment.java:246-256` 覆盖 `fragment_main.xml:13` 的 tab 背景/图标色；`VideoDetailFragment.java:2108-2114` 运行时把多个 controls 背景置透明；`VideoDetailFragment.java:1598-1603` 设时长底；`VideoPlayerUi.java:185-187` 设 seekbar 色；`MainPlayerUi.java:479-487` system bars。只改 XML 会「看起来生效一半」。
4. **`windowBackground` 双关**：`attrs.xml:13` 自定义 `windowBackground` 是 color，被布局用；别改成 drawable；新窗口底用 `android:windowBackground` 指向新 drawable，保留 old attr。
5. **ripple 被 background 盖掉**：所有 `itemRoot` 现在 `android:background="?attr/selectableItemBackground"`；换玻璃底后必须把 ripple 挪到 `android:foreground`（API 23+ 可用，minSdk 23 正好）或写 `<ripple>` drawable；并加 `clipToOutline` 让 ripple 随圆角裁剪。
6. **RecyclerView 根布局 margin**：item 根是 `ConstraintLayout`；在 XML 根加 `layout_margin` 只有 root LayoutParams 被 RecyclerView 读取才生效，且 `layout-land/list_stream_card_item.xml` 是另一份；grid 列宽计算（`ThemeHelper.getGridSpanCountStreams:396-401`）不含新增 margin，会略挤。
7. **播放器不要浅色玻璃**：`player.xml` 白字 + 黑底是覆盖视频的对比保障；按主题换 `glass_surface_color` 会让 Light 模式白字白底。固定深色玻璃（`bg_glass_chip_dark`、`bg_glass_panel_dark`），不引用主题 token。
8. **SurfaceView 与 RenderEffect**：`player.xml:12 surfaceView` 是独立 surface；对包含它的父 View 做快照/模糊拿不到视频内容（黑块或错位）。播放器不做真模糊；只对非 SurfaceView 的 chrome 面板做。
9. **API 31+ 模糊可用性**：`RenderEffect`/`View.setRenderEffect`/`Window.setBackgroundBlurRadius` 都是 API 31；`isCrossWindowBlurEnabled()` 可能为 false（省电/低端/OEM）；`RenderEffect` 需要硬件加速。必须设计为纯增强，fallback 半透明玻璃即最终形态；别让功能/可读性依赖 blurred snapshot。
10. **性能/内存**：列表每个 item 上 RenderEffect、每帧截图、Bitmap 未复用会掉帧/爆内存；只对 1–2 个大面板节流截图；低端机 `isLowRamDevice` 直接关；`RenderEffect` 在滚动中刷新会明显卡。
11. **edge-to-edge v35 opt-out**：`values-v35/styles.xml:7` 目前 opt-out；一旦去掉，所有页面要补 insets（`activity_main` 的 marginTop、settings、detail、drawer、dialog、player 全屏）。不要顺手打开；单列 PR。
12. **System bar / 深色图标**：`windowLightStatusBar/windowLightNavigationBar` 目前只 v27 设了 nav 的 `windowLightNavigationBar`（Light true/Dark false）；status bar 没显式设。玻璃 toolbar 若是浅色，需要配 `windowLightStatusBar=true`（v23+）否则白图标看不见。
13. **Dialog/AlertDialog/Popup 覆盖不全**：`PlaybackParameterDialog`/`LoadingDialog` 用 activity theme 的 AlertDialog（`PlaybackParameterDialog.java:146-152`），不在 `getDialogTheme` 名单；`playbackSpeedPopupMenu` 用 `context` 而非 `DarkPopupMenu`（`VideoPlayerUi.java:194`）。必须同时设 `alertDialogTheme` 与 `popupMenuStyle`。
14. **服务主题的品牌色**：`styles_services.xml` 15 个 overlay；不要写死 YouTube 红；glass toolbar 若用 `colorPrimary` 需接受各服务颜色（有的浅色 primary 很亮）。
15. **About 是 Compose**：`NavigationHelper.openAbout`（686-688）→ `shared` Compose Material3 主题，XML 主题改不到；要一致得改 `shared/.../theme/Color.kt|Theme.kt|ServiceTheme.kt`。Settings 未来迁移 Compose（`NavigationHelper.java:691` TODO）时 XML 主题成果不会自动继承，需在计划里注明。
16. **测试面**：3 主题 × 主要 8 页面 × grid/list/card × 横竖屏/大屏 × TV 焦点 × RTL × 大字号 × 深色系统；再叠加 15 个服务主题至少抽 YouTube/SoundCloud/PeerTube/媒体 ccc 各一。

---

## 2. 目标 B：字幕 cues 链路与翻译接入

### 2.1 字幕源的产生（`VideoPlaybackResolver`）

`app/src/main/java/org/schabi/newpipe/player/resolver/VideoPlaybackResolver.java`

- `:138-162`：建字幕源。`info.getSubtitles()` → `getUrlAndNonTorrentStreams(...)` 过滤（只支持 URL 且非 torrent；`:141-143`）。
- `:144-149`：每个 `SubtitlesStream` 取 `subtitle.getFormat()`，`isAutoGenerated()` 决定 role flag：
  - 自动字幕 → `C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND`（`:147-148`）
  - 普通字幕 → `C.ROLE_FLAG_CAPTION`（`:149`）
- `:150-156`：`new MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.getContent()))`
  - `.setMimeType(mediaFormat.getMimeType())`
  - `.setRoleFlags(textRoleFlag)`
  - `.setLanguage(PlayerHelper.captionLanguageOf(context, subtitle))` ← **显示名，不是 BCP-47**（如 `English` / `English (auto-generated)`；见 `PlayerHelper.java:120-143`，本地化文案）
  - **当前没有 `.setId(...)`** ← 翻译源语言识别需要补，见 §2.6.4
- `:157-159`：`dataSource.getSingleSampleMediaSourceFactory().createMediaSource(textMediaItem, TIME_UNSET)`
- `:164-168`：与视频/音频源一起 `new MergingMediaSource(true, mediaSources...)`（`mediaSources` 顺序：video、audio、subtitles；当只有 1 个源时不 merge）。
- 字幕内容由 ExoPlayer 的 `SingleSampleMediaSource`/`TextRenderer` 下载解析成 `Cue`；不是 NewPipe 自己解析。自动字幕同样走这条路（YouTube timedtext URL）。
- `PlaybackResolver.buildMediaSource` 的 cache key 等不涉及字幕；字幕源不走缓存（`TIME_UNSET`）。

**结论**：翻译层不接触解析/下载，只在 `Cue` 到达 UI 后介入；若要在 cue 出现前预翻译，只能另起下载+解析（见 §2.6.3）。

### 2.2 cues 从 ExoPlayer 到 `SubtitleView`（准确链路）

```
VideoPlaybackResolver.buildMediaSource()            :138-168  (SubtitleConfiguration -> SingleSampleMediaSource, MergingMediaSource)
        ↓ ExoPlayer TextRenderer（内部）
Player implements Player.Listener
  onTracksChanged(Tracks)                            Player.java:1425-1432
      -> UIs.call(playerUi -> playerUi.onTextTracksChanged(tracks))
  onCues(CueGroup)                                   Player.java:1495-1498
      -> UIs.call(playerUi -> playerUi.onCues(cueGroup.cues))
        ↓ PlayerUiList.call()                        PlayerUiList.java:86-89  (按添加顺序 forEachOrdered，无切线程)
PlayerUi（基类空实现）
  onTextTracksChanged(Tracks)                        PlayerUi.java:161-162
  onCues(List<Cue>)                                  PlayerUi.java:181-182
        ↓
VideoPlayerUi（MainPlayerUi / PopupPlayerUi 的共同父类）
  onTextTracksChanged(Tracks)                        VideoPlayerUi.java:1429-1470
      -> 取 text track 语言列表(:1441-1451)、选中 track(:1453-1458)、buildCaptionMenu(:1461)、caption 按钮文案(:1462-1469)
  onCues(List<Cue>)                                  VideoPlayerUi.java:1472-1476
      -> super.onCues(cues)  (空实现)
      -> binding.subtitleView.setCues(cues)          :1475
  setupSubtitleView()                                VideoPlayerUi.java:1478-1483
      -> PlayerHelper.getCaptionScale / getCaptionStyle
      -> setApplyEmbeddedStyles(captionStyle == CaptionStyleCompat.DEFAULT)
      -> setStyle(captionStyle)
MainPlayerUi.setupSubtitleView(float)                MainPlayerUi.java:552-555 (DEFAULT_TEXT_SIZE_FRACTION * captionScale)
PopupPlayerUi.setupSubtitleView(float)               PopupPlayerUi.java:437-440
        ↓
player.xml:24-29  com.google.android.exoplayer2.ui.SubtitleView @+id/subtitleView
```

- 无 `PlayerUi` 之外的 `SubtitleView` 消费者；`PlayerUiList` 持有所有 UI（`Player.java:247`、`:316-320` 初始化含 `NotificationPlayerUi`/`MediaSessionPlayerUi`/`BackgroundPlayerUi` 等；`UIs.call` 全部同步）。
- `VideoPlayerUi` 构造在 `Player.initUIsForCurrentPlayerType`（`Player.java:570-604`）里，构造即 `setupFromView()`（`VideoPlayerUi.java:165-176`）→ `initViews()`（`:178-205`，`:179 setupSubtitleView()`）。**UI 重建时不会自动重放上一次 `onCues`**——ExoPlayer 只在 cue 变化时回调；这是现有行为，也给翻译 controller 的状态快照提出要求（§2.6.6）。
- 当前 `onCues` 的 `super.onCues(cues)` 是空实现（`PlayerUi.java:181-182`）；留给子类扩展的天然钩子。
- 线程：`Player` 在 `PlayerService.onStartCommand` 主线程 `new Player(...)`（`PlayerService.java:139`）→ `Player.initPlayer` `new ExoPlayer.Builder(context, renderFactory)...build()`（`Player.java:630-634`，无 `setLooper`）。ExoPlayer.Builder 默认 Looper = 当前线程 Looper，否则应用主线程 Looper → `onTracksChanged`/`onCues` 在主线程；`Player.onCues` 直接 `UIs.call` 触碰 View（`binding.subtitleView.setCues`）也反证了这一点。**翻译必须在工作线程/协程做，结果回主线程再 `setCues`。**

### 2.3 字幕选择与持久化（`caption_user_set_key`）

全部在 `VideoPlayerUi`：

- **入口**：`captionTextView` 点击 `onCaptionClicked()`（`VideoPlayerUi.java:216` 绑定，`:1410-1416` 显示 `captionPopupMenu`）。
- **菜单构建**：`buildCaptionMenu(List<String> availableLanguages)`（`:1225-1305`）在每次 `onTextTracksChanged` 里调用（`:1461`）。
- **关闭字幕**（`:1233-1245`）：
  - 取 `textRendererIndex = player.getCaptionRendererIndex()`（`Player.java:2078-2090`，遍历 renderer 找 `C.TRACK_TYPE_TEXT`）。
  - `setRendererDisabled(textRendererIndex, true)`（`:1239-1240`）。
  - `player.getPrefs().edit().remove(getString(R.string.caption_user_set_key)).apply()`（`:1242-1243`）。**「关闭」= 删除 key**。
- **选择语言**（`:1247-1274`）：
  - 菜单项 id = group `POPUP_MENU_ID_CAPTION`（`:132`）、order `i+1`（`:1250-1251`）。
  - `setPreferredTextLanguages(captionLanguage, PlayerHelper.captionLanguageStemOf(captionLanguage))`（`:1263-1266`）—— 传的是显示名 + 去括号 stem（`PlayerHelper.java:146-158`）。
  - `setPreferredTextRoleFlags(C.ROLE_FLAG_CAPTION)`（`:1267`）、`setRendererDisabled(textRendererIndex, false)`（`:1268`）。
  - 写 prefs：`putString(caption_user_set_key, captionLanguage)`（`:1269-1270`）。
  - 注释 `:1255-1262` 说明 DefaultTrackSelector 文本轨优先级：精确语言名 → 语言 stem → ROLE_FLAG_CAPTION stem → ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND stem；因此「偏好语言没有普通字幕时自动退到同语言自动字幕」。
- **每次重建菜单时回放偏好**（`:1277-1304`）：
  - 读 `userPreferredLanguage = prefs.getString(caption_user_set_key, null)`（`:1286-1287`）。
  - `null` → `setRendererDisabled(index, true)` 后 `return`（`:1288-1292`）。
  - 否则仅当 `preferredTextLanguages` 不含该值时才重设（`:1294-1304`，注释：「否则 onTextTracksChanged 里可能无限循环」）；同时重新 `setRendererDisabled(false)`。
- **`onTextTracksChanged`**（`:1429-1470`）：
  - `trackTypeTextSupported` 判断；`getCurrentMappedTrackInfo()==null` 或 text 不支持 → 隐藏 `captionTextView` 并 return（`:1433-1439`）。
  - 取所有 text group 的 `format(0).language` 做菜单（`:1441-1451`）；选中 group 的 `format(0)` 取 language 显示（`:1453-1458`）。
  - 渲染器 disabled 或没选中 → 按钮文案 `caption_none`，否则显示 `selectedTracks.get().language`（`:1462-1467`）；无语言时 GONE（`:1468-1469`）。
  - 注意：这里 `language` 是 §2.1 的**显示名**，不是语言码。
- `settings_keys.xml:283-285`：`caption_settings_key`（跳系统 Captioning 设置，`AppearanceSettingsFragment.java:59-61`）、`caption_user_set_key`。
- 字幕样式/大小来自系统 `CaptioningManager`：`PlayerHelper.getCaptionStyle`（`:320-328`）、`getCaptionScale`（`:344-351`）。
- **存储位置**：`Player.getPrefs()`（`Player.java:2394-2397`）= `PreferenceManager.getDefaultSharedPreferences(context)`（`:293`）。全局，不按视频区分，所以「上一个视频选的语言」会带到下一个视频（`buildCaptionMenu` 在 `onTextTracksChanged` 时按偏好选轨）；若该视频没有匹配语言，`DefaultTrackSelector` 可能什么都不选 → 没有 cues，翻译层保持空闲即可。

**对翻译接入的直接影响**
1. 翻译开关/目标语言**不要复用** `caption_user_set_key`，也不要用它判断字幕关闭；新增独立 key（如 `caption_translation_enabled_key`、`caption_translation_target_language_key`）。
2. 不要改 `trackSelector` 的任何参数（尤其 `setPreferredTextLanguages`/`setRendererDisabled`），否则会和 `:1294-1304` 的防循环逻辑打架。翻译层只读当前选中的 track。
3. 选中的 track 可能在 `onTextTracksChanged` 里被系统自动切换（手动↔自动、换视频、偏好回放），不能只在「点菜单」时触发翻译初始化；**以 `onTextTracksChanged` 的当前选中 group 为准**。

### 2.4 生命周期：PlayerService / Player / UI / 内嵌与全屏

**服务与 Player**
- `PlayerService.onCreate`（`PlayerService.java:87-122`）：`ThemeHelper.setTheme(this)`（`:93`）、MediaSession 初始化；注释 `:115-121` 说明不能在此建 Player（可能只是 media browser 查询）。
- `onStartCommand`（`:125-180`）：带 `SHOULD_START_FOREGROUND_EXTRA` 且 `player==null` 才 `player = new Player(this, mediaSession, sessionConnector)`（`:135-140`）；启动前台通知（`:149-150`）；没有 player 则 dummy notification + 停止并 `return START_NOT_STICKY`（`:160-171`）；最后也是 `START_NOT_STICKY`（`:179`）。
- `onDestroy`（`:206-218`）→ `cleanup()`（`:220-233`）→ `player.destroy(); player=null`（`:226-227`）。
- `Player.initPlayer`（`Player.java:625-654`）：创建 `ExoPlayer`、`addListener(this)`、`initPlayback`（`:606-623` 先 `destroyPlayer()` 再 `initPlayer()`、设置 playQueue、`UIs.call(initPlayback)`），可多次发生（切 player type/重载队列）。
- `UIs` 列表：`Player.java:247`、`:316-320`；`initUIsForCurrentPlayerType`（`:570-604`）：Main↔Popup↔Audio 切换时 `destroyAll` 旧 UI 并 `addAndPrepare` 新 UI（`:590-601`）——**UI 实例会被销毁重建，翻译状态不能在 UI 里**。
- `PlayerUiList.addAndPrepare`（`PlayerUiList.java:34-48`）：只调 `initPlayer/initPlayback`，**不会重放 tracks/cues**。
- `PlayerUiList.destroyAll`（`:57-65`）：`destroyPlayer()` + `destroy()` 后移除。
- `Player.handleIntentPost`（`Player.java:550-559`）：playerType 变化 → `reloadPlayQueueManager()`。

**内嵌播放器 vs 全屏播放器**
- 内嵌：`VideoDetailFragment` 把 `MainPlayerUi` 的 root View 塞进 `fragment_video_detail.xml:144-147` 的 `player_placeholder`（`VideoDetailFragment.java:1295-1310`，注意 `:1302-1306` 只在 parent 不同才 reparent，避免 SurfaceView 重建黑屏）；`removeVideoPlayerView`（`:1313-1319`）。
- 全屏：**不是新 Activity、不是新 UI**。`MainPlayerUi.isFullscreen`（`:92`）经 `toggleFullscreen()`（`:934-968`）切换，通知 `fragmentListener.onFullscreenStateChanged(isFullscreen)`（`:955`）；Activity 侧处理屏幕方向/窗口，`MainPlayerUi` 实例、binding、`SubtitleView` 不变 → **翻译状态/监听天然保持**。`VideoDetailFragment.java:2344-2364` 处理 mini-player 的 `BottomSheetBehavior`（`fragment_player_holder`，`activity_main.xml:21-28`）。
- Popup/Audio：`MainPlayerUi ↔ PopupPlayerUi` 才会重建 UI（`Player.java:570-604`）；`BackgroundPlayerUi` 无视频 UI/无字幕 View。**Main→Popup 后，新 `PopupPlayerUi` 不会自动收到当前 cue**（ExoPlayer 不重放）→ controller 持有 last cues 快照，在 UI `attach` 时立刻 `setCues` 是必要设计。

**配置变更 / 进程重建**
- `AndroidManifest.xml` 的 `MainActivity`（`:42-53`）没有 `android:configChanges` → 旋转/主题切换等 **Activity 重建**；`PlayerService` 独立存活（启动/绑定），`Player`、`MainPlayerUi`、controller 都在 Service 进程里，不随 Activity 销毁；fragment 重建后会重新挂回同一个 `MainPlayerUi` binding（`:1295-1310`）。全屏旋转锁由 `PlayerHelper` 处理（`setRequestedOrientation`，`:406-411`）。
- 进程被杀：`PlayerService` 是 `START_NOT_STICKY`（`:170/:179`）→ 不会自动重建播放；内存中的 controller/cues/在途请求全部丢失。再打开时：`caption_user_set_key` 仍在 SharedPreferences，`onTextTracksChanged` 时 `buildCaptionMenu` 会重新应用（`VideoPlayerUi.java:1277-1304`）；播放进度/队列由 NewPipe 自身持久化恢复；翻译开关/目标语言同样从 prefs 恢复；缓存若做了 Room 可命中，否则重新翻译。
- UI 销毁/重建时 `VideoPlayerUi.destroy()`（`:426-431`）→ 应注销 controller listener（新增）。

### 2.5 关键行为事实：`onCues` 的时机与批处理边界

- `Player.onCues(CueGroup)`（`Player.java:1495-1498`）是 ExoPlayer `Player.Listener.onCues` 回调，转发的是 `cueGroup.cues`（`List<Cue>`）；`onCues` 在 **cue 列表变化**时触发（cue 开始/结束/seek 到新位置）。结束时会收到**空列表**（必须处理：清除译文、取消/结束状态），不是每帧都回调，也**不包含未来 cue**。
- 因此：
  - 纯 UI 拦截只能「当前 cue 出现时」发起翻译，首帧原文先显示，译文到达后再替换 → 首现延迟 = 引擎延迟；命中缓存则即时。
  - **批处理**：`onCues` 一次通常 1 条 cue（偶尔多行/多 cue）；可把同一 cue group 的多条文本 + 短时间窗（如 100–250ms；自动字幕建议 250–400ms 稳定窗）内到达的多条 cue 文本合并成一个请求，并且对相同文本去重（in-flight dedupe）。**不能**凭空把后续 cue 一起批，因为没有数据。
  - **预翻译/预热缓存**（是否要做取决于延迟目标）：在选定字幕轨/`onMetadataChanged(StreamInfo)` 时，按 `info.getSubtitles()` 找到对应 `SubtitlesStream`，用其 URL 单独下载并解析字幕文件，构造「未来 cue 文本时间轴」提前翻译。缺点：要与 ExoPlayer 的解析结果对齐（MIME 可能是 `text/vtt`、`application/ttml+xml` 等；自动字幕可能很大/分片），实现量增大；建议作为 Phase 3 可选优化，不在首版。
  - 用户暂停时，暂停在当前 cue 内：`onCues` 已发过，译文仍在；此时可重试。
  - Seek：ExoPlayer 在新位置发 `onCues`（含空列表清屏的中间态）；controller 以 cue 文本为 key 查缓存，命中即显示；在途旧请求用 epoch/文本匹配丢弃。`Player.onPositionDiscontinuity`（`Player.java:1443-1488`）目前**没有**转发给 UI，不需要为翻译改它；如需「seek 清空失败状态」可在 `onCues` 里根据当前 cue 变化处理。
  - 自动字幕（`ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND`）可能是滚动/增量文本，`onCues` 触发更频繁、文本不稳定；**必须 debounce 稳定窗 + 取消被替换的未发送文本**，否则请求风暴 + 译文错配。自动字幕质量（无标点/断句）也会影响翻译结果，需在 UI/设置注明「自动字幕翻译质量可能较低」。
  - 多条 cue 同屏时，逐条映射译文；同一文本出现两次（不同 cue 索引）可共享译文，但合并时按 cue 索引/文本各自处理，避免错位。

### 2.6 推荐接入设计（不改 ExoPlayer 选轨，不破坏原字幕）

#### 2.6.1 分层与所有权

```
Player (已有，PlayerService 主线程生命周期)
 ├─ SubtitleTranslationController   ← 新增、单一所有权、主线程状态机
 │    ├─ TranslationCache (LRU + 可选 Room)
 │    ├─ SubtitleTranslationEngine (接口；实现可换网络/本地/ML Kit)
 │    └─ Orchestrator: debounce / batch / single-flight / retry / epoch 取消
 └─ UIs (MainPlayerUi / PopupPlayerUi ...)
      └─ VideoPlayerUi (渲染器，仅负责把 state.cues 喂给 binding.subtitleView + 状态胶囊)

Player.onCues / Player.onTracksChanged 仍照原样 UIs.call(...)
VideoPlayerUi.onCues(cues)          → controller.onCues(cues)       （不直接 setCues）
VideoPlayerUi.onTextTracksChanged() → 现有菜单逻辑 + controller.onTracksChanged(tracks)
VideoPlayerUi.onMetadataChanged()   → 现有逻辑 + controller.onMetadataChanged(info)
VideoPlayerUi.attachRenderer()      → 注册 listener，controller 立刻回放当前 snapshot
VideoPlayerUi.destroy()             → detach
```

- **controller 放 `Player`（或 `Player` 强引用的 `SubtitleTranslationSession`）**：这样 Main↔Popup UI 重建、Activity 重建都不丢状态；并在 `Player` 销毁/`destroy()` 时 `cancel` 全部任务。
- 也可以让 controller 仅在 `Player` 首次构造时创建，从 `Player` 暴露 `getSubtitleTranslationController()`；`Player.getContext()`、`getPrefs()`、`getCurrentStreamInfo()`、`getCurrentItem()` 都现成（`Player.java:2390-2397`、`:2329-2331`、`:2444-2447`）。
- **UI 只做两件事**：把 `controller` 给出的 `List<Cue>`（原始或合并后）喂给 `binding.subtitleView.setCues`；显示/点击状态胶囊。

#### 2.6.2 解耦接口（建议新包 `org.schabi.newpipe.player.subtitle`）

> 语言：app 已有 Kotlin（`FeedFragment.kt`、`ErrorActivity.kt`、`ktx/*.kt` 等），新模块可用 Kotlin；也可全 Java。以下为语义签名，不是已写代码。

```kotlin
package org.schabi.newpipe.player.subtitle

/** 纯文本→纯文本，不依赖 Android/Player/Cue；UI 与引擎之间唯一契约。 */
interface SubtitleTranslationEngine {
    /** 一次最多 texts.size 条；返回顺序与 texts 一一对应。可抛/返回失败。 */
    suspend fun translateBatch(
        texts: List<String>,
        sourceLanguageTag: String?,   // BCP-47；null=自动检测/未知
        targetLanguageTag: String,
    ): TranslationBatchResult
}

data class TranslationBatchResult(
    val translations: List<String>,   // size == texts.size；空白项表示该条失败
    val retryable: Boolean = false,
)

interface SubtitleTranslationCache {
    fun get(key: String): String?
    fun put(key: String, value: String)   // 内部可异步落盘
    fun invalidateEngine(engineId: String) // 可选
}

data class SubtitleTrackDescriptor(
    val trackKey: String,             // format.id 或 回退 key
    val languageTag: String?,         // 真实 BCP-47；null=未知
    val isAutoGenerated: Boolean,
)

sealed interface SubtitleTranslationStatus {
    data object Inactive : SubtitleTranslationStatus           // 未开启/无字幕
    data class Translating(val pending: Int) : SubtitleTranslationStatus
    data object Ready : SubtitleTranslationStatus              // 当前可见 cue 都有译文
    data class Failed(val retryable: Boolean) : SubtitleTranslationStatus
}

data class SubtitleRenderState(
    val cues: List<Cue>,               // 要传给 SubtitleView 的最终列表
    val status: SubtitleTranslationStatus,
    val canRetry: Boolean,
)

interface SubtitleRenderHost {         // 由 VideoPlayerUi 实现
    fun renderSubtitleState(state: SubtitleRenderState)   // 主线程
}

class SubtitleTranslationController(
    private val playerScope: CoroutineScope,   // SupervisorJob + Dispatchers.Main.immediate，Player 持有
    private val engine: SubtitleTranslationEngine,
    private val cache: SubtitleTranslationCache,
    private val prefs: SharedPreferences,
    private val strings: (Int) -> String,      // 或 Context
) {
    fun addHost(host: SubtitleRenderHost)      // attach 时立即回放 snapshot
    fun removeHost(host: SubtitleRenderHost)
    fun onCues(cues: List<Cue>)                // 主线程；由 VideoPlayerUi.onCues 调用
    fun onTracksChanged(selected: SubtitleTrackDescriptor?, selectedFormat: Format?)
    fun onMetadataChanged(info: StreamInfo?)   // 或 videoKey
    fun setEnabled(enabled: Boolean)
    fun setTargetLanguage(tag: String)
    fun retry()                                // 失败胶囊点击；只重试当前可见 cue
    fun dispose()                              // Player.destroy -> scope.cancel()
}
```

- `TranslationEngine` 不接触 `Cue`/`SubtitleView`/`Player`；替换引擎只换一个实现（+ DI/工厂）。
- `SubtitleRenderHost` 让 controller 不知道 `binding`；未来迁移 Compose 或做预览页也能复用。
- 控制器依赖仅 `CoroutineScope`、engine、cache、prefs；可单测（假 engine + 假时钟 + 假 dispatcher）。

#### 2.6.3 翻译时机与批处理策略（推荐默认值）

1. `onCues(cues)` 到主线程：
   - 立即把 `cues` 作为原始展示基线（若翻译未启用/无选中 text track → `host.render({cues, Inactive,false})`，并取消在途）。
   - 若启用：对每条 `cue.text != null` 的 cue 计算 `text → normalized`：
     - 命中 cache → 立刻参与合并；
     - 未命中 → 保持该 cue 原文展示（**绝不阻塞原字幕**），加入 debounce 队列。
   - 同一个 `(sourceLang,targetLang,engineVersion)` 下，**命中缓存的前缀**可以先合入；未命中的 cue 显示原文；译文到达后只更新该 cue → 不会整块闪烁（同一时刻只重设一次 `setCues`）。
2. **Debounce/稳定窗**：普通字幕 80–120ms；`track.isAutoGenerated` 250–400ms（等文本稳定）；短窗口内到达的 cue 文本合并 batch；**相同文本去重**；上限 20–30 条/次、~1500–2000 字符/次，超限拆批。
3. **Single-flight**：同一 cache key 的请求只发一次；重复 cue/重放复用。
4. **在途结果**：仅当 `epoch` 未变、当前活跃 cues 仍含该文本时合入并 `render`；否则只写 cache（若 epoch 未变）或直接丢弃（epoch 已变）。
5. **首现延迟**：可接受则首版不做预翻译；若要求「无延迟」，Phase 3 做字幕文件预取（§2.5），或配置本地低延迟引擎。
6. **重试**：引擎失败且 `retryable=true` → 最多自动重试 2 次（300ms、1s，仅 epoch 未变且当前 cue 仍可见）；仍失败 → `Failed`，显示「字幕翻译失败 · 重试」胶囊；用户点击 `retry()` 只重试当前可见 cue（不重放全部历史）。非 retryable（如不支持的语言）直接 `Failed(false)` 或 `Inactive`。不要 toast、不要指数重试风暴。

#### 2.6.4 源语言/轨道标识（必须做的小改动）

- 现状：`Format.language` = `PlayerHelper.captionLanguageOf`（显示名，见 §2.3），无法可靠当 BCP-47 发给引擎；`SubtitlesStream` 有 `getLanguageTag()`（已在 `StreamItemAdapter.java:187` 用）、`getLocale()`（已在 `DownloadDialog.java:710-715` 用）。
- **最小改动**：`VideoPlaybackResolver.java:150-156` 的 `SubtitleConfiguration.Builder` 加 `.setId(trackId)`：
  ```java
  final String trackId = subtitle.getLanguageTag() + "|"
          + (subtitle.isAutoGenerated() ? "auto" : "manual") + "|" + i;
  new MediaItem.SubtitleConfiguration.Builder(...)
      .setId(trackId)                  // -> Format.id（ExoPlayer 2.19 文档明确传播）
      .setMimeType(...) ...
  ```
  `setId` 只影响 `Format.id`，不改语言/role 选轨逻辑，不影响现有菜单（菜单读 `format(0).language`）。（需编译确认 `SubtitleConfiguration.Builder#setId` 与 `Format.id` 在 2.19.1 可用；官方文档见 §2.9。）
- `onTextTracksChanged` 中：`selectedTracks` 目前只取 `Format`（`:1454-1458`）；改为保留选中 `Tracks.Group` 或对应 `Format`，取 `format.id` 解析出 `languageTag/isAutoGenerated/trackKey`；`format.id == null` 时回退 `format.language`（仅作 cache 区分，不冒充语言码；sourceLanguageTag=null → 引擎自动检测）。
- 若不愿改 resolver：在 controller 里 `info.getSubtitles()`（`onMetadataChanged` 传的 `StreamInfo`）按 `PlayerHelper.captionLanguageOf(context, subtitle).equals(format.language)` 及 role flags 匹配出 `SubtitlesStream.getLanguageTag()`；但同名多轨（手动+自动）可能歧义，且 `onTextTracksChanged` 可能先于 `onMetadataChanged` → 不推荐作为唯一方案，最多作 fallback。
- `_auto_` 标志：可同时用 `(format.roleFlags & C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0` 辅助判断（需确认 `Format.roleFlags` 字段可见；`MediaItem.SubtitleConfiguration` 已设置 roleFlags，见 resolver `:147-154`；`Format` 有 `roleFlags` 是 ExoPlayer 公开字段，但需编译确认）。
- 目标语言：新增 pref `caption_translation_target_language_key`（值如 `zh-CN`；默认 `Locale.getDefault().toLanguageTag()`，若与源相同则不翻译）。可在设置里用 `ListPreference`（常用语言 + 跟随系统）。
- 若 `target == source` → 直接 `Inactive`/原文，不请求；`source == null` 时允许引擎自动检测（翻译请求里 `sourceLanguageTag=null`）。

#### 2.6.5 缓存设计

- **Key**：`sha256(engineId + "|" + engineVersion + "|" + (sourceLanguageTag ?: "auto") + "|" + targetLanguageTag + "|" + normalize(text))`。
  - `normalize`：trim、折叠空白（`\s+`→单空格）、去掉零宽字符；**不**把大小写/标点改掉（保留原句给引擎）；key 用规范化后的文本，结果展示时仍配原始 cue，不把译文写回缓存文本。
  - **不把 videoKey 放进 key**：同一句翻译可跨视频复用（更快命中），视频仅用于日志/每视频限额；若担心上下文歧义可在 key 里加 `videoKey` 的可选开关，但默认不加。`target/source/engineVersion` 变了自然 miss。
- **内存**：`LruCache<String,String>`（或 `LinkedHashMap` accessOrder）约 512–1024 条 / 256KB–1MB；主线程访问时同步即可（小对象），或用 `ConcurrentHashMap` + 容量上限。
- **持久化（可选 Phase 2）**：Room 表 `subtitle_translation_cache(key TEXT PRIMARY KEY, translated TEXT NOT NULL, engine_id TEXT, created_at INTEGER, last_used_at INTEGER)`；写入在 IO dispatcher；LRU 清理（保留最近 2000–5000 条/90 天）；数据库升级走现有 Room migration 机制（app 已有 Room）。不要在 `onCues` 主线程里做磁盘 IO。
- **失败缓存**：不缓存永久失败；可缓存短 TTL（如 10–30s）避免同一 cue 反复请求；重试按钮绕过缓存。
- **失效**：引擎/模型/版本、目标语言、prompt 变化 → key 变化即天然隔离，无需清空；设置变更可选清内存。
- 空/纯符号/过短（<2 字符）文本不请求；`cue.text == null`（bitmap cue）跳过；含大量标记的 cue 用 `toString()` 可能带样式文本——需在测试中确认（ExoPlayer 已把 VTT 标签转成 Spans，`toString()` 通常只有文字）。

#### 2.6.6 双行显示与渲染细节

- **合并**（主线程、只在 `videoPlayerUi` 渲染层做，或 controller 的 `CueComposer` 纯函数）：
  ```java
  if (cue.text == null) return cue;                 // 图片 cue 不翻译
  if (translation == null || translation.isBlank()) return cue;
  String t = translation.trim().replace('\n', ' '); // 译文压成一行，保证“原文块 + 译文块”
  SpannableStringBuilder sb = new SpannableStringBuilder(cue.text);
  sb.append('\n').append(t);
  return cue.buildUpon().setText(sb).build();       // 保留 line/position/alignment/textSize 等
  ```
  - `Cue` 是 `public final class`，公开 final 字段；`cue.text` 可为 `Spanned`；`cue.buildUpon()` 返回拷贝 builder，`Cue.Builder.setText(CharSequence)` 可用（ExoPlayer 2.19.1 文档）。**不要** `new Cue(...)`/反射。
  - `VideoPlayerUi.setupSubtitleView`（`:1478-1483`）在用户启用系统字幕样式（`captionStyle != DEFAULT`）时会 `setApplyEmbeddedStyles(false)`；此时给译文加的 `RelativeSizeSpan`/`ForegroundColorSpan` 等嵌入样式可能被忽略。**双行不能依赖 span 才能成立**：用纯 `"\n"` 拼接即可；样式增强（如译文 0.85em、略降透明度）仅作为默认样式下的可选优化，并需真机确认 `SubtitlePainter` 对 span 的处理。
  - 原文是 `Spanned`（含 VTT/SSA 样式）：保留原 `cue.text`，仅 append；不重建原文，避免丢样式。
  - 原文本已含多行：允许 3+ 行（原文块 + 译文行），不要硬压成 2 行；需求里的「双行」= 原文一行 + 译文一行，以实际 cue 为准。
  - RTL/混排：译文包一层 `BidiFormatter.getInstance().unicodeWrap(t)` 可减少方向错乱；原文仍沿用 cue 的方向/对齐。两行同属一个 `StaticLayout`，对齐沿用 cue 的 `textAlignment`/`multiRowAlignment`。
  - 位置：`buildUpon` 保留 `line/lineType/lineAnchor/position/positionAnchor`；顶部定位的 ASS/`{\an8}` cue 加一行后可能顶出画面。缓解：对 `lineType==LINE_TYPE_NUMBER` 且靠近顶部或 `line < 0.3` 的 cue 可选择不改写 cue、改用独立 overlay；首版先观察，必要时加 fallback flag。
  - 合并后的 cues 只传给 `SubtitleView`；**不要把合并结果再送回 controller 的 `onCues`**（否则原文被污染）；controller 始终保存原始 cues 与译文映射两份数据。
  - 空 `onCues(empty)`：以原始空列表渲染（清除），状态回 `Inactive/Ready` 视是否启用；不要残留上一句译文。
  - 若 cue 原文变化（自动字幕增量）→ 旧译文 key 不再匹配，旧请求结果按文本匹配丢弃；新文本重新查/请求。
  - **备选方案**（仅当合并 cue 出现裁切/嵌入样式问题）：保留 `SubtitleView` 只显示原文，另加 `translationView`（`player.xml` 里一个 `NewPipeTextView`，位于字幕区域上方/下方）由 controller 按当前 cue 显示译文；缺点是位置/样式/换行/横竖屏需自己对齐，且与 `bottomControls` 重叠风险，复杂度高 → 不作为首选。

- **翻译状态的 UI**：
  - 在 `player.xml` `subtitleView`（`:24-29`）之后加一个 `NewPipeTextView`（如 `@+id/subtitleTranslationStatusView`，`visibility=gone`，居中/靠底部、`@drawable/bg_glass_chip_dark`、白字 12sp、可点击）。仅 `Translating`（首现未命中且延迟 >150ms 再显示，避免闪烁）或 `Failed` 显示；`Ready`/`Inactive` 隐藏。`Failed` 文案「字幕翻译失败 · 点击重试」，`setOnClickListener(controller::retry)`；`contentDescription` 同步。
  - 不要遮住原字幕或底部控制：把状态胶囊放在字幕上方或 `bottomControls` 之上，`player_overlays` 内；控制层隐藏时是否保留？建议保留到状态结束。
  - 无障碍：talkback 读原文+译文（合并 cue 自然读出）；状态胶囊有可读描述。

#### 2.6.7 取消、重试与状态机（触发条件清单）

`epoch`（单调递增 int）在以下任一发生时 +1，并取消 `epoch` 对应的 `Job`（`scope.launch` 的 job map）：
1. 字幕关闭（`onCues` 空 + caption renderer disabled → 通过 `onTextTracksChanged` 的 `format==null`/`renderer disabled` 判断；controller 可在 `onTextTracksChanged` 读 `player.getTrackSelector().getParameters().getRendererDisabled(player.getCaptionRendererIndex())`，或直接根据 `selected==null` 判断）。
2. 选中 track 变化（`onTextTracksChanged` 的 `trackKey` 变；手动↔自动、切语言）。
3. 视频/队列项变化（`onMetadataChanged` 的 `videoKey` 或 `player.getCurrentItem()` 的 URL 变；`onCues` 出现与当前 track 不匹配时可兜底检测）。
4. 用户关闭翻译（`setEnabled(false)`）或切目标语言。
5. `Player.destroy()` / `PlayerService.cleanup()` → `dispose()` 取消 scope。
6. UI 从 video 切到 Audio/无字幕 UI（controller 仍存活；可暂停渲染但保留缓存；重新 attach 再回放）。
- **不取消**：seek 到同一视频同一 track（只要 cue 文本不在当前集合，debounce 队列中未发送的旧文本可取消；在途请求可让其完成并写 cache，结果不显示）；短暂 UI 销毁/重建（Main↔Popup）—— controller 不动，仅 host 切换。
- 每个请求捕获 `epoch`、`trackKey`、`targetLang`、`texts`；回主线程后逐项校验：`epoch==currentEpoch && text in currentActiveTexts` 才合入；否则只写 cache（若 `epoch` 没变）或丢弃。
- auto-caption churn：同一 cue 文本快速变化 → debounce 窗口内还未发出的旧文本直接取消（只留最新稳定文本）；已发出的结果若当前 active texts 不含该文本 → 只 cache，不显示。
- 重试：`retry()` → 取当前 active cues 中仍无译文的文本，绕过 debounce 立即新开一个 Job（`epoch` 不变），重试次数重置；`Failed` 状态下如果有新 cue 出现，允许新 cue 正常尝试；同一文本自动重试最多 2 次，失败后可手动无限次点重试（每次算手动）。

#### 2.6.8 菜单/设置入口（不破坏原开关）

- 在 `VideoPlayerUi.buildCaptionMenu`（`:1225-1305`）里，紧接语言项循环之后（`:1274` 之后、`:1275` 之前较好）追加：一个可勾选菜单项（同 group，order = `availableLanguages.size()+1`），标题「翻译字幕（→ 简体中文）」或「关闭字幕翻译」；点击写 `caption_translation_enabled_key` 并 `controller.setEnabled(...)`，`setCheckable(true)`/`setChecked(...)`；`setOnDismissListener` 已有（`:1275`）。
  - 注意：`buildCaptionMenu` 末尾 `:1278-1292` 在 caption off 时会 `return`（不影响已添加项）；翻译开关项在 return 前添加即可。
  - 标题中的目标语言从 `caption_translation_target_language_key` 读，变化后 `onTextTracksChanged` 重建菜单会更新；或简单写「翻译字幕」。
- 新增 `settings`：
  - `res/xml/subtitle_settings.xml`（新）或挂在 `appearance_settings.xml`：`SwitchPreferenceCompat`（翻译开关，默认 false）+ `ListPreference`（目标语言，默认跟随系统/简体中文）+ 可选 `ListPreference`（引擎/模型）+ 说明文案（首现延迟、自动字幕质量）。
  - `SettingsResourceRegistry` 注册（`BasePreferenceFragment.java:32-36` 的 `addPreferencesFromResourceRegistry`）；在 `MainSettingsFragment` 的 `main_settings.xml` 加分类入口（需按现有 registry 模式；不改现有字幕系统设置项 `caption_settings_key`）。
  - 开关与目标语言读写都用 `PreferenceManager.getDefaultSharedPreferences(context)`（与 `Player.getPrefs()` 同一份），controller 监听 `OnSharedPreferenceChangeListener` 或每次 `onCues` 读取当前值（更简单：`setEnabled/setTarget` 由设置页回调 + 启动时读）。
- 不要动 `caption_user_set_key`、不要动 `caption_none` 项、不要动 `preferredTextLanguages/preferredTextRoleFlags/rendererDisabled` 逻辑。

#### 2.6.9 线程模型（明确）

- **主线程**：`VideoPlayerUi.onCues`、`onTextTracksChanged`、`onMetadataChanged`、`buildCaptionMenu`、`setCues`、所有 controller 状态（`epoch`、active cues、译文映射、debounce 队列、status）；`Player.onCues` → `UIs.call` 同步主线程（依据 §2.2）。
- **工作线程**：`engine.translateBatch`（网络/本地推理）在注入的 `CoroutineDispatcher`（`Dispatchers.IO` 或引擎自己的）上；缓存磁盘读写也在 IO。App 现有协程依赖：`kotlinx.coroutines.rx3` 等（`app/build.gradle.kts:258`），Kotlin 已启用；若走 Java，用 `ExecutorService` + `Handler(Looper.getMainLooper())`，但建议 Kotlin controller。
- **回主线程**：`withContext(Dispatchers.Main.immediate)`；或 `Handler.post`。所有 `binding.subtitleView.setCues`/状态 View 操作只在主线程。
- **并发**：同一时刻只允许一个 batch 在飞（或按 `key` single-flight）；`epoch` 校验；避免在 `onCues` 里同步调用引擎（会卡主线程/ANR）。
- **取消**：协程 `Job.cancel()` 向引擎传播（HTTP 客户端需支持取消，如 OkHttp `Call.cancel()` 或 Ktor `CancellationException`）；`CancellationException` 不当作失败 UI。
- 若引擎是回调式：`suspendCancellableCoroutine` 包一层，并在取消时取消底层请求。

#### 2.6.10 配置变更/进程重建（B 目标）

- **配置变更（旋转、主题切换）**：`MainActivity` 无 `android:configChanges` → Activity 重建；`PlayerService` 存活 → `Player` + controller + `MainPlayerUi` 存活；新 `VideoDetailFragment` 实例 `onServiceConnected` 重新绑定、把 `MainPlayerUi` root 重新挂到新的 `playerPlaceholder`（`VideoDetailFragment.java:1295-1310`）；UI 实例未变、listener 仍有效；controller 状态保持。全屏切换同 UI 实例（§2.4）。验证点：旋转后译文仍在；pending 请求不重复；`epoch` 未变。
- **Popup↔Main 切换**：`Player.java:570-604` 销毁旧 UI、建新 UI；controller 在 Player 上不变；新 UI `attach` 时 controller 立即 `host.render(snapshot)`（`last rendered cues + status`）→ 当前 cue 的双行/状态立刻恢复；随后新 `onCues` 正常覆盖。若旧 UI 的 `onCues` 在队列里晚到，需保证 controller 只接受当前 host 并 epoch 校验。
- **进程被杀/重建**：controller 内存全丢；`PlayerService` `START_NOT_STICKY` 不自动恢复播放。重新打开后：`caption_user_set_key`、翻译开关、目标语言从 SharedPreferences 恢复；`buildCaptionMenu` 在 `onTextTracksChanged` 时重新应用选中字幕；新 controller 重新从空 cache 开始；Room 缓存（若做）可即时命中；不持久化「翻译中」状态/失败状态/epoch。不要把 `Cue`（含 Bitmap/Spans）或 `Tracks` 写入 saved state。
- **Service 被系统停止/重建**：`PlayerService.onDestroy` → `cleanup` → `player.destroy()`（`PlayerService.java:206-228`）→ controller.dispose 必须取消所有 job，避免泄漏 Service/context 引用。`Player` 在 `initPlayer` 时可能重建（`:606-623`），controller 要挂 `Player` 生命周期而不是 `ExoPlayer` 实例；`initPlayer` 多次调用不重建 controller（或重建时同步清 epoch/状态）。
- **不依赖全局单例**：如果图省事放 static singleton，进程重建后同样丢；而且 Activity/Service 泄漏风险；优先 Player 实例持有。

### 2.7 字幕侧「不要做」清单

- ❌ 不要改 `trackSelector` 的 `preferredTextLanguages`/`preferredTextRoleFlags`/`rendererDisabled` 或 `caption_user_set_key` 语义；不要为了「翻译开启」而自动打开字幕（会破坏「关闭字幕」）。
- ❌ 不要在 `VideoPlaybackResolver` 里替换字幕源/改 role flag（会改变选轨与自动字幕回退）；除了加 `.setId()`。
- ❌ 不要把翻译完成前就清空/阻塞原字幕；原文永远是第一优先级。
- ❌ 不要把合并后的 cues 再回灌 controller / 缓存为原文。
- ❌ 不要在 `onCues` 主线程做网络/磁盘/JSON/大字符串 hash。
- ❌ 不要假设 `onCues` 会给全量 cue 表/未来 cue；不要假设只回调一次/非空。
- ❌ 不要用 `format.language` 当语言码（它是本地化显示名，带 `(auto-generated)`；RTL 语言 stem 逻辑见 `PlayerHelper.java:146-158`）。
- ❌ 不要在播放器 `SurfaceView` 父级上做快照模糊（同 A 的陷阱）。
- ❌ 不要用 `GlobalScope` / 未绑定生命周期的线程；在 `Player.destroy` 不取消会泄漏。
- ❌ 不要用「翻译中」占位替换原文（用户切字幕/引擎慢时会以为字幕坏了）。
- ❌ 不要忘记 `cue.text == null`（图片字幕）与空 cue 列表。
- ❌ 不要对自动字幕的每个增量字做请求（风暴）；稳定窗 + 去重 + 取消未发送旧文本。

### 2.8 字幕侧分阶段实施清单（B 目标）

| 阶段 | 内容 | 验收 | 估时 |
|---|---|---|---|
| B0（可选/前置） | `VideoPlaybackResolver` 加 `SubtitleConfiguration.id`；在 `onTextTracksChanged` 解析 `format.id` 得到 trackKey/languageTag/isAuto；加 `Player` 持有 controller 的骨架 + 空 engine（永远原文） | 所有字幕/自动字幕/关闭字幕行为与现在完全一致；日志能打出每个 track key | 0.5–1 天 |
| B1 | 新包 `player.subtitle`：接口、controller、内存 LRU、debounce/batch、epoch 取消、状态机；`VideoPlayerUi.onCues` 接入 + `attach/detach`；`onTextTracksChanged`/`onMetadataChanged` 接入 | 打开翻译后：原文先出、译文后到并双行；切字幕/视频/关字幕立即清空且无旧译文闪现；缓存命中即时 | 3–5 天 |
| B2 | 状态胶囊（`player.xml` + `VideoPlayerUi`）；失败重试；`buildCaptionMenu` 翻译开关项（临时用固定目标语言或 prefs 默认）；设置项/目标语言 | 翻译中/失败重试可点；关字幕→开字幕可恢复；不遮挡控制 | 1.5–2.5 天 |
| B3 | 持久化缓存（Room/文件，可选）；自动字幕稳定窗调优；跨视频缓存验证；内存/请求限流 | 杀进程重开命中缓存；自动字幕无请求风暴 | 2–3 天 |
| B4（可选） | 字幕文件预取预翻译（若首现延迟不可接受）；或引擎流式输出 | 首现延迟指标达标 | 3–5 天 |
| 测试 | controller 单测（假 engine/时钟）：缓存 key、batch、epoch、空 cues、自动字幕抖动、失败重试；真机：切轨/切视频/队列/全屏/Popup/旋转/杀进程 | 见 §4 | 2–3 天 |

总计（B0–B2 可用版本）约 **5–8.5 人日**；含 B3 约 **7–11.5 人日**；含 B4 再加 3–5。

### 2.9 外部 API 依据（ExoPlayer 2.19.1）

- `Cue` 为 `public final class`，`text` 为 `public final CharSequence`，有 `Cue.buildUpon()` 与 `Cue.Builder.setText(CharSequence)`：<https://exoplayer.dev/doc/reference/com/google/android/exoplayer2/text/Cue.html>、<https://exoplayer.dev/doc/reference/com/google/android/exoplayer2/text/Cue.Builder.html>。
- `MediaItem.SubtitleConfiguration` 的 `id` 会传播给字幕轨 `Format.id`（`setId`）：<https://exoplayer.dev/doc/reference/com/google/android/exoplayer2/MediaItem.SubtitleConfiguration.html>（ExoPlayer commit `2e55643` 加入该字段）。
- `ExoPlayer.Builder` 默认 Looper = 当前线程 Looper / 应用主线程 Looper；listener 回调发生在构造线程：<https://exoplayer.dev/doc/reference/com/google/android/exoplayer2/ExoPlayer.Builder.html>；源码注释（`ExoPlayer.java` Builder 默认值）见 <https://github.com/google/ExoPlayer/blob/dd430f70/library/core/src/main/java/com/google/android/exoplayer2/ExoPlayer.java>。
- 说明：以上为官方 2.19.1 文档（该库已 deprecated，媒体3 为继任）；本仓库通过 `gradle/libs.versions.toml` 锁定 2.19.1，**实现时请以编译结果为准**。

---

## 3. 汇总：推荐 PR 拆分与依赖

**A（可并行）**
1. `glass-tokens`: attrs/dimens/drawables/styles tokens（无行为变化，先合，避免后续冲突）。
2. `glass-chrome`: window backdrop + toolbar + tabs + drawer（依赖 1）。
3. `glass-lists`: item styles + 17 layouts + feed CardView（依赖 1；与 2/4 可并行）。
4. `glass-video-detail`: 两个 detail layout + VDF 硬编码（依赖 1）。
5. `glass-player`: player.xml + PlayQueueActivity + queue panel（依赖 1；**固定深色**）。
6. `glass-settings-dialogs`: settings 主题/preference + Dialog/AlertDialog/Popup 主题（依赖 1）。
7. `glass-blur`: RenderEffect/window blur/fallback/开关（依赖 1–6 中至少 chrome/dialog；可最后）。
8. `edge-to-edge`（可选、独立）：去掉 v35 opt-out + insets 全站（依赖 2–6，风险高）。

**B**
1. `subtitle-track-id`: resolver `.setId` + track parse（B0）。
2. `subtitle-translation-core`: 新包接口/controller/cache/engine 占位 + `VideoPlayerUi` 接入（B1）。
3. `subtitle-translation-ui`: 状态胶囊 + 重试 + caption menu 开关 + 设置页（B2）。
4. `subtitle-translation-persist`: Room/缓存调优（B3）。
5. `subtitle-translation-prefetch`（可选 B4）。

**A 与 B 的交点**：`player.xml`（字幕 View 与状态胶囊）、`VideoPlayerUi.java`（`onCues`/`onTextTracksChanged`/`showCaptionMenu`）、`styles.xml` 的 settings/dialog、`appearance_settings.xml`。建议 A5/A6 与 B2 的设置项由同一人协调，避免 `player.xml`/`VideoPlayerUi.java` 冲突。

---

## 4. 验证清单（实现后）

**A（UI）**
- [ ] Light / Dark / Black 手动切换 + 跟随系统（日夜切换）四路径；每个主要页面（main feed、subscriptions、channel、search、video detail、fullscreen player、popup player、queue、settings、download dialog、playback parameter dialog、drawer）无「半截主题」。
- [ ] 15 个服务主题抽 YouTube / SoundCloud / PeerTube / media.ccc.de / Bandcamp 各检查 toolbar/选中项/FAB/搜索。
- [ ] 列表 list / grid / card 三模式 + 横屏大屏（`layout-land/*`、`layout-large-land/*`）；ripple 仍在圆角内。
- [ ] 可读性：亮缩略图/头像/视频帧上的玻璃文本；浅色下 toolbar/FAB/图标对比；Black 主题玻璃不发灰。
- [ ] 大字号（fontScale 1.3/2.0）、RTL、TV 焦点框（`FocusOverlayView`）、手势导航/三键导航、v35 上仍非强制 edge-to-edge。
- [ ] 性能：滚动帧率（列表无 RenderEffect）、内存、低端机关闭模糊开关、切后台/旋转不泄漏 Bitmap。
- [ ] Dialog/Popup/AlertDialog（PlaybackParameterDialog、LoadingDialog、DownloadDialog、Select*、PlaylistCreationDialog、FeedGroup*、caption/quality/audio/speed 菜单）全部玻璃且不破圆角/inset。
- [ ] 视频详情内嵌 ↔ 全屏 ↔ 关闭 mini-player ↔ 旋转，玻璃与 system bar 正常。

**B（字幕）**
- [ ] 普通字幕（VTT/SSA/TTML 视服务）与自动字幕都能：原文先显示 → 译文到达后双行；无译文时原样；关闭翻译回到原样。
- [ ] 关闭字幕（`caption_none`）后无译文残留、无请求；再开字幕/选另一种语言：旧译文不闪回。
- [ ] 同一视频切语言/自动↔手动；切下一个视频（队列/相关视频）；队列上一首/下一首；seek 前后；暂停下 seek；空 `onCues` 清屏。
- [ ] 缓存命中即时；重复句子不重复请求；自动字幕快速增量不产生请求风暴（日志计数）。
- [ ] 失败场景：断网/超时/引擎 5xx → 原文仍在 + 失败重试胶囊；点击重试成功；连续失败不刷屏；切 cue 不留旧错误。
- [ ] 内嵌 ↔ 全屏状态保持；Main ↔ Popup 切换后当前 cue 的双行/状态恢复；Audio 模式无异常；旋转（Activity 重建）状态保持。
- [ ] 杀进程重开：字幕选择/翻译开关/目标语言恢复；缓存（如做）命中；无崩溃/无泄漏。
- [ ] 大字号/长译文/多行原文/中文+英文混排/RTL 原文；cue 位于顶部（`line`/`an8`）时不顶出/不遮挡 bottom controls。
- [ ] 单元测试：cache key（源/目标/引擎版本/规范化）、batch 拆分与去重、epoch 取消、debounce（自动字幕抖动）、空 cues、图片 cue、合并只改 text 保留 line/position、失败重试次数、host detach 后不再回调。

---

## 5. 待确认/未验证项

1. 未编译：本机无 Gradle 缓存/未跑 assemble；`SubtitleConfiguration.Builder#setId`、`Format.id`、`Format.roleFlags`、`Cue.buildUpon()`、`View.setRenderEffect` 的编译可用性需实现时确认（文档依据见 §2.9）。
2. `setApplyEmbeddedStyles(false)` 时自定义 span（译文缩小/变色）是否被 `SubtitleView` 应用，需真机验证；本方案不依赖它。
3. 顶部定位 cue（ASS `\an8` / `lineType=NUMBER`）加一行后的裁切行为需用实际服务（YouTube 自动字幕/媒体 ccc SSA）验证。
4. API 31+ 快照模糊在目标 OEM/低端机上的性能与 `isCrossWindowBlurEnabled` 行为需实测；本报告把它定义为纯增强。
5. `MaterialCardView`（material 1.11）替换 `androidx.cardview.widget.CardView` 的兼容性（minSdk 23、AppCompat 主题下）需小范围试编译。
6. About（Compose）主题一致性、Settings 未来 Compose 迁移不在本报告改动范围；若要求全 app 一致需另开任务。
7. 翻译引擎选型/网络合规/隐私（字幕文本外发）/离线需求未定；本报告只定义接口与状态机，不选引擎。
8. `getCurrentStreamInfo()` 对本地/无 StreamInfo 的条目可能为空；videoKey fallback 用 `player.getCurrentItem()`（`Player.java:2444-2447`）的 URL，需确认其可用性（`PlayQueueItem` 在 `player.playqueue` 包）——已看到 `getCurrentItem()` 可返回 `PlayQueueItem`。
9. 本报告的 `actionColor`/浅色 toolbar 方案有两种（服务色 tint 玻璃 vs 中性浅玻璃）；建议先做前者，后者需全站图标/FAB 回归。

---

## 6. 行号速查（按文件）

### A（UI）
- `app/src/main/res/values/styles.xml`：OpeningTheme 3-14；Base.V21 16-23（`actionColor` 18）；Light 26-47；Dark 50-71；Black 74-87；Dialog 89-120；Settings 122-133；Router 135-156。
- `app/src/main/res/values/attrs.xml`：4-20（自定义 `windowBackground` 13）。
- `app/src/main/res/values/colors.xml`：Light 12-25；Dark 27-41；Black 43-50；杂项 52-66；`colors_services.xml` 服务色。
- `app/src/main/res/values/styles_misc.xml`：DarkPopupMenu 69；ToolbarTheme 71-77；ToolbarPopupTheme 78-80；FloatingActionButtonTheme 65-67；PlayQueueItem 58-63；CircularImageView 105-108。
- `app/src/main/res/values/styles_services.xml`：服务 overlay 4-19（YouTube）等。
- `app/src/main/res/values-v27/styles.xml:6-18`；`values-v29/styles.xml:5-19`；`values-v35/styles.xml:6-9`；`values-night/colors.xml:4-5`；`values-night/styles.xml:4-7`。
- `app/src/main/java/org/schabi/newpipe/util/ThemeHelper.java`：setTheme 59-76；isLightThemeSelected 84-91；getDialogTheme 100-102；getMinWidthDialogTheme 111-114；getThemeForService 125-180；getSettingsThemeStyle 183-213；resolveColorFromAttr 222-231；setDayNightMode 322-333；getGridSpanCountStreams 396-401；getThemeOrDefault 416-435。
- `MainActivity.java`：主题 148-150；inflate/setContentView 169-180；setupDrawer 241-268；drawer header 401-416；drawer menu 276-320。
- `app/src/main/res/layout/activity_main.xml:11-28`；`toolbar_layout.xml:9-24`；`drawer_layout.xml:2-10`；`drawer_header.xml:7,14,67,103`；`fragment_main.xml:9-17`（背景 13）；`MainFragment.java:246-256`。
- 列表：`list_stream_item.xml:6-12`；`list_stream_card_item.xml:12-18`；`list_stream_grid_item.xml:7-13`；`list_channel_card_item.xml:6-12`；`feed_group_card_item.xml:2-13`；`feed_group_card_grid_item.xml:12,35`；`list_comment_item.xml:13`；`layout-land/list_stream_card_item.xml`；`play_queue_item.xml`。
- 视频详情：`fragment_video_detail.xml:8,16-22,30-35,144-147,153-158,160-168,316,403-408,554-559,581-597,601-606`；`layout-large-land/fragment_video_detail.xml:8,155,166,606-611`；`VideoDetailFragment.java:1295-1310,1313-1319,1598-1603,2001-2039,2108-2114,2344-2364`。
- 播放器：`player.xml:7,24-29,31-45,58-62,96-300,305-320,468-476,489-499,596-602,718-726`；`VideoPlayerUi.java:185-187,859,897`；`MainPlayerUi.java:479-487,934-968`；`drawable/player_controls_background.xml`、`player_controls_top_background.xml`。
- 设置：`settings_layout.xml:10-22`；`settings_category_header_layout.xml:7-17`；`BasePreferenceFragment.java:22-48`；`SettingsActivity.java:90-101`；`AppearanceSettingsFragment.java:59-61`；`res/xml/appearance_settings.xml`。
- Dialog：`styles.xml:89-133`；`DownloadDialog.java:215`；`PlaylistCreationDialog.java:50,55`；`FeedGroupDialog.kt:108`；`FeedGroupReorderDialog.kt:43`；`SelectChannelFragment.java:64`；`SelectFeedGroupFragment.java:64`；`SelectKioskFragment.java:49`；`PlaybackParameterDialog.java:146-152`；`LoadingDialog.java:39`；`VideoPlayerUi.java:189-195`。
- `PlayQueueActivity.java:92-108`；`activity_player_queue_control.xml:10-29`；`activity_main.xml:21-28`。
- 自定义 View 目录：`app/src/main/java/org/schabi/newpipe/views/`（可加 `GlassPanelLayout`/`GlassBlurHelper`）。
- `gradle/libs.versions.toml`（agp 9.5.2、exoplayer 2.19.1、material 1.11.0、compose 1.13.0）；`app/build.gradle.kts:223`（projects.shared）、`:254`（material）、`:276-283`（exoplayer）、`:258`（coroutines）。

### B（字幕）
- `VideoPlaybackResolver.java:138-168`（字幕源构造、role flag 147-149、Language 155、Merging 164-168）；`PlayerHelper.java:120-143`（captionLanguageOf）、`:146-158`（stem）、`:320-328`（getCaptionStyle）、`:344-351`（getCaptionScale）。
- `Player.java`：UIs 247/316-320；PlayerUiList init 570-604；initPlayback 606-623；initPlayer 625-654（ExoPlayer.Builder 630-634）；handleIntentPost 550-559；onTracksChanged 1425-1432；onPositionDiscontinuity 1443-1488；onCues 1495-1498；getCaptionRendererIndex 2078-2090；getCurrentStreamInfo 2329-2331；getContext 2390-2392；getPrefs 2394-2397；getCurrentMetadata 2440-2442；getCurrentItem 2444-2447；prefs 293。
- `PlayerUiList.java`：8-22、34-48、57-65、75-80、86-89。
- `PlayerUi.java`：onTracksChanged 161-162；onCues 181-182；onMetadataChanged 189-190；onCues 的 @see 178-180。
- `VideoPlayerUi.java`：类声明 97-98；initViews 178-205（setupSubtitleView 179、PopupMenu 189-195）；initPlayer/initPlayback 399-415；destroyPlayer/destroy 419-431；onMetadataChanged 1074-1092；buildCaptionMenu 1225-1305（off 1233-1245、选语言 1247-1274、恢复偏好 1277-1304）；onCaptionClicked 1410-1416；onTextTracksChanged 1429-1470；onCues 1472-1476；setupSubtitleView 1478-1483；abstract setupSubtitleView 1489。
- `MainPlayerUi.java:84`（类）、`:552-555`（字幕大小）；`PopupPlayerUi.java:45,437-440`。
- `PlayerService.java`：onCreate 87-122（setTheme 93）；onStartCommand 125-180（new Player 139、START_NOT_STICKY 170/179）；onDestroy 206-218；cleanup 220-233。
- `settings_keys.xml:283-285`；`PlayerHelper.caption*`。
- `player.xml:24-29`（SubtitleView）。
- `AndroidManifest.xml:42-53`（MainActivity 无 configChanges）；`VideoDetailFragment.java:1295-1310`（reparenter）、`:2344-2364`（bottom sheet）；`MainPlayerUi.java:934-968`（toggleFullscreen）。
- `app/src/main/res/xml/appearance_settings.xml`、`main_settings.xml`；`BasePreferenceFragment.java:32-36`（SettingsResourceRegistry）。
- 建议新包：`app/src/main/java/org/schabi/newpipe/player/subtitle/` → `SubtitleTranslationEngine.kt`、`SubtitleTranslationController.kt`、`SubtitleTranslationCache.kt`、`SubtitleCueComposer.kt`、`SubtitleTrackDescriptor.kt`；新布局 id：`player.xml` 的 `subtitleTranslationStatusView`。
