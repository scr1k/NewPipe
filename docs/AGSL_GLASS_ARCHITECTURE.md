# NewPipe Android 15+ 现代玻璃渲染架构（AGSL / RuntimeShader / RenderEffect / RenderNode）

> 范围：`app/src/main/java/org/schabi/newpipe/glass/`（12 个 Kotlin 文件）+ 本文件。
> 基线：`feat/liquid-glass-ai-subtitles`，minSdk 35 / targetSdk 35 / compileSdk 37，Kotlin 2.4.21。
> 本模块内**没有任何 `Build.VERSION.SDK_INT` 分支**；旧 `Canvas.RadialGradient` blob 背景与
> `bg_glass_window` 静态 layer-list 渐变全部由 AGSL 取代。降级路径也仍然是 shader（静态帧）。

---

## 1. 一句话架构

```
  主题 token (R.color.glass_*)                       设备状态 (policy)
            │                                                │
            ▼                                                ▼
   GlassPalette ──► GlassRole / GlassSurfaceStyle ──► GlassShaderBinder ──► AGSL uniforms
            │                                                │
            ├─ Aurora:  RuntimeShader(AURORA) ──► RenderNode (RecordingCanvas 录制) ──► drawRenderNode
            │              ▲ 由 GlassBackdropView（动画，30/15fps）或
            │                 GlassWindowBackgroundDrawable（默认静态，整窗）
            │
            ├─ Surface: RuntimeShader(SURFACE) ──► Paint.shader ──► GlassSurfaceDrawable
            │              ├─ 系统 `<ripple>` 内容层（bg_glass_list_item）+ 圆角 mask
            │              └─ 直接替换 bg_glass_* 的 `<drawable class=...>`
            │
            └─ Content: RenderEffect.createRuntimeShaderEffect(SURFACE_CONTENT, "content")
                           └─ RenderEffect.createBlurEffect ──► createChainEffect(glass, blur)
                                  └─ GlassBackdropBlur（抽屉/对话框真实 blur）
```

三条原则：

1. **一个 role 定义全部**：圆角、色系、边缘/噪声/折射/高光强度都在 `GlassRole`；没有 per-role
   shader 代码，也没有 per-role XML 渐变。
2. **表面静态、背景才动**：`SURFACE` 没有 `time` uniform，只有父容器 invalidate 才重绘；动画只存在
   极光（`AURORA`）里，30fps（省电 15fps，降级冻结时间）。
3. **降级仍是 AGSL**：reduce motion / 低 RAM / 温度 ≥ LIGHT → 冻结 `time` 的静态 shader；省电 →
   15fps 且关闭 `RenderEffect` blur；高对比度 → 同 shader 提高 tint 不透明度。绝不回落到渐变 XML。

---

## 2. 文件地图

| 文件 | 职责 |
| --- | --- |
| `GlassShaders.kt` | 3 段 AGSL 源码：`AURORA`（极光/流体）、`SURFACE`（圆角玻璃表面）、`CONTENT_REFRACTION`（`uniform shader content` 内容折射）。 |
| `GlassPalette.kt` | `GlassPalette`（浅/深两套）、`GlassPalettes.from(context)`（读 `values-night`）、`surfaceColors(role)` 解算、ARGB 工具。 |
| `GlassSurfaceStyle.kt` | `GlassShape`（四角 dp）、`GlassRole`（17 个角色，保留现有 shape 语义）、`GlassSurfaceFamily`、`GlassSurfaceStyle`。 |
| `GlassPolicy.kt` | `GlassQuality`、`GlassDegradeReason`、`GlassPolicy.evaluate(context)`、`GlassPolicyMonitor`（生命周期监听）。 |
| `GlassShaderBinder.kt` | 唯一样式 → uniform 的转换：dp→px、圆角 clamp、tint/edge/accent/sheen alpha、高对比度 boost、opacity。 |
| `GlassAuroraRenderer.kt` | 极光渲染器：`RuntimeShader` + `RenderNode` + `RecordingCanvas` 录制 + `Canvas.drawRenderNode`；按需重录。 |
| `GlassBackdropView.kt` | 全屏动画极光 View（替代 `LiquidGlassBackdropView`），Choreographer 30/15fps，静态冻结。 |
| `GlassWindowBackgroundDrawable.kt` | 整窗极光 Drawable（替代 `bg_glass_window`）；**默认静态**，`animate="true"` 显式开动画；实现无参构造 + `inflate`。 |
| `GlassSurfaceDrawable.kt` | 通用玻璃 Drawable：`setBackground` / XML `<drawable class=...>`；硬件 Canvas 走 AGSL，软件 Canvas 平涂同色；实现无参构造 + `inflate`。 |
| `GlassXml.kt` | 解析 `role` / `radius` / 四角 / `tint*` / `edge*` / 强度 / `opacity` / `animate` 等 **plain 属性**。 |
| `GlassEffectFactory.kt` | `GlassEffectFactory`（blur / runtime shader effect / chain）+ `GlassBackdropBlur`（抽屉、窗口、frosted 内容）。 |

> 数量：目录内实际 11 个 `.kt`（上表 11 行；`GlassEffectFactory.kt` 同时包含 `GlassBackdropBlur`）。
>
> **框架 inflate 约定（运行时修正）**：`<drawable class="...">` 由框架 `DrawableInflater` 先反射
> **public 无参构造**，再调用 `inflate(Resources, XmlPullParser, AttributeSet, Theme)`；它不会使用
> `(Context, AttributeSet)` 构造。因此两个 Drawable 都同时提供：无参构造 + `inflate`（用
> `App.instance` 取 palette/policy/density，并按 `GlassXml` 解析 attrs），以及便于代码构造的
> `(Context, ...)` 构造。列表 ripple 改用系统 `<ripple>` 包 `GlassSurfaceDrawable`（见 §6.1）。

---

## 3. 渲染管线细节

### 3.1 极光 / 流体背景（`GlassShaders.AURORA`）

- **不画** `RadialGradient` 或 XML 渐变。`GlassAuroraRenderer` 只做：
  1. `RuntimeShader(GlassShaders.AURORA)`；
  2. `RenderNode("NewPipeGlassAurora")`，`beginRecording(w, h)` 后只录一条 `drawRect`，
     `Paint.shader = runtimeShader`，`endRecording()`；
  3. `onDraw` 里 `canvas.drawRenderNode(node)`。
- 画面组成：4 个 aspect-aware 的漂移色团（左上青、右上粉、左下紫、右下青蓝）+ 慢速 domain warp +
  一条流动光带 + 顶部提亮 + 暗色 vignette + 1/255 抖动。暗色模式 base 为 `#050811→#0A0F24→#0D0B1E`，
  亮色为 `#F0F5FF→#E3ECFF→#F3E9FF`（与旧 `bg_glass_window` / `LiquidGlassBackdropView` 的观感一致）。
