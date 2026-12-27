# 02 · Hook 点映射表

格式：**目标类/方法 → 期望效果 → 使用 API**。风险栏写的是「这一钩失败会怎样」，因为加固环境下失败是常态。

优先级常量来自 `XposedInterface`：`PRIORITY_HIGHEST = Integer.MAX_VALUE`（先执行），`PRIORITY_DEFAULT = 50`。
守卫类一律 HIGHEST，主题类一律 DEFAULT —— 保证「先保命，再化妆」。

---

## A. 守卫层（`GuardEntry`，阶段 A）

| # | 目标类/方法 | 期望效果 | 使用 API | 风险 / 回退 |
|---|---|---|---|---|
| A1 | `java.lang.Runtime#exit(int)`<br>`java.lang.System#exit(int)` | 调用栈命中易盾时**吞掉**，让进程活着 | `hook(Executable).setPriority(HIGHEST).setExceptionMode(PROTECTIVE).intercept{}` 返回非 null 短路 | 若易盾用 JNI `exit()` 直接走 libc，本钩无效 → 见「对抗设计 §2」 |
| A2 | `android.os.Process#killProcess(int)`<br>`#killProcessQuiet(int)` | 目标是自己的 pid 且栈可疑时拦截 | 同上 | 同上 |
| A3 | `android.app.Activity#finish()`<br>`#finishAndRemoveTask()`<br>`#finishAffinity()` | 栈可疑时吞掉，**每个 Activity 实例最多 2 次** | 同上 | 过度拦截会让用户返回不了 → 已用 per-instance 计数封顶 |
| A4 | `android.os.Debug#isDebuggerConnected()` | 恒返回 `false` | `onExit { _, _ -> false }` | 无风险 |
| A5 | `android.os.Debug#isDebuggerWasConnected()` | 恒返回 `0` | `onExit` | 无风险 |
| A6 | `com.netease.htprotect.HTProtect#*`（全部公开方法） | **只记录不改变**：把参数/返回值写日志，用于定位真正的决策方法 | `onExit` 打点 | 纯观测，无风险。`diag=false` 时跳过 |
| A7 | 任何 `Activity#onCreate` | **不挂**（故意留空） | — | 见下方「为什么不 hook onCreate」 |

### 为什么不在 `onCreate` / `Application.attach` 上挂钩子

这是本工作区踩过的坑，有实测记录：

> v1.0 在 `Application.attach` 做全量预注入 → 小牛直接打不开。
> v1.2 改成「启动期零介入，只在探针命中后才注入」→ 恢复正常。

原因不是钩子写错了，而是**加固包的启动路径上有完整性校验**：你在 dex 还没解密完时就去
`Class.forName` + hook，会撞上它的校验/时序假设。

所以守卫层的时序是：

```
onPackageLoaded  →  只记日志，返回
   ↓ 后台线程
轮询 ActivityThread.currentApplication()（最多 15s）
   ↓ Application 已就绪 = 壳已完成解密
读 remote preferences → 装钩子
```

---

## B. 资源层（`ResProxy`，阶段 B）

| # | 目标类/方法 | 期望效果 | 使用 API | 风险 / 回退 |
|---|---|---|---|---|
| B1 | `android.content.ContextWrapper#getResources()` | 返回 `ThemeResources` 代理 | `onExit` 换返回值 | 某些 SDK 会 `instanceof Resources` 或缓存类型 → 失败即透明退化（代理继承 Resources，绝大多数判断仍成立） |
| B2 | `android.view.ContextThemeWrapper#getResources()` | 同上 | 同上 | Activity 是最常走的这条 |
| B3 | `android.app.ContextImpl#getResources()` | 同上 | 同上 | 兜底 |
| B4 | `Resources#getColor(int[,Theme])` | 命中替换表则返回新色值 | 覆写 | **只拦 Java 显式调用**，XML 的 `@color` 走 TypedArray，拦不到 |
| B5 | `Resources#getDimension/getDimensionPixelSize` | 卡片圆角 10→16dp、间距 14→12dp、底栏 58→61dp | 覆写 | 同上 |
| B6 | `Resources#getString/getText` | 页签文案：车况→设备、社区→圈子、牛市→发现 | 覆写 | `PN_111` 等若被别处复用，会连带改掉 → 已用 `renameTabs` 开关兜底 |

