**⬇️ 下载 APK：[NiuNineGlass-2.22.4.apk](https://github.com/Looking08/NiuNine-Glass/releases/download/v2.22.4/NiuNineGlass-2.22.4.apk)（[全部发行版](https://github.com/Looking08/NiuNine-Glass/releases)）**

# NiuNine Glass

> 把小牛电动（`com.niu.cloud`）的界面还原成九号出行（`cn.ninebot.ninebot`）的视觉语言，
> 并把底部导航栏（Dock）换成一颗会呼吸、能拖动的**液态玻璃胶囊**。
> 一个运行在 **Root + LSPosed** 环境下的模块。

| 项目 | 当前状态 |
|---|---|
| 模块版本 | **v2.22.4**（versionCode 41） |
| 实测宿主 | 小牛电动 **5.22.2**（`com.niu.cloud`，网易易盾加固）· PJZ110 · Android 16（API 36） |
| 支持系统 | **Android 14+**（实测 Android 16 / API 36；使用 AGSL 液态玻璃，失败自动回退） |
| 框架 | LSPosed（Modern API 102 / 经典 Xposed API 82 均可） |
| 注入方式 | LSPosed 模块，仅在宿主进程内改视图与主题；另带一个只用于防强杀的守卫库 `libniuguard.so`（arm64，不碰宿主业务逻辑） |

---

## 预览

![NiuNine Glass 实机效果 · 车况页](docs/images/preview.jpg)

> 实机截图：上半屏是**主题层**（九号视觉：页面底色、16dp 圆角卡片、标题栏、自绘按钮、MiSans 字体、九号文案），底部是**液态玻璃 Dock**（玻璃胶囊 + 灰色实心选中子胶囊 + 页签）。

**目前主题、Dock、流体云三块的优化都还不太好，欢迎大家来 PR：**

- **主题层**：页面规则靠真机实测逐页补，暗色模式覆盖不全，自绘控件、字体与配色细节还没完全对齐。
- **Dock**：玻璃参数、弹簧手感、低端机帧率、不同分辨率适配、滚动采样策略都还有优化空间。
- **流体云**：通知时机、保活、不同系统/机型上的表现还不稳定，仍在继续打磨。

![Dock 静止与按住状态](docs/images/dock-states.png)

> 左：静止状态（选中「车况」子胶囊）｜右：按住子胶囊，冒出半圆矩形放大透镜

按住并拖动**子胶囊**可以左右切换页签；按住时它会放大成一颗半圆矩形的玻璃透镜（放大镜 + 折射 + 色散彩边）。
松手后弹簧吸附到最近的页签。

---

## 功能一览（v2.22.4）

### 1. 主题层：九号出行视觉

- **页面底色 / 卡片**：浅灰页面底统一为九号色板，卡片圆角从 10dp 抬到 16dp 并刷白。
- **自绘控件**：按渲染特征识别并重绘——圆形图标按钮、文字入口胶囊、分段控件、开关、按钮；不按类名硬猜，布局一个像素不动（`UiKit`）。
- **标题栏**：通用标题栏刷白 + 细分隔线；列表内嵌分隔线内缩。
- **字体**：把九号 APK 里的 **MiSans Latin**（Regular / Medium / Bold）打包进模块，仅替换拉丁/数字为主且非私用区的文本，避免图标字体变豆腐块。
- **九号文案**：四个页签改称「设备 / 圈子 / 发现 / 我的」。
- **车况页重排**：车模、大数字（续航/电量）、功能卡按九号视觉重排（`RideCards` / `NineHeadBlock`）。
- **深色模式**：跟随系统明暗切换；配色集中在 `NineTokens` / `Skin`。

### 2. 液态玻璃 Dock

层级自上而下：

```
DockTouchOverlay   透明触摸层（只做手势 / 点击转发，不画像素）
DockLensView       按住时冒出的放大透镜（半圆矩形、折射、色散彩边）
BottomBarLayout    宿主四个页签（透明底，图标/文字，点击事件原样透传）
DockDropletView    选中子胶囊：灰色实心、完整半圆矩形、跟手/吸附
DockGlassView      外层悬浮玻璃胶囊（真背景采样 + AGSL 折射/色散/内高光）
（页面内容）        从玻璃后面透出
```

- **悬浮胶囊**：默认宽 320dp、离底 16dp（`Config.dockWidthDp / dockRaiseDp` 可调）。
- **玻璃材质**：`RuntimeShader`（AGSL）实时采样页面内容并做折射、7 采样色散、内缘高光与柔和投影；整块玻璃是**半圆矩形**（两端完整半圆，中间平行）。
- **自动降级**：在支持范围（Android 14+）内走 `LIQUID`（AGSL）；着色器编译失败时自动回退 `BLUR`（金字塔模糊位图）或 `FROST`（半透明磨砂），不会崩。
- **两档采样**：滚动时低分辨率采样（约 0.16×）保证跟手，停稳后自动重抓高清（约 0.45×），静止时清晰无马赛克。
- **子胶囊**：完整半圆矩形、弹簧动画；可按住左右拖动换页签，松手欠阻尼过冲 + 速度保留。
- **透镜**：按住子胶囊时整体等比放大 1.5×，同样是半圆矩形（取代之前的圆形"玻璃球"）。
- **重内容页面**（如牛市页的 X5 WebView）：滚动时改为按滚动偏移平移缓存的模糊位图，不整页重抓，避免掉帧；停稳后补抓高清。
- **点击透传**：页签点击、涟漪、埋点全部走宿主原生路径，模块不抢事件。

### 3. 流体云（可选，默认关）

老用户提到的"我们写的流体云"，现在拆成两条互相独立、**可同时开启**的通道：

- **模块流体云**（`fluidCloud`）：模块读取车况状态、自己发通知——ColorOS 上以流体云胶囊展示，**小米（HyperOS / MIUI）等其它系统也可以用这条通道**。含看门狗闹钟、新鲜度上限、去重，避免旧状态无限续命。
- **官方流体云**（`officialBoost`）：**仅适用于 OPPO / ColorOS 系统**。在宿主进程内直调 OPPO 车联 SDK 初始化入口，让**官方**充电胶囊出现；充电期间 15 分钟闹钟保底唤醒。设置页有「**手动唤醒官方卡片**」按钮，无需等充电。
- 两者在设置页里是三级菜单：`流体云 → 模块流体云 / 官方流体云`，各进各的详情页。

> 📌 **系统怎么选**：「官方流体云」是给 **OPPO（ColorOS）** 系统用的；**小米（HyperOS / MIUI）等其它系统请用「模块流体云」**。
> 流体云发通知需要模块 App 的通知权限。

### 4. 稳定性与易盾加固适配

加固环境下的思路是「**不找检测器，只掐后果**」：不做针对易盾的逆向、不改 dex，只拦截「检测通过后进程准备退出」的几条路径。

- **Java 层**：拦截 `Process.killProcess` / `Runtime.exit` / `System.exit` 等退出调用并记录调用栈。
- **native 层**（`libniuguard.so`，仅 arm64-v8a，从模块 APK 解到宿主 `code_cache` 后加载）：
  - xhook 替换 libc `exit` / `_exit` / `abort` 的 PLT 入口；
  - seccomp（TSYNC 全线程）拒绝 `exit_group` / `exit` syscall 兜底；
  - SIGILL 处理器越过 bionic `_exit` 的 `udf` 指令（最多 64 次，超过就交回系统正常退出防跑飞）；
  - 仅拦截退出路径，**不 hook 易盾自身与宿主业务**。
- **异常启动看门狗**：连续两次启动活不过 25 秒自动进安全模式；安全模式下存活 25 秒后计数清零自动恢复。
- 每层都有独立开关与静默降级，任何一层失败都不会让宿主 App 不可用。
- 崩溃看门狗 + 模块自身 `UncaughtExceptionHandler`。

---

## 使用条件（请先读）

| 条件 | 说明 |
|---|---|
| **Root** | Magisk / KernelSU / APatch 均可（需能安装 Zygisk 模块） |
| **LSPosed** | Zygisk 版 LSPosed（支持 Modern API 102 或经典 API 82 均可）；需要开启 Zygisk |
| **宿主 App** | 小牛电动 `com.niu.cloud`，实测版本 **5.22.2**（5.19+ 大致可用，不同版本类名/结构变化可能导致部分规则失效） |
| **Android 版本** | 模块目前支持 **Android 14+**（实测 Android 16 / API 36） |
| **CPU 架构** | arm64-v8a（native 守卫库只打 arm64；其它架构上守卫能力不可用，主题层仍然生效） |
| **流体云系统** | 「官方流体云」仅 OPPO / ColorOS 系统可用；小米等其它系统请使用「模块流体云」 |
| **作用域** | **只勾选「小牛电动」（`com.niu.cloud`）**，不要勾系统框架 |
| **隐藏 Root（可选）** | 建议配 Shamiko 或 DenyList 隐藏 root/框架痕迹，减少加固检测带来的闪退概率 |
| **通知权限（可选）** | 仅在启用流体云时需要；模块设置页有授权入口与电池优化白名单入口 |

> ⚠️ 模块不涉及任何付费/会员/车辆控制能力，只改变界面呈现与页面存活。请仅用于自己的设备。

---

## 安装与使用

1. 安装 `release/NiuNineGlass-2.22.4.apk`（或自行构建，见文末「构建」）。
2. 打开 **LSPosed 管理器 → 模块 → 启用 NiuNine Glass**。
3. 在模块的「作用域」里只勾选 **小牛电动（`com.niu.cloud`）**。
4. （建议）配置 Shamiko / DenyList 隐藏 root 痕迹。
5. 强制停止小牛电动，重新打开。
6. 首次启动右上角会飘一个几秒的「**已注入**」小角标（仅用于确认注入成功，1.8 秒后自动消失，可在设置里关闭）。

### 模块设置

模块 App 首页只有两张卡片，点进去是完整设置：

- **主题优化**：总开关 `enableTheme`、圆角抬升、悬浮玻璃（Dock）、玻璃强度 0–100 滑杆、MiSans 字体、九号文案。
- **流体云**：二级页 → **模块流体云**（开关/状态/通知权限/电池优化/测试）与 **官方流体云**（开关/**手动唤醒官方卡片**）。

> 主题类改动需要**重开小牛电动**后生效；流体云开关同理（数据源在宿主进程）。

---

## 区域标注与代码地图

| 区域 | 主要代码 | 作用 |
|---|---|---|
| 主题层 | `Theming.kt`、`UiKit.kt`、`NineFont.kt`、`Skin.kt`、`NineTokens.kt`、`ResProxy.kt` | 遍历视图树、改颜色/圆角/文案/字体、重排车况页 |
| Dock 玻璃 | `DockGlassView.kt`、`GlassShader.kt` | 背景采样、AGSL 着色器、降级档位、投影 |
| Dock 形状 | `NineTokens.kt`（`DOCK_PILL_SHAPE` / `DROPLET_PILL_SHAPE` / `LENS_W_RATIO`） | 半圆矩形/圆角矩形切换、尺寸比例 |
| 子胶囊 | `DockDropletView.kt`、`DropletDragController.kt` | 灰色实心子胶囊、拖动、弹簧、吸附 |
| 透镜 | `DockLensView.kt` | 按住放大镜、条带缓存、按住折射/色散渲染 |
| Dock 布局与交互 | `DockController.kt`、`DockTouchOverlay.kt` | 挂载层级、几何尺寸、点击转发 |
| 流体云 | `fc/`（`FcEngine`、`FcWatchdog`、`OcsBoost` 等） | 两条流体云通道 |
| 稳定性 | `Bootstrap.kt`、`GuardEntry.kt`、`NativeGuard.kt`、`Kit.kt` | 启动流程、验证拦截、看门狗、日志 |
| 设置界面 | `ui/`（`SettingsActivity`、`ThemeActivity`、`FluidActivity`、`FluidModuleActivity`、`FluidOfficialActivity`） | 模块 App 全部页面 |

**Dock 形状相关常量**集中在 `NineTokens.kt`，改形状不用动绘制代码：

```kotlin
const val DOCK_PILL_SHAPE = true       // true = 玻璃胶囊两端完整半圆
const val DROPLET_PILL_SHAPE = true    // true = 子胶囊/透镜两端完整半圆
const val LENS_W_RATIO = 1.5f          // 透镜相对选中胶囊的等比放大倍数
const val DOCK_SEL_RATIO = 1.45f       // 选中胶囊宽高比
```

---

## 排查与自救

**看不到变化时按顺序查：**

1. 打开小牛后右上角有没有飘出「已注入」角标？没有 → 模块没进目标进程（查作用域 / LSPosed 日志）。
2. LSPosed 管理器 → 日志 → 搜 `NiuNine`，看 `[boot]`、`[theme]` 行。
3. 拉宿主日志（含 ViewTree 与命中统计）：
   ```bash
   adb pull /storage/emulated/0/Android/data/com.niu.cloud/files/NiuNine/niunine.log
   ```
   日志文件有 16 行缓冲，最近几行可能还在内存里；用 `adb shell su -c 'logcat -s NiuNine'` 可实时看。

**出问题时不用重装，放/删两个开关文件即可（目录：`/storage/emulated/0/Android/data/com.niu.cloud/files/NiuNine/`）：**

| 文件 | 效果 |
|---|---|
| `safe_mode` | 只保留防护层，界面恢复原样 |
| `disable_all` | 主题层整体跳过 |
| 删除对应文件 | 恢复正常 |

**自动安全模式**：连续两次启动都没活过 25 秒会自动进入安全模式；日志里会打印恢复方法（删掉 `safe_mode` 与 `boot_crashes` 后重启 App）。

---

## 已知限制（诚实清单）

1. **版本绑定**：实测基于小牛电动 5.22.2；宿主改版/加固更新可能导致部分规则失效（主题类失效概率高于 Dock）。
2. **加固对抗具有对抗性**：不能保证所有系统/所有版本 100% 不闪退；提供安全模式与禁用开关兜底。
3. **九号是 5 个页签，小牛是 4 个**：没有强行加第五个 tab（要动 FragmentManager 与索引，风险过高），只对齐视觉规格。
4. **图标没换成九号图标**：九号用 Lottie、小牛是 mipmap，结构不兼容；仅做了配色/形状对齐。
5. **官方流体云**仅适用于 OPPO / ColorOS 系统；小米（HyperOS / MIUI）等其它系统请使用**模块流体云**。
6. **深色模式** 部分子页面配色仍在逐页补齐。
7. 玻璃在 **SurfaceView/地图区域** 上方采样会拿不到内容（软件画布限制），会退化为半透明磨砂。

---

## 构建

依赖都在仓库里（`app/libs/` 两个 `compileOnly` jar + `MiSans` 字体资源），无需额外下载 Xposed API。

1. 环境：JDK 17、Android SDK（`compileSdk 36` / `buildToolsVersion 34.0.0`）、Gradle 8.x（AGP 8.7.3 / Kotlin 2.0.21）。
2. 用 Android Studio 打开工程直接 Build，或命令行：
   ```bash
   gradle :app:assembleRelease
   ```
3. 产出：`app/build/outputs/apk/release/app-release.apk`（未配置签名时为未签名 APK）。

需要签名时用环境变量提供（**不要把 keystore 和口令提交进仓库**）：

```bash
export NIU_KEYSTORE=/abs/path/to/your.jks
export NIU_STORE_PASS=你的store口令
export NIU_KEY_ALIAS=你的alias
export NIU_KEY_PASS=你的key口令
gradle :app:assembleRelease
```

---

## 欢迎 PR / Issue

这是一个个人自用向的定制模块，代码基本是「按真机实测结果」一步步调出来的。**目前主题、Dock、流体云三块的优化都还不太好**，很多细节只是「先能用」，离成品还有距离——非常欢迎提 Issue / PR 一起优化：

- 🎨 **主题层**：暗色模式覆盖、更多页面卡片规则、九号配色对齐、自绘控件、字体与图标风格。
- 🧊 **Dock**：弹簧参数、玻璃着色器参数、低端机帧率优化、不同分辨率/机型适配、滚动采样策略。
- ☁️ **流体云**：通知时机与保活、官方流体云在 ColorOS 各版本的兼容性、模块流体云在小米等系统的显示效果、设置页易用性。
- 📱 **兼容性**：适配其它小牛版本 / 机型 / 分辨率 / 平板；补规则到 `Theming.kt`、`NineTokens.kt`。
- 🧩 **工程化**：把形状/颜色做成可配置项、加测试控制台、补充文档与英文 README。
- 🐛 **Bug 修复**：任何能复现的问题，请附 **机型 + 系统版本 + 小牛版本 + `niunine.log` 关键行**（不要贴含账号/位置隐私的完整截图）。

**开发入口**：`Bootstrap.kt`（流程）→ `Theming.kt`（主题）→ `DockController.kt`（Dock）。
改完用 Android Studio 或 `gradle :app:assembleRelease` 编译（见上文「构建」），安装后重开小牛生效；调试用 `adb logcat -s NiuNine`。

**提交 PR 前请确认**：不发未知网络请求、不收集用户数据、不碰宿主业务逻辑（只改 UI 与通知）；涉及 native 改动（如 `libniuguard`）请在 PR 里说明理由与影响面。

---

## 致谢 / 参考

- 液态玻璃的交互与着色器思路参考了社区里的液态玻璃底栏实验（Kyant0/AndroidLiquidGlass 等）以及酷安相关实现，再按小牛/九号的实机测量参数重写。
- 九号字体 MiSans Latin 来自九号出行 APK（仅打包进模块供替换显示，版权归原厂所有）。

## 免责声明

本项目为个人学习与自有设备美化用途，与九号公司、小牛电动、LSPosed 官方均无关。
不绕开任何付费服务、不修改车辆控制逻辑、不收集或上传任何个人数据。
因使用本模块产生的任何风险（包括但不限于 App 崩溃、数据异常、保修问题）由使用者自行承担。

## License

暂未指定（欢迎 PR 时一并讨论，建议 MIT）。