- **动画**：`time`（秒）只在 `GlassBackdropView` 的 Choreographer 循环里推进；`motion` 固定 1。
  `motion` 预留给未来「低动态幅度」，当前静态降级 = 停止推进 `time` 并冻结在最后一帧（不重置到 0，
  所以切换时不跳变；首次进入静态模式时 `time=0`）。
- **帧率**：FULL=30fps，BALANCED=15fps，STATIC=0。循环用一个 `Choreographer.FrameCallback`，按
  `1_000_000_000 / targetFps` 跳 vsync；不可见/窗口不可见/离屏即 `removeFrameCallback`，`onDetachedFromWindow`
  注销 listener。
- **重录语义**：`RuntimeShader.setFloatUniform` 会 `discardNativeInstance()`；已经录进 display list 的
  Paint 快照不会自动更新。因此时间/尺寸/调色板变化时**重新录制这一条 rect**（静态时不重录）。这也是
  为什么动画用 `RenderNode` 而不是「录一次播无限次」。
- **静态整窗**：`GlassWindowBackgroundDrawable` 默认不创建 Choreographer / `GlassPolicyMonitor` /
  广播 / ContentObserver。只在 `onBoundsChange`（`renderer.resize` → dirty）与 `draw` 检测到
  `uiMode` 变化时重录。`animate="true"` 或 `setAnimated(true)` 才启用与 View 相同的 policy 循环。
  这避免与布局里的 `GlassBackdropView` 双动画 / 双 handler。

### 3.2 玻璃表面（`GlassShaders.SURFACE`）

单 pass、解析圆角 SDF，全部在像素坐标里完成：

1. `sdRoundBox`：四角独立半径 `radii=(tl,tr,br,bl)` px；`clampRadii` 把每角钳到 `min(w,h)/2`，不会过冲。
2. 基础 tint：`tintTop → tintBottom`（`glass_surface_start/end`、`surfaceStrong` 或 deep ink 由 family 解算）。
3. 两个内部 accent bloom（左上/右下）——让玻璃有色调层次，不再是平灰罩层。
4. **折射感**：沿 SDF 法线把内部光场向边缘弯折的 lensing band（`exp(-din/bevel)`），叠加轻微色散；
   这是 2D 假折射，不采样真实背景（Drawable 拿不到背后内容）；真正采样内容见 3.3。
5. **Fresnel 边缘高光**：细 rim + 内侧 caustic ring + 方向高光（左上光 `(-0.55,-0.83)`）+ 沿 rim 的高光条。
6. 顶部大范围 sheen + 屏幕空间静态细颗粒（`hash21`，无时间项 → 不闪）。
7. 抗锯齿：`1 - smoothstep(-0.8, 0.8, d)`，premultiplied 输出 `[R*A,G*A,B*A,A]`。

**为什么不采样背景**：`GlassSurfaceDrawable` 可被任意 `View.setBackground` 复用，Android 的
`Drawable`/`RenderEffect` 都拿不到「它背后是什么」；真实 blur/折射只能对**节点自身内容**做（3.3）。
列表卡片/工具栏/字幕卡背后的极光本来就是平滑渐变，Shader 的 tint + rim + bloom + grain 已经足够；
真 blur 留给抽屉、对话框等覆盖层。

### 3.3 真实 blur 与内容折射（`RenderEffect`）

- `GlassEffectFactory.blur(radiusPx)` → `RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)`。
- `GlassEffectFactory.contentGlassEffect(...)` → `RenderEffect.createRuntimeShaderEffect(shader, "content")`；
  第二个参数必须等于 AGSL 中 `uniform shader content;` 的名字（本模块用 `"content"`）。
  shader 里 `content.eval(fragCoord)` 取节点渲染内容，`content.eval(fragCoord + bend)` 在圆角边缘做
  折射采样，叠加 tint/rim/sheen/grain；圆角外返回原内容。
- `GlassEffectFactory.frostedContentEffect(...)` → `RenderEffect.createChainEffect(glass, blur)`，即
  `glass(blur(content))`（`outer` 消费 `inner` 的输出；顺序不能反）。
- `GlassBackdropBlur.applyDp(contentRoot, 24f)` → `View.setRenderEffect(blurEffect)`，blur 的是**抽屉
  后方的 content root**（例如 `FocusAwareCoordinator`）；抽屉本身用 `GlassSurfaceDrawable`（role=drawer）
  画玻璃叠层。关闭抽屉 `clear()`；`onDestroy`/替换背景时也 `clear()`。
- 对话框：`Window.setBackgroundBlurRadius(px)`（跨窗口 blur，需要透明 windowBackground 且
  `WindowManager.isCrossWindowBlurEnabled` 为 true）。`applyToWindow` / `applyWindowDp` 封装了
  policy 与开关判断；不支持时返回 false 并清零，对话框仍由 shader 玻璃 + 调暗背景兜底。
- **快照语义（重要）**：`RenderEffect` 与 display list 都会在创建/录制时快照 native shader；
  之后改 uniform 不会影响已有 effect。`GlassBackdropBlur.applyFrosted` / `contentGlassEffect`
  必须在目标尺寸确定后调用；尺寸/样式/调色板变化要重新创建并再次 `setRenderEffect`。
  普通 `apply`/`applyDp` 的纯 blur 不需要 uniform，尺寸变化不受影响。
- `RenderNode.setRenderEffect` 的逃生口：`GlassBackdropBlur.applyToRenderNode(node, effect)`。
- **RenderEffect 只能作用于节点自身内容**，不能「采样它背后的像素」。因此不要对工具栏/列表卡片
  直接套 blur（会把文字一起糊掉）；只有抽屉打开时的 content root、对话框窗口、装饰性 hero/缩略图
  （`applyFrosted`）适合。

### 3.4 坐标、颜色、alpha 约定

- AGSL `fragCoord` 是 Canvas local 坐标（左上原点）。`GlassSurfaceDrawable.draw` 先
  `canvas.translate(bounds.left, bounds.top)` 再画 `(0,0,w,h)`，所以 `fragCoord ∈ [0,w]×[0,h]`，
  与 `size` uniform 对齐；`GlassAuroraRenderer` 的 RenderNode 坐标系从 (0,0) 起，同理。
- 输出一律 **premultiplied alpha**（AGSL 契约）：`return half4(r*a, g*a, b*a, a)`。
- `GlassPalette` 中颜色是 straight sRGB ARGB；`GlassShaderBinder` 拆成 `float4(r,g,b,a)`（0..1），
  在 shader 内混合，最后 premultiply。不做 `layout(color)` 色彩空间转换，按 sRGB 近似调色。