### 这张表最重要的一行是「拦不到」

`XResources` / Resources 代理**只能拦到 Java 层的显式调用**。小牛布局里写的是
`android:background="@color/color_F2F4F7"`，这个解析发生在
`LayoutInflater` → `TypedArray.getColor()` 里，**根本不经过 `Resources.getColor()`**。

所以资源层在这里是**补刀**，不是主力。真正的视觉改动必须在 View 层做（见 C/D）。
如果把希望全押在 XResources 上，上机后会发现「颜色一个都没变」——
这是这类模块最常见的翻车点。

---

## C. 主壳与 Dock（`ThemeEntry` + `Theming` + `DockGlassView`，阶段 B/C/D）

| # | 目标类/方法 | 期望效果 | 使用 API | 风险 / 回退 |
|---|---|---|---|---|
| C1 | `com.niu.cloud.main.MainActivityNew#onCreate(Bundle)` | onCreate 结束后 0ms / 260ms / 900ms 三次装饰（应对 ViewBinding 晚挂载） | `onExit` + `Handler.postDelayed` | 找不到该类（壳延迟解密）→ 退化为「hook 所有 Activity#onCreate」 |
| C2 | 装饰：`window.setBackgroundDrawableResource(white)` | 页面底色灰 `#F2F4F7` → 纯白（九号） | 直接调用 | 无 |
| C3 | `id/main_function`（`BottomBarLayout`） | `setBackgroundColor(TRANSPARENT)`，让玻璃透上来 | `findViewById` | id 找不到 → 按**类名**再找一次 |
| C4 | 同 C3 的父容器 | 在底栏**前一位**插入 `DockGlassView` | `ViewGroup.addView(v, index, lp)` | 父容器不是 FrameLayout → 只告警不插入（不做破坏性插入） |
| C5 | `BottomBarLayout` 的 `addOnLayoutChangeListener` | 高度变化时同步玻璃高度（含导航栏 inset） | 直接调用 | 无 |
| C6 | 遍历 View 树（`OnGlobalLayoutListener`，400ms 防抖） | 卡片圆角/白底/去投影；标题栏去灰底；页签文字 10sp | 直接改 View 属性 | 每 400ms 全树遍历 → 已限制深度与频率；异常全部 try/catch |
| C7 | `id/stateRootView` | 同样刷白 | `findViewById` | — |

### 为什么是「装饰」而不是「替换布局」

| 方案 | 做法 | 风险 | 结论 |
|---|---|---|---|
| 布局替换 | `hook setContentView` / `LayoutInflater.inflate` 返回自己写的布局 | 破坏 ViewBinding 的所有字段绑定（1095 个 Binding 类会拿不到 view），页面逻辑全废 | ❌ 不用 |
| 布局注入 | 往现有树里插新 View / 改属性 | 只影响视觉，binding 字段依然指向原 View | ✅ 采用 |

结论：**C 组的每一行都是「改属性」，没有一行是「换结构」。** 这是刻意的。

---

## D. 车况页（同属 `Theming`，阶段 C）

因为这些 View 是 Fragment 动态 inflate 的，没有稳定的 Activity 生命周期点，
所以用「全局布局监听 + 类名匹配」而不是逐个 hook `onCreateView`：

| # | 目标（类名 / id 名） | 期望效果 | API |
|---|---|---|---|
| D1 | `...niustatus.cardview.*`（前缀匹配） | 统一换成 16dp 圆角纯白卡片、`elevation=0` | 遍历 + `setBackground(GradientDrawable)` |
| D2 | `...view.NiuStateCardContainerLayout` | 背景透明（避免双层灰底） | 遍历 |
| D3 | `...view.NiuStateTitleBarLayout` | 去灰底，留白 | 遍历 |
| D4 | `...view.NiuStateCarImageView` | **保留原样，不缩放、不加遮罩** | 刻意不动 |
| D5 | `com.niu.cloud.main.bottombar.BottomBarTextView` | 文字 10sp、未选中色 `#676B70` | 遍历 |

### D4 为什么「刻意不动」