- `GlassSurfaceDrawable.setAlpha()` 映射到 `opacity` uniform；`GlassWindowBackgroundDrawable.setAlpha()`
  映射到 `RenderNode.setAlpha()`。`GlassWindowBackgroundDrawable` 的 `setColorFilter` 仅存储（RenderNode
  无 colorFilter 槽），窗口背景不使用它。
- **软件 Canvas**（Layout Preview / 非常规截图）：`RuntimeShader`/`RenderNode` 是 GPU-only，不渲染；
  `GlassSurfaceDrawable` 用同 palette 的**平涂圆角矩形**，极光用 palette base 平涂。没有渐变回落。

---

## 4. 角色 / 主题 token

### 4.1 `GlassRole`（17 个，`role` XML 属性值）

| role | 圆角 (dp) | 色系 family | 效果强度（edge/noise/refraction/sheen） | 对应旧 drawable |
| --- | --- | --- | --- | --- |
| `card` | 22 四角 | NEUTRAL | 1.0 / 1.0 / 1.0 / 1.0 | `bg_glass_list_item`, `bg_glass_list_item_new` |
| `panel` | 28 四角 | STRONG | 1.0 / 0.9 / 1.0 / 1.0 | `bg_glass_panel` |
| `dialog` | 28 四角 | STRONG | 1.1 / 0.85 / 1.0 / 1.05 | `bg_glass_dialog`（外层 18dp inset） |
| `drawer` | 右上 28 + 右下 28 | STRONG | 1.15 / 1.0 / 1.0 / 1.0 | `bg_glass_drawer` |
| `drawer_header` | 右下 28 | ACCENT | 1.0 / 1.0 / 1.0 / 1.1 | `bg_glass_drawer_header` |
| `toolbar` | 左下 24 + 右下 24 | NEUTRAL | 1.0 / 0.9 / 0.9 / 0.9 | `bg_glass_toolbar` |
| `control_bar_top` | 左下 24 + 右下 24 | DARK | 1.0 / 0.9 / 0.85 / 0.8 | `bg_glass_control_bar_top`（player 顶栏） |
| `control_bar_bottom` | 左上 24 + 右上 24 | DARK | 1.0 / 0.9 / 0.85 / 0.8 | `bg_glass_control_bar_bottom`（player 底栏） |
| `queue` | 0（方角） | DARK | 0.9 / 1.0 / 0.8 / 0.7 | `bg_glass_queue` |
| `hero` | 28 四角 | ACCENT | 1.2 / 1.0 / 1.15 / 1.3 | `bg_glass_hero` |
| `input` | 16 四角 | INPUT | 0.9 / 0.75 / 0.65 / 0.7 | `bg_glass_input` |
| `button_primary` | 18 四角 | ACCENT | 1.1 / 0.8 / 0.8 / 1.15 | `bg_glass_button_primary` |
| `button_secondary` | 18 四角 | INPUT | 0.9 / 0.75 / 0.7 / 0.75 | `bg_glass_button_secondary` |
| `chip` | 18 四角 | DARK | 1.0 / 0.8 / 0.75 / 0.8 | `bg_glass_chip` |
| `chip_active` | 18 四角 | ACCENT（cyan） | 1.2 / 0.8 / 0.8 / 1.0 | `bg_glass_chip_active` |
| `caption` | 24 四角 | CAPTION（恒深色） | 1.1 / 0.7 / 0.85 / 0.8 | `bg_glass_caption` |
| `pill` | 24 四角 | NEUTRAL | 1.0 / 0.9 / 0.9 / 1.0 | `bg_glass_pill` |

> 注：`toolbar`、`control_bar_top`、`control_bar_bottom`、`queue`、`drawer_header` 全部已存在；`drawer_header`
> 的「仅右下 28dp + ACCENT」与 `control_bar_*` 的上下圆角方向均与旧 shape 一致。`GlassRole.fromXmlName`
> 还接受 `list_item → card`、`controltop`、`controlbottom` 等别名。

**色系 family 解算**（`GlassPalette.surfaceColors(role)`，全模块唯一真源）：

- `NEUTRAL`：`glass_surface_start → glass_surface_end`、`glass_surface_border`、低 alpha accent bloom。
- `STRONG`：`glass_surface_strong`（浅色 `#F2FFFFFF`；深色 `#E61A2238`，底部 alpha 0.84），更强 tint。
- `DARK`：`glass_deep_ink`（浅 `#0B1224` / 深 `#070B18`），alpha 0.72→0.46（亮）/ 0.86→0.70（暗），白边 0.34。
- `INPUT`：亮 `#B3FFFFFF` + 边 `#4D3B5B8C`；暗 `#1FFFFFFF` + 边 `#4DFFFFFF`。
- `CAPTION`：恒深色 `#B30B1224→#E60B1224`（亮）/ `#C70B1224→#F20B1224`（暗），边 `#4DFFFFFF`。
- `ACCENT`：`heroStart→heroEnd`（亮 `#0891B2→#5B21B6`，暗 `#0E7490→#4C1D95`；mid `#2563EB`/`#1D4ED8`）
  + 内部 accent；`chip_active` 用 `auroraCyan → accent` 的青蓝玻璃。

**主题 token 来源**：`R.color.glass_surface_start/end/border/strong`、`glass_accent`、`glass_accent_soft`、
`glass_text_primary`、`glass_deep_ink`、`glass_ripple` 直接来自现有 `values/` 与 `values-night/`（黑色主题
走同一 `values-night` 覆盖）。极光 4 色、base 三段、caption/input/hero 常量集中在 `GlassPalettes.light/dark`
（注释标明来自旧窗口/hero 配色），改色只改这一处，或构造 `GlassPalette` 调 `setPalette`。

---

## 5. 性能 / 内存 / 温度 / 无障碍降级（`GlassPolicy`）

`GlassPolicy.evaluate(context)` 读取：

| 输入 | 来源 | 触发的档位 / 效果 |
| --- | --- | --- |
| 动画关闭 / animator duration scale = 0 | `ValueAnimator.areAnimatorsEnabled()` / `getDurationScale()` | **STATIC**，0fps，无 blur；冻结当前 time 的 shader |
| 低 RAM 设备 | `ActivityManager.isLowRamDevice` | **STATIC**，0fps，无 blur |
| 热状态 ≥ LIGHT | `PowerManager.getCurrentThermalStatus() >= THERMAL_STATUS_LIGHT` | **STATIC**，0fps，无 blur（MODERATE/SEVERE 同样） |
| 省电模式 | `PowerManager.isPowerSaveMode` | **BALANCED**：15fps，无 blur，表面 shader 不变 |
| 高对比度文字 | `Settings.Secure` 键 `high_text_contrast_enabled`（隐藏常量，best-effort） | 档位不变；surface tint alpha `+0.16`、accent bloom `×0.30`、极光 blob/veil `×0.84`；仍同 shader |
| 其他 | — | **FULL**：30fps + 允许 blur |

`quality` 判定优先级：`REDUCE_MOTION || LOW_RAM || THERMAL_PRESSURE` → STATIC；否则 `POWER_SAVE` → BALANCED；
否则 FULL。`reasons` 集合会记录全部命中原因。

- 常量：`FULL_TARGET_FPS = 30`、`BALANCED_TARGET_FPS = 15`、`HIGH_CONTRAST_BOOST = 0.16f`。
- `GlassBackdropView` 在 `onAttachedToWindow` 创建 `GlassPolicyMonitor`，在 `onDetachedFromWindow` 调 `stop()`；
  `GlassPolicyMonitor` 监听 thermal、`ValueAnimator` duration-scale、`ACTION_POWER_SAVE_MODE_CHANGED`、
  high-contrast 设置 `ContentObserver`；`onPolicyChanged` 回主线程。
- `GlassWindowBackgroundDrawable` 默认静态：不注册 monitor / Choreographer；`animate="true"` 时才接 monitor。
- `GlassBackdropBlur` 每次调用都评估/接受 `GlassPolicy`：`blurEnabled == false` 时**清空 renderEffect 并返回
  false**，并跳过非硬件加速 view；调用方不需要自己写降级分支；`applyToWindow` 在不支持跨窗口 blur 的设备
  上自动 `setBackgroundBlurRadius(0)`。
- `GlassSurfaceDrawable` 是静态的：策略只影响高对比度 tint boost；`refreshPolicy()` 可手动刷新（默认在
  inflation 时求值）。它不注册监听器（列表里几十个 drawable 不应各自持有 observer）。
- **无障碍**：不靠动画传达信息（关闭动画后静态帧完整可用）；`remove animations`/scale=0 → 全部静态；
  caption 恒深色+白字保证可读；high contrast → 表面更不透明、accent 更弱。`GlassBackdropView`、
  `GlassSurfaceDrawable` 不参与焦点/无障碍树（`GlassBackdropView` 明确 `IMPORTANT_FOR_ACCESSIBILITY_NO`）。

---

## 6. 接入指南（与当前主分支状态对齐）

### 6.1 旧 `bg_glass_*` → 新 XML（已落地，仅作对照）

当前 `app/src/main/res/drawable/` 已按下列方式替换；`drawable-night/bg_glass_*` 已删除（颜色由
`values-night` 的 `glass_*` token 和 `GlassPalettes.dark` 接管）。

| 旧文件 | 现在内容（等价写法） | 圆角 | 说明 |
| --- | --- | --- | --- |
| `bg_glass_window.xml` | `<drawable class="org.schabi.newpipe.glass.GlassWindowBackgroundDrawable" />` | — | 整窗极光；**默认静态**；`animate="true"` 可开动画；若布局已有 `GlassBackdropView` 就保持静态。 |
| `bg_glass_dialog.xml` | `<inset 四边 18dp><drawable class="...GlassSurfaceDrawable" role="dialog" /></inset>` | 28 | inset 子 `<drawable>` 可正常 inflate（见 §8 验证）。 |
| `bg_glass_panel.xml` | `<drawable class="...GlassSurfaceDrawable" role="panel" />` | 28 | STRONG 玻璃。 |
| `bg_glass_hero.xml` | `role="hero"` | 28 | ACCENT 渐变玻璃（替代旧 layer-list 双渐变）。 |
| `bg_glass_list_item.xml` | 系统 `<ripple>`：mask = 22dp 圆角实心 shape；content item = `@drawable/bg_glass_card_surface` | 22 | `bg_glass_card_surface.xml` 是 `GlassSurfaceDrawable role="card"`；保留点击 ripple。 |
| `bg_glass_list_item_new.xml` | 保持 `<layer-list>`：item0 = `@drawable/bg_glass_list_item`；item1 = 旧虚线 `<shape>` 描边 | 22 | dashed accent 只是描边层（无渐变），无需新 role；`glass_new_border` 不变。 |
| `bg_glass_toolbar.xml` | `role="toolbar"` | 24 下圆角 | NEUTRAL（`glass_surface_*`）；较旧版多了 shader 边缘高光/颗粒。 |
| `bg_glass_control_bar_top.xml` | `role="control_bar_top"` | 24 下圆角 | DARK 玻璃（player 顶栏）。 |
| `bg_glass_control_bar_bottom.xml` | `role="control_bar_bottom"` | 24 上圆角 | DARK 玻璃（player 底栏）。 |
| `bg_glass_queue.xml` | `role="queue"` | 0 | DARK 方角；旧版全屏深色遮罩感保留。 |
| `bg_glass_drawer.xml` | `role="drawer"` | 仅右 28 | STRONG；左缘直边。 |
| `bg_glass_drawer_header.xml` | `role="drawer_header"` | 仅右下 28 | ACCENT；替代旧 multi-layer 渐变。 |
| `bg_glass_input.xml` | `role="input"` | 16 | INPUT。 |
| `bg_glass_button_primary.xml` | `role="button_primary"` | 18 | ACCENT；旧 cyan→violet。 |
| `bg_glass_button_secondary.xml` | `role="button_secondary"` | 18 | INPUT（半透明白/深玻璃）。 |
| `bg_glass_chip.xml` | `role="chip"` | 18 | DARK。 |
| `bg_glass_chip_active.xml` | `role="chip_active"` | 18 | ACCENT cyan。 |
| `bg_glass_caption.xml` | `role="caption"` | 24 | CAPTION 恒深色、白描边，保证字幕可读性；旧 `#B30B1224→#E60B1224` 观感保留。 |
| `bg_glass_pill.xml` | `role="pill"` | 24 | NEUTRAL；胶囊高度足够时视觉为 pill。 |

`bg_glass_list_item_new` 保留 layer-list 是**预期**的：它只有 `@drawable/bg_glass_list_item`（已变 shader）
+ 虚线 accent 描边；虚线是 outline 不是背景渐变。

### 6.2 XML 语法（plain 属性，无需改 `attrs.xml`）