任务的结构层要求是「页面正中央保留/呈现车型展示区域」。
这个区域就是 `NiuStateCarImageView`，它是小牛自绘的 2D 车辆图（`assets/carState/*` 是它的状态 Lottie）。
它已经满足要求，**任何改动都是负收益**：
放大 → 可能触发内部按尺寸分级渲染；加滤镜 → 破坏官方渲染图的质感；替换成九号的 3D 模型 → 没有模型资源。

所以这一项的正确做法是「**确认它存在且可见**」，而不是「改造它」。
模块里唯一相关的操作是：如果发现它 `visibility != VISIBLE` 且不是因为无车，就记一条日志（诊断用）。

---

## E. 评估过但**没有采用**的 Hook 点

写出来是为了让你知道边界在哪，而不是漏了。

| 候选 | 为什么不做 |
|---|---|
| `LayoutInflater#inflate` 全量拦截 | 全 App 每个 View 都过一遍，性能与风险都不可接受，且会撞上加固包的自定义 inflater |
| `PackageManager#getPackageInfo` / `getInstalledPackages` | 这是**签名校验**的入口。hook 它会直接暴露模块（返回值被改 = 明显异常），且易盾大概率在 native 侧用 `openat` 自读 APK 校验。正确做法是 Shamiko 层解决，不是 hook |
| `ClassLoader#loadClass` | v1.0 用过，会拖慢启动并撞加固校验（实测导致打不开） |
| 易盾 native 函数 inline hook | 序言哈希必检，且 283 个 `O000000o` 类无名可依，扫射式 hook 会打死正常功能 |
| `System.loadLibrary` 拦截 | 易盾自己的 .so 加载顺序敏感，拦了必崩 |
| Compose 相关 | 该 App 没有 Compose UI，不适用 |

---

## F. 对抗设计（这是成败关键，单独展开）

### F1. 环境隐藏：Shamiko / DenyList 是**前置条件**，不是可选项

必须承认一个事实：**`/proc/self/maps` 层面的检测，在进程内无法可靠伪造。**

理由：
- 检测在 native 做，可以直接 `openat("/proc/self/maps")` + `read`，**不经过**你能 hook 的 libc 包装；
- 即便 hook 了 `open/openat/fopen`，inline hook 本身又触发序言哈希；
- 就算伪造了内容，inode/大小/映射顺序都可能被二次校验。

所以正确的顺序是「**让痕迹不存在**」，而不是「让读取者看错」：

```
① LSPosed 设置 → 作用域只勾「小牛电动」（不要勾系统框架，勾了反而多一堆注入痕迹）
② 开启「隐藏模块」/ DenyList（LSPosed 自带，或刷 Shamiko 走白名单模式）
③ Shamiko 白名单模式：把小牛电动加进 /data/adb/shamiko/whitelist
   —— Shamiko 会在目标进程的 mount namespace 里卸载掉 magisk/lsposed 相关挂载，
      使 /proc/self/maps 中根本不出现模块与 root 的路径
④ 模块自身配合：
   - 不在公共目录留文件（本模块日志只写目标进程自己的 files/NiuNine/，且可关）
   - 不使用 native 库（本模块零 .so）
   - 不在 dex 里留 de.robv.android.xposed.* 的**运行期引用**
     （LegacyEntry 是 compileOnly，只在经典框架下才会被加载）
```

模块能配合的就这三条，剩下的靠 Shamiko。这一条如果不做，后面所有 hook 都是白搭。

### F2. 不碰 native 的「序言哈希」

结论已经写在 §2.4：**本模块没有任何 native hook、没有 .so、没有 inline patch。**
所有 Hook 都走 ART 的 Java 方法拦截（entrypoint 替换），不改机器码。

代价是：如果某个检测完全在 native 内部完成并直接 `_exit()`，我们拦不住。
但这类「无 Java 参与的自杀」在实测中不是主要形态（v1.7 的 `finish` 拦截能生效就是反证：
至少小牛这条路径是 `BaseActivityNew.onCreate → finish()`，纯 Java）。

### F3. 「掐后果」而非「删特征」——行为劫持

这是本方案与常见思路最大的不同，值得单独说明：