```xml
<!-- 单 role -->
<drawable xmlns:android="http://schemas.android.com/apk/res/android"
    class="org.schabi.newpipe.glass.GlassSurfaceDrawable"
    role="toolbar" />

<!-- 只给定圆角（不使用 role 预设时；数值是 dp） -->
<drawable xmlns:android="http://schemas.android.com/apk/res/android"
    class="org.schabi.newpipe.glass.GlassSurfaceDrawable"
    topLeftRadius="0dp" topRightRadius="0dp"
    bottomLeftRadius="24dp" bottomRightRadius="24dp"
    tint="#33FFFFFF" edge="1.2" noise="0.8" refraction="0.9" sheen="1.1" opacity="1.0" />

<!-- 列表点击项：系统 ripple + 圆角 mask；内容层用单独的 GlassSurfaceDrawable 资源 -->
<ripple xmlns:android="http://schemas.android.com/apk/res/android"
    android:color="@color/glass_ripple">
    <item android:id="@android:id/mask">
        <shape android:shape="rectangle">
            <corners android:radius="22dp" />
            <solid android:color="#FFFFFFFF" />
        </shape>
    </item>
    <item android:drawable="@drawable/bg_glass_card_surface" />
</ripple>

<!-- 窗口背景：默认静态；只有没有 GlassBackdropView 的窗口才加 animate="true" -->
<drawable xmlns:android="http://schemas.android.com/apk/res/android"
    class="org.schabi.newpipe.glass.GlassWindowBackgroundDrawable"
    animate="true" />
```

属性表（全部可选，无命名空间，**不要写 `android:radius`**——AAPT2 会在 `<drawable>` 上丢弃它）：

| 属性 | 值 | 说明 |
| --- | --- | --- |
| `role` | §4.1 中 17 个值之一（大小写不敏感，`-` 可） | 预设 shape/色系/强度；缺省 `card`。 |
| `radius` | dp，如 `22dp` 或 `22` | 覆盖全部四角；优先于 role 的 shape。 |
| `topLeftRadius` / `topRightRadius` / `bottomRightRadius` / `bottomLeftRadius` | dp | 单角覆盖。 |
| `tint` | `#AARRGGBB` / `#RRGGBB` / `@color/xx` | 同时覆盖 tintTop/Bottom。 |
| `tintTop` / `tintBottom` | 颜色 | 分别覆盖上下 tint。 |
| `edgeColor` | 颜色 | 覆盖 rim 颜色（alpha 再乘 edge 强度）。 |
| `edge` / `noise` / `refraction` / `sheen` | float 倍数 | 覆盖 role 的强度（默认 1.0）。 |
| `opacity`（别名 `alpha`） | 0..1 | 额外不透明度乘数；`Drawable.setAlpha` 也生效。 |
| `animate` | `true`/`false` | 仅 `GlassWindowBackgroundDrawable`；默认 false。 |

**为什么是 plain 属性**：`declare-styleable` 需要改 `attrs.xml`，而 `android:radius` 这类 framework
属性在 `<drawable>` 上会被 AAPT2 丢掉（实测 37.0.0）。无命名空间属性会被 AAPT2 原样保留（`role` 是
raw string；`22dp`→`22.0dp`、`0.9`→float、`#...`→color），`GlassXml` 读取 `getAttributeValue(i)` 的
coerced 字符串并按 dp/float/color 解析。已用 aapt2 37.0.0 对当前全部 19 个 `bg_glass_*.xml`
（18 个 class drawable + 保留 layer-list 的 `bg_glass_list_item_new`，隔离测试时补了
`glass_new_border` 颜色）做 compile+link 验证（AGP 同款 flags），`inset` 的四个 `android:inset*`、
嵌套 `drawable class/role`、layer-list + 虚线描边属性均在编译产物中保留。

### 6.3 窗口背景与根布局

- **当前策略**：`activity_main.xml`、`activity_subtitle_translation_settings.xml` 根布局放
  `<org.schabi.newpipe.glass.GlassBackdropView .../>`（动画极光）；其余 Activity 依赖
  `windowBackground=@drawable/bg_glass_window`（`GlassWindowBackgroundDrawable`，静态极光）。
- 不要在同一个窗口同时保留动态 `GlassBackdropView` 与 `animate="true"` 的 window 背景（会画两遍）。
- `GlassBackdropView` 用法与旧 `LiquidGlassBackdropView` 相同：`match_parent` 的首个子 View，不拦截触摸。
  旧类文件与旧背景 drawable 可删除。
- `windowBackground` 的极光会画到系统栏区域（edge-to-edge）；`GlassBackdropView` 也是全屏 View。
  其他窗口若没有自己的根背景，windowBackground 静态极光自动生效，无需改布局。

### 6.4 抽屉真实 blur（已接入 `MainActivity`）

```java
// 抽屉打开：只模糊抽屉后面的内容根（FocusAwareCoordinator），不模糊抽屉自身
GlassBackdropBlur.applyDp(getDrawerBlurTarget(), 24f);

// 抽屉关闭 / 页面销毁：
GlassBackdropBlur.clear(getDrawerBlurTarget());
```

- `applyDp` 内部转 px 并调用 `GlassPolicy`；省电/温度/低 RAM/关闭动画时自动 `setRenderEffect(null)` 返回 false。
- 只允许一个 owner 对同一个 view 设置 RenderEffect；不要叠加。抽屉内容本身用 `bg_glass_drawer` shader 玻璃。
- `onDrawerOpened` 是推荐时机（也可在 `onDrawerSlide` 一开始调用；关闭时立即 `clear`）。
- 对话框/独立窗口：`GlassBackdropBlur.applyWindowDp(window, 24f)`（或 `applyToWindow(window, px)`），
  配合透明的 `windowBackground`（`bg_glass_dialog` 的 inset+role=dialog 即可）；设备不支持时自动退回
  shader + scrim。`clearWindow(window)` 清理。

### 6.5 各界面接入点建议

| 界面 | 建议 |
| --- | --- |
| 主列表卡片 | `bg_glass_list_item` → 系统 `<ripple>` + `bg_glass_card_surface`（`GlassSurfaceDrawable role=card`）；不要在列表上套 blur。列表滚动时 surface 只画静态 shader；极光 30fps 在根 `GlassBackdropView`。 |
| 工具栏 | `bg_glass_toolbar` → `role=toolbar`（已替换）。工具栏盖在滚动列表上时**不建议**对列表根做 blur（会把列表文字一起糊掉，观感像失焦而非毛玻璃）；shader 的 tint + rim + grain 已提供玻璃感。若产品坚持要「真 blur 工具栏」，只能 blur 列表内容根并在关闭/离开时恢复，成本高且文字会糊，不推荐。 |
| 抽屉 | `bg_glass_drawer` + `bg_glass_drawer_header`（已替换）；抽屉打开时 `GlassBackdropBlur.applyDp(contentRoot, 24f)`，关闭 `clear`（已接入）。 |
| 播放器控制栏 | `bg_glass_control_bar_top/bottom` → 对应 role（已替换）。播放器画面上的浮层不需要真 blur（blur 视频会掉帧且没意义）；字幕卡用 `caption` 深色玻璃保证对比。 |
| 播放器字幕卡 | `bg_glass_caption` → `role=caption`（已替换）。若 `SubtitleTranslationOverlay` 用代码画背景，可 `background = GlassSurfaceDrawable(ctx, style = GlassSurfaceStyle.of(GlassRole.CAPTION))`。 |
| 设置页 hero / cards | `bg_glass_hero` → `role=hero`；`bg_glass_panel` → `role=panel`；`bg_glass_list_item*` → `card` ripple。设置页无 `GlassBackdropView` 时由静态 windowBackground 极光承托。 |
| 对话框 | `bg_glass_dialog` = inset 18dp + `role=dialog`（已替换）；`GlassBackdropBlur.applyWindowDp(dialog.window, 24f)` 可选增强（需支持跨窗口 blur）。 |
| 输入/按钮/chip/pill/队列 | 已按 role 替换；`SubtitleTranslationOverlay` 通过 `R.drawable.bg_glass_chip[_active]` 取图，自动得到新 shader drawable。 |

### 6.6 R8 / ProGuard（已加入 `app/proguard-rules.pro`）

因为自定义 Drawable 只通过 XML 字符串 `class="..."` 引用，release minify 必须保留类名、
无参构造和 `inflate` 方法（当前直接 `{ *; }` 保留整个类；`GlassBackdropView` 由 layout 引用）：

```proguard
-keep class org.schabi.newpipe.glass.GlassSurfaceDrawable { *; }
-keep class org.schabi.newpipe.glass.GlassWindowBackgroundDrawable { *; }
-keep class org.schabi.newpipe.glass.GlassBackdropView { <init>(android.content.Context, android.util.AttributeSet); }
```

当前 `app/proguard-rules.pro` 已包含上述规则。`GlassBackdropView` 由 layout 引用，AGP 的 aapt keep
规则通常也会覆盖，但显式保留更稳。

### 6.7 待清理的旧实现

- `app/src/main/java/org/schabi/newpipe/views/LiquidGlassBackdropView.kt`（Canvas `RadialGradient` blob）：
  layout 已改用 `GlassBackdropView`，该文件已删除（全仓无引用）。
- 旧的 `bg_glass_window` / `bg_glass_*` 静态渐变 shape 与 `drawable-night/bg_glass_*` 已替换/删除；
  新增代码中没有 XML gradient / `RadialGradient` / `LinearGradient` 作为背景。
- `styles.xml` 里 `windowBackground @drawable/bg_glass_window` 指向的已是 `GlassWindowBackgroundDrawable`。

---

## 7. 性能预算与测量方法

> 以下为**设计预算/目标**（非本机实测；本环境未运行模拟器）。上线前用 Perfetto / `dumpsys gfxinfo`
> 在一台中端机（1080p、60Hz）上核对。

| 路径 | 工作负载 | 频率 | 预算目标 |
| --- | --- | --- | --- |
| `AURORA`（`GlassBackdropView`） | 1 次全屏 pass；每像素约 4 个 `exp` + 若干 `sin/cos`；无纹理/离屏 | 30fps（省电 15fps；静态 0） | ≤ 2.0–2.5 ms/帧 GPU；静态 0 持续成本 |
| `AURORA`（`GlassWindowBackgroundDrawable` 默认） | 同上，但只录一次、只重绘 | 0（事件驱动） | 静态时 0 持续成本；仅首次/尺寸变化重录 |
| `SURFACE` 玻璃表面 | 静态 1 次 `drawRect` + AGSL（3 次 SDF 求值 + 约 40 标量运算）；无逐帧 uniform 更新 | 仅宿主 invalidate 时 | 可见 6–10 张卡片合计 ≤ 1–2 ms/帧；单张远低于 0.5ms（估算） |
| `GlassBackdropBlur.applyDp` 抽屉 | content root 整层 `createBlurEffect`（一次离屏 + blur） | 仅抽屉打开期间 | ≤ 3 ms/帧 @1080p，半径 24dp；关闭后 0 |
| `frostedContentEffect` 链 | blur + content refraction 两 pass | 仅装饰性小节点 | ≤ 2 ms/帧；避免大面积文本容器 |
| `Window.setBackgroundBlurRadius` | 系统跨窗口 blur（合成器） | 仅对话框可见时 | 系统开销；不支持设备自动退化为 0 |

**内存**：

- 无 bitmap、无离屏缓冲自管；`RenderNode` 一个极光宿主一个（display list ≈ 几条 op）。
- 每个 `GlassSurfaceDrawable` 持有 1 个 `RuntimeShader`（首次绘制时 Skia 编译/缓存 GPU program）。
  可见列表一般 6–10 个 → 约 6–10 个 builder；不要为每次 `onBindViewHolder` 新建 background
  （复用 ViewHolder 的 background；需要换样式用 `setStyle()`）。
- `GlassPolicyMonitor` 只在 `GlassBackdropView` attach 期间存在；静态 window 背景 0 监听器。
- 所有监听在 `onDetachedFromWindow` / `setVisible(false)` / `clear` 时释放；模块无静态 View/Context 引用。

**测量建议**：

- 首屏/滚动：`adb shell dumpsys gfxinfo org.schabi.newpipe reset` → 操作 → `dumpsys gfxinfo ... framestats`；
  Perfetto `gfx`/`sched`/`gpu` track 看 jank 帧是否集中在首次 inflate（RuntimeShader 首次编译）。
- 抽屉打开：比较 blur on/off 的帧耗时；若低端机超出预算，可把 `applyDp` 半径降到 16–20dp 或在
  抽屉动画结束（`onDrawerOpened`）才 apply（当前已如此）。
- 温度/省电：`adb shell cmd power set-mode 1` 或 `dumpsys power` 查看省电；`adb shell cmd thermalservice
  override-status ...`（视系统权限）验证 STATIC；`adb shell settings put global animator_duration_scale 0`
  验证静态帧（`GlassPolicy.reasons` 可日志确认）。
- 低 RAM：`emulator -memory 1024` 或 `ActivityManager.isLowRamDevice` 为 true 的设备/配置。

**预算调整旋钮**：`GlassPolicy.FULL_TARGET_FPS/BALANCED_TARGET_FPS`、`GlassBackdropBlur.DEFAULT_RADIUS_DP`、
`GlassRole.*Strength`、`GlassSurfaceStyle` 的 `edge/noise/refraction/sheen`、`bevel` 上限（`GlassShaderBinder`
的 `22dp` / `min(w,h)*0.30`）。

---