```
常见思路：找检测函数 → hook 它返回 false
  问题：检测函数是 O000000o，名字无名可依；hook 错了打死正常功能；
        对了也可能被 native 二次校验；且版本一升级全废

本方案：不找检测函数 → 只拦「检测通过后要做的动作」
  动作是有限的、固定的、不加密的：killProcess / exit / finish / 弹窗
  这些是 framework API，位置几百年不变，且 hook 它们不暴露意图
```

具体到 A1–A3 三行。判断「这次调用是不是检测器发起的」用**调用栈**：

```kotlin
fun isSuspicious() = Kit.stackHas("com.netease", "htprotect", "nis.wrapper", "O000000o")
```

用栈而不是用参数/返回值，是因为栈**不需要知道任何签名**，对混淆完全免疫。

### F4. 如果直接 Hook 失败：三层回退探测

加固环境下「hook 不上」比「hook 错了」更常见。回退顺序：

| 层 | 手段 | 适用 |
|---|---|---|
| L1 反射优先 | 一律 `getDeclaredMethod` + 遍历 `declaredMethods` 按**名字**匹配，不写死参数类型 | 方法表加密导致签名猜不中时 |
| L2 类名探测 | `Class.forName` 失败 → 换 `ClassLoader.getDefaultClassLoader()`、再换 `ActivityThread.currentApplication().classLoader` | 加固包自定义 ClassLoader |
| L3 运行时结构导出 | `Theming.dumpTree()` 打印真实 View 树（类名/id/尺寸），按实际结构改匹配规则 | 类名被 R8 改掉时 |

L3 是最后的保底：**只要能看到 View 树，就一定能找到要改的 View**，因为 View 是实例不是符号，
不依赖任何编译期信息。这也是为什么主题层大量用 `javaClass.name` 匹配而不是反射调方法。

### F5. 分离关注点：两个入口 + 单例去重

```
java_init.list
  ├─ 第 1 行 com.niunine.theme.GuardEntry   ← 先加载，只保命
  └─ 第 2 行 com.niunine.theme.ThemeEntry   ← 后加载，重活
assets/xposed_init
  └─ com.niunine.theme.LegacyEntry          ← 经典框架回退，与上面互斥
```

三个入口共享 `Kit.installed: AtomicBoolean`，`compareAndSet(false,true)` 决定谁干活：

- 防止 LSPosed 同时按 modern + legacy 双载导致**重复挂钩子**（重复 hook 会让 `finish` 被吞两次、遍历翻倍）；
- 保证 Guard 先装完，Theme 即使抛异常也不影响守卫；
- 若要真正做到「模块级隔离」（两个独立 APK、两个 classloader），README 里给了拆包步骤，
  但**单 APK 双入口已能满足「UI 崩了守卫还在」这个实际诉求** —— 因为崩溃是进程级的，
  拆两个 APK 也不会让崩溃的进程复活，真正起作用的是「入口顺序 + 独立 try/catch」。

### F6. 稳定性：所有钩子的兜底

```kotlin
hook(target)
  .setExceptionMode(ExceptionMode.PROTECTIVE)   // 回调抛异常 → 框架吞掉并打日志，不炸宿主
  .intercept { chain ->
      runCatching { onEnter(chain) }            // 自己的逻辑再包一层
      val r = chain.proceed()                   // 原方法一定执行
      runCatching { onExit(chain, r) }.getOrDefault(r)
  }
```

另外 `module.prop` 里写了 `exceptionMode=protective`，是**全局默认**兜底。
这两层是「模块导致 App 打不开」的唯一有效防线 —— 也是 v1.1→v1.2 那次事故换来的经验。

---

## G. 一页速查

```
守卫（先，HIGHEST）       主题（后，DEFAULT）
├ Runtime.exit            ├ MainActivityNew#onCreate
├ System.exit             ├ Context#getResources → ThemeResources
├ Process.killProcess     ├ 底栏 setBackground(TRANSPARENT)
├ Activity.finish ×3      ├ 插入 DockGlassView（底栏前一索引）
├ Debug.isDebugger*       ├ 全树遍历：卡片圆角/白底、标题栏、页签文字
└ HTProtect.* (仅日志)     └ 车况页 stateRootView 刷白

不碰：native / PackageManager / ClassLoader / LayoutInflater / 布局替换
```