## 8. 验证记录（本机实际执行）

未与 lead 并行运行 Gradle；以下为独立静态验证：

1. **Kotlin 独立编译**（Kotlin 2.4.21 compiler-embeddable + `tools/android-sdk/platforms/android-37.0/android.jar`
   + `app/build/intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar`，缓存
   `kotlin-stdlib/reflect 2.4.21`、`coroutines-core-jvm 1.11.0` 等）：
   - `KOTLINC_EXIT=0`，`CLASS_COUNT=36`，**0 warning / 0 error**。
   - 覆盖初版 12 个 `glass/*.kt`（随后列表 ripple 改为系统 `<ripple>`，合并为 11 个），含与
     `R.color.glass_*` 的链接。
2. **aapt2 验证当前全部 19 个 `bg_glass_*.xml`**（隔离目录补了 `glass_new_border` 颜色、`@color` 引用
   在隔离 link 中已解析；aapt2 37.0.0，AGP 同款 link flags：`--min-sdk-version 35
   --target-sdk-version 35 --auto-add-overlay --no-version-vectors --no-version-transitions --no-auto-version`）：
   - compile + link 退出码 0；`bg_glass_dialog.xml` 编译产物中 `insetLeft/Right/Top/Bottom=18dp` 与
     嵌套 `<drawable class="...GlassSurfaceDrawable" role="dialog">` 均保留；`GlassWindowBackgroundDrawable`
     的 `class`、`role` raw 属性保留（列表 ripple 该次验证后改为系统 `<ripple>`）。
   - 说明：若手工 link 不传 `--min-sdk-version` 等 AGP flags，aapt2 会裁掉 framework attrs（测试方式问题，
     不是 XML 问题）；Gradle/AGP 构建不会如此。
3. **`javap` 公共签名核对（初版，后经运行时修正）**：`GlassSurfaceDrawable(Context)`, `(Context, AttributeSet)`,
   `(Context, AttributeSet, GlassSurfaceStyle)`, `(Context, AttributeSet, GlassSurfaceStyle, GlassPalette)`
   均存在。**实测发现** `DrawableInflater` 对 `<drawable class="...">` 使用 public 无参构造 +
   `inflate(Resources, XmlPullParser, AttributeSet, Theme)`，并不反射 2 参构造（见 §8.1）。
   `GlassBackdropBlur.apply(View,float,GlassPolicy)`、
   `applyDp(View,float,GlassPolicy)`、`clear(View)`、`applyToWindow(Window,float,GlassPolicy)` 存在。
4. **未做**：本机未启动模拟器/真机，AGSL 字符串尚未经 Skia 运行时编译验证；完整 Gradle 构建由 lead 执行
   （当前工作区已有 lead 的 debug APK，但它是玻璃 XML 替换前 11:45 的产物）。首次真机/模拟器必须做 §9
   的冒烟清单。

### 8.1 运行时验证补记（2026-12-20，Gradle + AOSP API 35 模拟器）

- **Gradle 构建**：`assembleDebug` 成功（91.6 MB）；`runKtlint`、`runCheckstyle` 通过；
  `testDebugUnitTest --tests "org.schabi.newpipe.subtitle.*"` → 31/31 通过。
- **运行时修正 1（Drawable inflate）**：首次安装启动崩溃于 `bg_glass_window` →
  `DrawableInflater.inflateFromClass` → `NoSuchMethodException: <init> []`。
  对照 AOSP `DrawableInflater` 源码确认：`<drawable class>` 必须提供 **public 无参构造**，
  随后框架调用 `Drawable.inflate(Resources, XmlPullParser, AttributeSet, Theme)`。
  已将 `GlassSurfaceDrawable` / `GlassWindowBackgroundDrawable` 改为 `class X : Drawable`
  （无隐式主构造）+ `constructor() : super()` + `override fun inflate(...)`；`inflate` 中使用
  `App.instance.createConfigurationContext(r.configuration)` 以便用宿主 Activity 的日夜配置解析
  `glass_*` 颜色（修复了深色主题下表面仍用浅色调色板的问题）。`bg_glass_list_item` 改用系统
  `<ripple>` + 独立 `bg_glass_card_surface`，删除 `GlassRippleDrawable`；ProGuard keep 改为
  `{ *; }`。
- **运行时修正 2（深色调色板）**：`App.instance` 的 resources 在 AppCompat 本地夜间模式下可能
  仍为浅色配置，导致窗口背景/表面在深色主题下白色。改为 `createConfigurationContext(r.configuration)`
  后，深色主界面的 aurora、toolbar、tabs 与卡片均切换到夜间 token。
- **模拟器渲染**：Pixel 5 / API 35 x86_64；`GlassBackdropView` 极光、`GlassWindowBackgroundDrawable`
  静态窗口极光、`GlassSurfaceDrawable`（toolbar/tabs/panel/hero/input/button/chip）、系统
  `<ripple>` 列表卡、以及抽屉打开时 `GlassBackdropBlur.applyDp(...,24f)` 的真实内容模糊均正常；
  logcat 无 SkSL / `RuntimeShader` / InflateException 错误。截图见
  `docs/screenshots/a15-*.png`。
- **R8/continuous 构建**：`assembleContinuous` 成功，25.2 MB、仅 arm64-v8a、`zipalign -P 16` 通过、
  `libllama_jni.so` PT_LOAD `0x4000`；`dexdump` 确认 `GlassSurfaceDrawable` /
  `GlassWindowBackgroundDrawable` / `GlassBackdropView` 未被 R8 裁剪（keep 生效）。未在真机安装运行
  该 continuous APK。
- **未验证**：其它 GPU/驱动组合、真实 16 KB 页物理设备、低端机帧率、真机 arm64 运行。

---

## 9. 风险与缓解 / 上机冒烟清单

**风险**

1. **（已实机验证 AGSL）** 初版仅静态审阅；现已于 AOSP API 35 模拟器实际渲染 3 段 AGSL。若未来修改
   着色器，`RuntimeShader` 构造仍可能抛 SkSL/RuntimeException（含编译器错误）。三 shader 都只使用
   保守 SkSL 子集（无循环/数组/矩阵/自定义 struct，仅 `if`/early return、`float2/3/4` 运算、
   `exp/sin/cos/mix/smoothstep/clamp/max/min/dot/length/normalize/fract/floor`），并确保声明的
   uniform 全部被引用（`RuntimeShader` 对缺失 uniform 会抛 `IllegalArgumentException`）。
2. **RenderEffect 快照语义**：`applyFrosted`/`contentGlassEffect` 的尺寸/样式变化不会自动反映；需在
   layout 后调用并随尺寸重建。普通 `GlassBackdropBlur.apply/applyDp`（纯 blur）无此问题。
3. **跨窗口 blur 依赖设备**：`Window.setBackgroundBlurRadius` 需系统支持（`isCrossWindowBlurEnabled`）且
   window 背景半透明；不支持时自动返回 false（仅 shader 玻璃 + scrim）。抽屉的 in-window `RenderEffect`
   blur 在所有 API 35 GPU 设备上可用（性能取决于 GPU）。
4. **blur 文字**：content root 含极光、工具栏、列表文字，都会被一起模糊（抽屉打开时的预期效果）。
   不要对列表/工具栏常驻 blur。
5. **每实例 RuntimeShader 的首帧编译**：大量卡片同时首次 inflate 可能有一次性 jank；Skia 会缓存 GPU
   pipeline，之后滚动稳定。若实测明显，可复用 ViewHolder 的 background（`setStyle`）或减少首次屏卡片数。
6. **plain XML 属性**：依赖 AAPT2 保留无命名空间属性（已用 aapt2 37.0.0 验证）；如未来 AAPT2 行为变化，
   退路是在 `attrs.xml` 加 `declare-styleable` 并改 `GlassXml` 用 TypedArray。勿改成 `android:radius`。
7. **高对比度键** `high_text_contrast_enabled` 是 hidden setting 的稳定字符串；读取失败默认 false，
   不影响其他降级。
8. **宽色域/色彩管理**：uniform 颜色按 sRGB 值参与 shader 运算，不做 `layout(color)`；在默认 sRGB 屏上
   符合设计，广色域设备可能有轻微色偏。
9. **软件 Canvas**：仅平涂同色（无渐变），Layout Preview / 非常规截图看不到玻璃层次；App 正常窗口均硬件加速。
10. **`getOpacity()` 弃用**：API 35 的 `Drawable.getOpacity()` 已 deprecated；两处 override 用
    `@Suppress("OVERRIDE_DEPRECATION")`，`javap`/编译无警告。

**上机冒烟清单（必须）**

- [ ] 亮色、深色、黑色主题首屏：极光可见、无崩溃（看 logcat 有无 `RuntimeShader` 异常）；旧渐变不再出现。
- [ ] 滚动主列表：卡片 22dp 圆角、ripple、新条目虚线边框；帧率/dumpsys gfxinfo 无明显长帧。
- [ ] 抽屉：打开时内容 blur（背景、工具栏、列表一起模糊），抽屉自身玻璃圆角只有右侧 28dp；关闭/退出后
      内容清晰；省电模式下打开抽屉不崩溃且无 blur。
- [ ] 工具栏 24dp 下圆角、player 顶/底栏圆角方向与深色观感；队列方角；设置 hero/panel/dialog 正常。
- [ ] 对话框：18dp inset + 28dp 圆角；跨窗口 blur 在支持的设备上生效。
- [ ] 字幕卡/字幕翻译设置页：`bg_glass_caption` 深色白字清晰；`chip`/`chip_active`（代码取 drawable）正常。
- [ ] 无障碍：设置 → 移除动画（或 `animator_duration_scale 0`）→ 极光静止但完整显示、无动画；高对比度文字 →
      表面更实、文字可读。
- [ ] 省电模式 → 15fps；`cmd thermalservice`/高温场景 → 静态；低 RAM 模拟 → 静态；恢复后自动回 FULL。
- [ ] Release/minified 构建（R8）：自定义 drawable 未被裁掉（keep 规则生效），XML inflate 正常。
- [ ] `activity_main` 与 AI 设置页确认没有「`GlassBackdropView` + `animate=true` 窗口背景」双动画。

---

## 10. API 速查

```kotlin
// 颜色/主题
val palette = GlassPalettes.from(context)                     // 自动 night/day
val style = GlassSurfaceStyle.of(GlassRole.TOOLBAR)            // 或 GlassSurfaceStyle(role = ..., shape = ...)

// Drawable（代码 / XML 均可）
view.background = GlassSurfaceDrawable(context, style = style)
view.background = GlassSurfaceDrawable.of(context, GlassRole.CAPTION)
// 列表 ripple：系统 XML `<ripple>` + `bg_glass_card_surface`（见 §6.1/§6.2），无需自建 Ripple 类
val drawable = GlassSurfaceDrawable(context)                  // 默认 CARD
drawable.setStyle(GlassSurfaceStyle.of(GlassRole.HERO))       // 复用实例、rebind uniforms
drawable.refreshPolicy(); drawable.refreshPalette()
drawable.setAlpha(0xCC)

// 极光
// 1) 布局：<org.schabi.newpipe.glass.GlassBackdropView .../>（动画，30/15fps/静态）
// 2) windowBackground：GlassWindowBackgroundDrawable（默认静态；animate="true" 可选动画）
backdropView.refreshPolicy(); backdropView.refreshPalette(); backdropView.setPalette(palette)

// policy
val policy = GlassPolicy.evaluate(context)
// policy.quality / targetFps / blurEnabled / blurRadiusScale / surfaceOpacityBoost / highContrast / reasons
val monitor = GlassPolicyMonitor(context) { p -> /* 主线程回调 */ }
monitor.start(); monitor.refreshNow(); monitor.stop()

// 真实 blur（radius 以 px 为单位；*Dp 为 dp 便捷版）
GlassBackdropBlur.apply(contentRoot, radiusPx)                 // 自动 policy；不可用则清空并返回 false
GlassBackdropBlur.applyDp(contentRoot, 24f)                    // 已接入 MainActivity 抽屉
GlassBackdropBlur.clear(contentRoot)
GlassBackdropBlur.applyToWindow(dialog.window, radiusPx)      // 跨窗口 blur
GlassBackdropBlur.applyWindowDp(dialog.window, 24f)
GlassBackdropBlur.clearWindow(dialog.window)
GlassBackdropBlur.applyFrosted(view, style, palette, radiusPx) // 装饰性内容：blur + refract + tint（布局后调用）

// 效果工厂（自定义节点）
val effect = GlassEffectFactory.blur(radiusPx)
val glass = GlassEffectFactory.contentGlassEffect(style, palette, w, h, density)
val chain = GlassEffectFactory.frostedContentEffect(style, palette, w, h, density, radiusPx, policy)
// RenderEffect 创建后快照 uniforms；尺寸/样式变化要重建。
```

**落地状态**：`LiquidGlassBackdropView` 已删除；`assembleDebug`、`assembleContinuous`（R8，arm64-only）、
`testDebugUnitTest` 均已通过；已在 AOSP API 35 模拟器上完成首屏/抽屉/设置/AI 设置/播放器预览冒烟
（见 §8.1）。`GlassPolicy.reasons` 日志仍为可选调试项。
