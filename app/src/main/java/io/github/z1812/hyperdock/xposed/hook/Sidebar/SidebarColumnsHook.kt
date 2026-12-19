package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import io.github.z1812.hyperdock.xposed.LogUtil as Log
import android.view.View
import android.view.ViewGroup
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.z1812.hyperdock.xposed.hook.BaseHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt
import org.luckypray.dexkit.DexKitBridge

/**
 * 侧边栏两列。
 *
 * 原生侧边栏是一条竖直图标条：`TurboLayout` 下的 DockLayout 里放一个
 * `FadingEdgeRecyclerView`，LayoutManager 是 `LinearLayoutManager`，宽度固定为
 * `dock_panel_width`（72dp，= 1 个 48dp 图标 + 左右各 12dp 留白）。
 *
 * 本 Hook 做两件事：
 * 1. 把该 RecyclerView 的 LayoutManager 换成 `GridLayoutManager(context, 列数)`；
 * 2. 同步把侧边栏面板加宽到「列数 × dock_item_edge + (列数 + 1) × dock_item_padding」
 *    —— 两列时约 132dp，单列时正好等于原生 72dp。TurboLayout 里所有与该宽度
 *    同宽的兄弟 View（占位背景 abstract dock）一起加宽，否则图标会溢出背景；
 *    高度改为 WRAP_CONTENT，让面板随行数收缩（6 个图标从 6 行变 3 行）。
 *
 * 与「自动展开面板」互斥，且**只在竖屏**让位：全部应用面板展开时列数强制回到 1，
 * 面板关闭后恢复；横屏横向空间充足，保持两列不动。
 * 判据是 DockLayout 的 `setBottomIconSelected(boolean)` —— 原生只在展开/收起
 * 全部应用面板时用它切换底部图标的选中态（模块自身的自动展开也走这个方法）。
 *
 * 宿主是重度混淆 + R8 裁剪的：
 * - `GridLayoutManager` 类与 `(Context, int)` 构造还在，但 `getSpanCount()` /
 *   `setSpanCount()` 已被裁掉，反射不能按名字硬取，必须全部失败容忍，
 *   列数由本 Hook 自己记账（[appliedColumns]）。
 * - 主挂载点是 `RecyclerView.setLayoutManager`：按「父链上有 TurboLayout」
 *   判定是否侧边栏列表，不依赖任何宿主字段名。
 * - `TurboLayout` 与 `RecyclerView` 名字稳定（前者被布局 XML 引用、后者是三方库）。
 */
object SidebarColumnsHook : BaseHook() {
    private const val TAG = "HyperDock[SidebarColumns]"

    const val PREF_ENABLED = PrefKeys.SIDEBAR_TWO_COLUMNS

    /** 两列模式下的列数；1 表示保持原生。 */
    private const val COLUMN_COUNT = 2

    /**
     * 全部应用面板的列数。
     *
     * 宿主自己的 SpanSizeLookup 仍按原生列数（本机 5）判定「标题/分割线占满整行」，
     * 面板被我们钉成 4 列后原样返回就会在滚动时抛
     * `Item at position N requires 5 spans but GridLayoutManager has only 4 spans`
     * 直接闪退。满行 span 必须与这里同源。
     */
    private const val ALL_APPS_PANEL_COLUMNS = 4

    /**
     * 全部应用面板宽度（px）。
     *
     * 外屏 460dp 适配后是 841px，图标间距还稍宽；收到 800px 后四列间距更紧凑。
     * 内外屏都用同一个像素宽度，保证两块屏上的面板尺寸完全一致。
     * 仅当当前屏可用宽度不足 800px 时再按可用宽度收窄。
     */
    private const val ALL_APPS_PANEL_WIDTH_PX = 800
    /** TurboLayout 给面板留的左右外边距（宿主 dp_8）。 */
    private const val ALL_APPS_SIDE_MARGIN_DP = 8f

    private const val TURBO_LAYOUT_CLASS = "com.miui.gamebooster.windowmanager.newbox.TurboLayout"
    private const val RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"
    private const val LAYOUT_MANAGER_CLASS = "androidx.recyclerview.widget.RecyclerView\$LayoutManager"
    private const val GRID_LAYOUT_MANAGER_CLASS = "androidx.recyclerview.widget.GridLayoutManager"
    private const val LINEAR_LAYOUT_MANAGER_CLASS = "androidx.recyclerview.widget.LinearLayoutManager"

    /** 兜底 dp 值：与原生 dock_item_edge / dock_item_padding 一致。 */
    private const val FALLBACK_ITEM_EDGE_DP = 48f
    private const val FALLBACK_ITEM_PADDING_DP = 12f

    /** 侧边栏收起/展开动画最长约 300ms，补一次收敛避开原生延后的写回。 */
    private const val CONVERGE_DELAY_MS = 400L

    /** 向上找 TurboLayout 的最大层数，防止异常层级下无限遍历。 */
    private const val MAX_PARENT_DEPTH = 16

    @Volatile private var recyclerViewClass: Class<*>? = null
    @Volatile private var dockClass: Class<*>? = null
    @Volatile private var getAdapterMethod: Method? = null
    @Volatile private var turboClass: Class<*>? = null
    @Volatile private var gridClass: Class<*>? = null
    @Volatile private var linearClass: Class<*>? = null
    @Volatile private var gridCtor: Constructor<*>? = null
    @Volatile private var linearCtor: Constructor<*>? = null
    @Volatile private var setLayoutManagerMethod: Method? = null
    @Volatile private var getLayoutManagerMethod: Method? = null
    @Volatile private var turboWidthField: Field? = null
    @Volatile private var turboWidthFieldSearched = false

    /**
     * 每个 dock 实例自己的原生单列宽度；拿不到实例值时等待布局后重试。
     *
     * 只记进程级的一份是不够的：横竖屏切换后宿主重建 dock，原生宽度可能不同，
     * 认旧值会让「旋转后第一次呼出」时算出来的 base 与实际布局对不上，
     * 宽度改不动（下面的兄弟节点遍历会整片跳过）而列数照切两列 —— 挤成一团。
     */
    private val nativeDockWidths = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 我们写给每个 View 的宽度，用来把"自己改过的"和"原生的"区分开。 */
    private val appliedWidths = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 每个侧边栏实例在原生状态下的高度，用于切回单列时还原。 */
    private val nativeHeights = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 侧边栏列表（RecyclerView）在原生状态下的高度，同上。 */
    private val nativeListHeights = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 每个侧边栏列表当前生效的列数（宿主侧 getSpanCount 已被裁剪，只能自己记账）。 */
    private val appliedColumns = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 已知的 DockLayout 实例，配置变化时用来重放。 */
    private val appliedDocks = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    /** 全部应用面板的布局监听器，弱引用避免持有已销毁的 RecyclerView。 */
    private val allAppsFitters = Collections.synchronizedMap(WeakHashMap<View, View.OnLayoutChangeListener>())
    /** 确认属于「全部应用面板」的 RecyclerView；onLayout 是类级 hook，必须按实例过滤。 */
    private val allAppsTargets = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    /** 应用面板的 SpanSizeLookup 实例 -> 该面板的 adapter（用于判断标题/分割线）。 */
    private val allAppsSpanLookups = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    /** recycler -> 宿主原本的 (SpanSizeLookup, 原列数)；用它继承“标题占满整行”的规则。 */
    /** 应用面板 SpanSizeLookup -> 它的 GridLayoutManager，用于实时读取真实 spanCount。 */
    private val allAppsGridByLookup = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    /** 确认属于应用面板的 GridLayoutManager；它们的 spanCount 锁定为目标列数。 */
    private val allAppsGrids = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    /** 面板 grid -> 目标列数。 */
    private val allAppsGridColumns = Collections.synchronizedMap(WeakHashMap<Any, Int>())

    /**
     * SpanSizeLookup 实例 -> 它所属的 GridLayoutManager。
     *
     * 快捷方式注入侧要按「满行 = 真实 spanCount」返回 span。宿主自己的
     * SpanSizeLookup 仍按原生列数（本机 5）算满行，而面板被钉成 4 列，
     * 直接沿用宿主返回值就会在滚动时抛
     * `Item at position N requires 5 spans but GridLayoutManager has only 4 spans`。
     * 有了这张表就能读到 panel 真实的 spanCount，而不必凭常量猜。
     */
    private val lookupGrids = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    /** setSpanSizeLookup 是否已 hook（只装一次）。 */
    @Volatile private var spanSetterHooked = false
    /** setSpanCount 是否已 hook（只装一次）。 */
    @Volatile private var spanCountLocked = false
    /** 定位开关：true 时完全不改造「全部应用」面板。 */
    private val DIAGNOSTIC_DISABLE_ALL_APPS = false

    /** 定位开关：true 时不 hook RecyclerView.onLayout。 */
    private val DIAGNOSTIC_NO_LAYOUT_HOOK = false

    /** 诊断：应用面板 onLayout 被拦截的次数（过高说明在反复重排）。 */
    private val allAppsLayoutCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val allAppsOriginalLookups =
        Collections.synchronizedMap(WeakHashMap<View, Pair<Any, Int>>())
    /** adapter -> (数据列表, 主类型)；列表引用变化时重算。 */
    private val allAppsMajorTypes = Collections.synchronizedMap(WeakHashMap<Any, Pair<List<*>, Class<*>?>>())
    /** adapter -> (数据列表, 类型计数)。 */
    private val allAppsCounts = Collections.synchronizedMap(WeakHashMap<Any, Pair<List<*>, Map<String, Int>>>())
    /** adapter -> 面板 RecyclerView，用于查宿主原始 span 规则。 */
    private val allAppsSpanRecyclers = Collections.synchronizedMap(WeakHashMap<Any, View>())
    /** 应用面板 RecyclerView -> 面板容器，onLayout 时用来按需加宽面板。 */
    private val allAppsHosts = Collections.synchronizedMap(WeakHashMap<View, WeakReference<View>>())
    /** 全部应用面板容器被我们改过的宽度，用来识别“旧目标宽度”的兄弟背景。 */
    private val allAppsWidths = Collections.synchronizedMap(WeakHashMap<View, Int>())
    /** 最近一次落位的全部应用面板根视图（y），输入法遮挡时用来量它的屏幕位置。 */
    @Volatile private var lastAllAppsPanel: WeakReference<View>? = null

    /** 自己调用 setLayoutManager 期间置位，避免被自己的 hook 再拦截一次。 */
    private val selfSetting = ThreadLocal<Boolean>()

    /** 全部应用面板是否处于展开态。 */
    @Volatile private var allAppsPanelOpen = false

    /** 实例数不超过这个值的模型类型视为标题/分割线，占满整行。 */
    private val TITLE_MAX_INSTANCES = 3

    /** 仅用于当前 dock 的工具箱避让；弱引用避免面板的 parent 反向保活窗口。 */
    private val boxPanels = Collections.synchronizedMap(WeakHashMap<View, WeakReference<View>>())

    /** 当前是否横屏；横屏横向空间充足，不需要为 box 面板让位。 */
    @Volatile private var landscape = false

    /** 上一次 box 面板列数决策，避免同一几何状态下重复打日志。 */
    @Volatile private var boxColumnsDecision: String? = null

    /** SpanSizeLookup（`GridLayoutManager$c`）的默认实现，以及它的 `getSpanSize` 钩子状态。 */
    @Volatile private var spanLookupInstalled = false
    private val spanLookupColumns = Collections.synchronizedMap(WeakHashMap<Any, Int>())

    override fun getTag() = TAG

    override fun onInit(module: XposedModule, param: PackageLoadedParam) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        if (!isUiProcess(param.packageName, processName)) return

        val loader = runCatching { param.defaultClassLoader }.getOrNull()
        if (loader == null) {
            logWarn(module, "no class loader; two-column sidebar disabled")
            return
        }
        val turbo = runCatching { Class.forName(TURBO_LAYOUT_CLASS, false, loader) }.getOrNull()
        if (turbo == null) {
            logWarn(module, "TurboLayout unavailable; two-column sidebar disabled")
            return
        }
        turboClass = turbo

        gridClass = runCatching { Class.forName(GRID_LAYOUT_MANAGER_CLASS, false, loader) }.getOrNull()
        linearClass = runCatching { Class.forName(LINEAR_LAYOUT_MANAGER_CLASS, false, loader) }.getOrNull()
        gridCtor = runCatching { gridClass?.getConstructor(Context::class.java, Int::class.javaPrimitiveType) }
            .getOrNull()?.also { it.isAccessible = true }
        linearCtor = runCatching { linearClass?.getConstructor(Context::class.java) }
            .getOrNull()?.also { it.isAccessible = true }
        if (gridCtor == null) {
            logWarn(module, "GridLayoutManager constructor unavailable; two-column sidebar disabled")
            return
        }
        log(module, "grid=${gridClass?.name} ctor=${gridCtor != null} linear=${linearClass != null}")

        hookRecyclerView(module, loader)
        // 登记「SpanSizeLookup 实例 -> 它所属的 GridLayoutManager」：快捷方式 hook
        // 要用该 grid 的真实 spanCount 作为满行上限，不能凭宿主返回值硬猜。
        hookSpanSizeLookupSetter(module)
        // 不再 hook DockShortCutMenu.d：那是“快捷功能/侧边栏图标”面板，
        // 改它会打断系统原生的添加流程。全部应用面板只走 allapps adapter/setLayoutManager 路径。
        hookAllAppsAdapter(module, loader)
        hookAllAppsView(module, loader)
        hookBoxPanel(module, turbo)
        hookRotation(module, turbo)
        findDockLayoutClass(turbo)?.let { dock ->
            dockClass = dock
            log(module, "dock=${dock.name}")
            hookDockConstructors(module, dock)
            hookBottomIconSelected(module, dock)
        } ?: logWarn(module, "dock layout class unavailable; re-apply hooks limited")

        // 侧边栏每次开合都重新落一次，避免原生在别处重建布局参数后丢失修改。
        SidebarExpandDexDiscovery.findOpenMethod(loader)?.let { open ->
            open.isAccessible = true
            runCatching {
            module.hook(open).intercept { chain ->
                val result = chain.proceed()
                runCatching { findDockLayout(chain.args.firstOrNull(), turbo) }
                    .getOrNull()?.let { apply(module, it, converge = true) }
                result
            }
            }.onFailure { logWarn(module, "sidebar open hook failed: ${it.message}") }
        }
        log(module, "two-column sidebar hooks installed")
    }

    override fun onConfigChanged() {
        val module = ConfigManager.module() ?: return
        appliedDocks.toList().forEach { apply(module, it, converge = false) }
    }

    // ── 安装 ──────────────────────────────────────────────────────────────────

    /**
     * 主挂载点：`RecyclerView.setLayoutManager`。宿主在 DockLayout 里给侧边栏列表
     * 设置 `LinearLayoutManager` 时会经过这里，直接替换成 Grid 即可，
     * 不依赖任何宿主字段名。判定条件只是「父链上有 TurboLayout」。
     */
    private fun hookRecyclerView(module: XposedModule, loader: ClassLoader) {
        val rvClass = runCatching { Class.forName(RECYCLER_VIEW_CLASS, false, loader) }.getOrNull()
        if (rvClass == null) {
            logWarn(module, "RecyclerView unavailable; two-column sidebar disabled")
            return
        }
        val lmClass = resolveLayoutManagerClass(loader)
        if (lmClass == null) {
            logWarn(module, "LayoutManager base class unavailable; two-column sidebar disabled")
            return
        }
        // 方法名在 androidx 上是稳定的，但签名里的参数类型可能被 R8 改名，
        // 因此按「唯一一个 void(LayoutManager)」兜底，不依赖名字。
        val setLm = runCatching { rvClass.getMethod("setLayoutManager", lmClass) }.getOrNull()
            ?: rvClass.methods.firstOrNull { candidate ->
                candidate.returnType == Void.TYPE && candidate.parameterCount == 1 &&
                    candidate.parameterTypes[0] == lmClass
            }
        if (setLm == null) {
            logWarn(module, "setLayoutManager unavailable; two-column sidebar disabled")
            return
        }
        setLayoutManagerMethod = setLm
        getLayoutManagerMethod = runCatching { rvClass.getMethod("getLayoutManager") }.getOrNull()
            ?: rvClass.methods.firstOrNull { candidate ->
                candidate.parameterCount == 0 && candidate.returnType == lmClass
            }
        getLayoutManagerMethod?.isAccessible = true
        getAdapterMethod = runCatching { rvClass.getMethod("getAdapter") }.getOrNull()
        getAdapterMethod?.isAccessible = true
        log(module, "rv=${rvClass.name} lm=${lmClass.name} set=${setLm.name}")
        setLm.isAccessible = true
        runCatching {
            module.hook(setLm).intercept { chain ->
                val self = chain.thisObject as? View
                if (selfSetting.get() == true || self == null) {
                    return@intercept chain.proceed()
                }
                // 原生编辑态放行：这时重建布局管理器/改面板尺寸都会让宿主退出编辑。
                if (SidebarEditGuard.active) return@intercept chain.proceed()
                // 展开后的“全部应用”面板（最近应用 / 所有应用）与侧边栏本体无关：
                // 本体固定两列，面板固定 4 列。这里不能装 dock 用的 SpanSizeLookup
                // ——它按 dock 的 displayList 算 span，会把面板标题/图标错位。
                if (isAllAppsRecycler(self) || isAllAppsByAdapter(self)) {
                    val columns = desiredAllAppsColumns(self)
                    allAppsTargets.add(self)
                    val incoming = chain.args.getOrNull(0)
                    captureOriginalSpanLookup(self, incoming)
                    val rvParams = self.layoutParams
                    if (rvParams != null && rvParams.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                        rvParams.width = ViewGroup.LayoutParams.MATCH_PARENT
                        runCatching { self.layoutParams = rvParams }
                    }
                    // 宿主自己给的就是 GridLayoutManager 时绝不替换实例 —— 换掉之后
                    // 它的点击/滚动状态会断（点快捷功能没反应）。只改列数即可。
                    if (incoming != null && gridClass?.isInstance(incoming) == true) {
                        appliedColumns[self] = columns
                        installAllAppsSpanLookup(module, incoming, self, columns)
                        installAllAppsLayoutHook(module, self, null, columns)
                        val result = chain.proceed()
                        self.post {
                            applyAllAppsSpan(module, self, columns)
                            ensureAllAppsPanelLayout(module, self, columns)
                        }
                        return@intercept result
                    }
                    if (columns > 1) {
                        val grid = buildGrid(self.context, columns)
                        if (grid != null) {
                            appliedColumns[self] = columns
                            installAllAppsSpanLookup(module, grid, self, columns)
                            installAllAppsLayoutHook(module, self, null, columns)
                            val result = chain.proceed(arrayOf<Any?>(grid))
                            self.post { ensureAllAppsPanelLayout(module, self, columns) }
                            return@intercept result
                        }
                    }
                    return@intercept chain.proceed()
                }
                if (!isDockRecycler(self)) {
                    return@intercept chain.proceed()
                }
                // 横竖屏直接决定要不要让位，进决策前必须先刷新（这里是主挂载点，
                // 旋转后第一次 setLayoutManager 不能拿上一次的旧值）。
                refreshOrientation(self)
                val dock = dockOf(self)
                val wanted = desiredColumns(module, dock ?: self)
                // 拿不到 dock、或宽度还落不下去时不能上两列：列表会被塞进
                // 单列宽的面板里（旋转后第一次呼出最常见的就是这个）。
                // 这里放原生走完，apply() 的收敛会把宽度落稳后再切两列。
                val widthReady = dock != null && canWiden(dock) && applyPanelSize(module, dock, self, wanted)
                if (wanted > 1 && widthReady && dock != null) {
                    val grid = buildGrid(self.context, wanted)
                    if (grid != null) {
                        installSpanLookup(module, grid, wanted)
                        val result = runCatching { chain.proceed(arrayOf<Any?>(grid)) }
                            .getOrElse {
                                appliedColumns.remove(self)
                                val nativeResult = chain.proceed()
                                apply(module, dock, converge = true)
                                return@intercept nativeResult
                            }
                        appliedColumns[self] = wanted
                        appliedDocks.add(dock)
                        // 原生可能延后写回布局参数，再补一次完整 apply 收敛宽度与列数。
                        dock.postDelayed({ apply(module, dock, converge = false) }, CONVERGE_DELAY_MS)
                        log(module, "grid applied columns=$wanted on ${self.javaClass.simpleName}")
                        return@intercept result
                    }
                    logWarn(module, "grid manager build failed; keeping native layout")
                } else if (wanted > 1) {
                    log(module, "grid deferred columns=$wanted dock=${dock != null}")
                }
                val columns = if (wanted > 1) 1 else wanted
                // 宿主重新装回 LinearLayoutManager 后，旧的「已是两列」记账失效。
                appliedColumns.remove(self)
                val result = chain.proceed()
                if (dock != null) {
                    appliedDocks.add(dock)
                    apply(module, dock, converge = true)
                } else if (columns <= 1) {
                    applyColumnCount(module, self, columns)
                }
                result
            }
        }.onFailure { logWarn(module, "setLayoutManager hook failed: ${it.message}") }
    }

    /**
     * 全部应用面板的真实挂载点：宿主 DockShortCutMenu.d 会交出面板 RecyclerView。
     * 只在那里改列数，侧边栏本体（DockLayout）保持两列不受影响。
     */
    private fun hookAllAppsPanel(module: XposedModule, loader: ClassLoader) {
        val menu = runCatching {
            Class.forName("com.miui.dock.drag.DockShortCutMenu", false, loader)
        }.getOrNull() ?: runCatching {
            Class.forName("com.miui.dock.drag.DockShortCutMenu", false, module::class.java.classLoader)
        }.getOrNull()
        if (menu == null) {
            logWarn(module, "DockShortCutMenu unavailable; all-apps columns disabled")
            return
        }
        val methods = generateSequence(menu as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .filter { it.name == "d" && it.parameterCount <= 2 }
            .toList()
        if (methods.isEmpty()) {
            logWarn(module, "DockShortCutMenu.d unavailable; all-apps columns disabled")
            return
        }
        methods.forEach { method ->
            method.isAccessible = true
            runCatching {
                module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val recycler = findAnyRecyclerView(result) ?: findAnyRecyclerView(chain.thisObject)
                    if (recycler != null) applyAllAppsGrid(module, recycler)
                    result
                }
            }.onFailure { logWarn(module, "DockShortCutMenu.d hook failed: ${it.message}") }
        }
        log(module, "all-apps columns adapter hook active")
    }

    /**
     * 精确挂载点：com.miui.dock.allapps.w 是实际的应用面板 View，
     * A(w) 返回它的 RecyclerView。面板 attach 后直接取该 RecyclerView 改列数。
     */
    private fun hookAllAppsView(module: XposedModule, loader: ClassLoader) {
        val viewClass = runCatching {
            Class.forName("com.miui.dock.allapps.w", false, loader)
        }.getOrNull() ?: runCatching {
            Class.forName("com.miui.dock.allapps.w", false, module::class.java.classLoader)
        }.getOrNull() ?: return
        val attach = generateSequence(viewClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == "onAttachedToWindow" && it.parameterCount == 0 }
            ?: return
        val getter = viewClass.declaredMethods.firstOrNull {
            it.name == "A" && it.parameterCount == 1 && it.parameterTypes[0] == viewClass &&
                it.returnType.name == RECYCLER_VIEW_CLASS
        }
        getter?.isAccessible = true
        attach.isAccessible = true
        runCatching {
            module.hook(attach).intercept { chain ->
                val result = chain.proceed()
                val host = chain.thisObject
                var recycler: View? = null
                if (getter != null && host != null) {
                    recycler = runCatching { getter.invoke(null, host) as? View }.getOrNull()
                        ?: runCatching { getter.invoke(host) as? View }.getOrNull()
                }
                if (recycler == null && host != null) {
                    recycler = runCatching {
                        generateSequence(host.javaClass as Class<*>?) { it.superclass }
                            .flatMap { it.declaredFields.asSequence() }
                            .firstOrNull { RECYCLER_VIEW_CLASS == it.type.name }
                            ?.let { f -> f.isAccessible = true; f.get(host) as? View }
                    }.getOrNull()
                }
                logWarn(module, "allapps attach hit host=${host?.javaClass?.simpleName} recycler=${recycler?.javaClass?.simpleName}")
                if (recycler != null) applyAllAppsGrid(module, recycler, host as? View)
                result
            }
        }.onFailure { logWarn(module, "allapps view attach hook failed: ${it.message}") }
        log(module, "allapps view hook installed getter=${getter != null}")
    }

    /** 第二挂载点：setAdapter 时按 adapter 类名识别全部应用列表，避免宿主复用已有 LayoutManager。 */
    private fun hookAllAppsAdapter(module: XposedModule, loader: ClassLoader) {
        val rvClass = runCatching { Class.forName(RECYCLER_VIEW_CLASS, false, loader) }.getOrNull() ?: return
        val setAdapter = rvClass.methods.firstOrNull {
            it.name == "setAdapter" && it.parameterCount == 1 && it.parameterTypes[0].name.contains("Adapter")
        } ?: return
        setAdapter.isAccessible = true
        runCatching {
            module.hook(setAdapter).intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null && isAllAppsByAdapter(view)) applyAllAppsGrid(module, view)
                result
            }
        }.onFailure { logWarn(module, "setAdapter hook failed: ${it.message}") }
        log(module, "all-apps adapter hook installed")
    }

    private fun isAllAppsByAdapter(view: View): Boolean {
        val adapter = runCatching { getAdapterMethod?.invoke(view) }.getOrNull() ?: return false
        return adapter.javaClass.name.contains("allapps", ignoreCase = true)
    }

    /** 从返回值/宿主对象里找 RecyclerView（返回它自己或一层字段持有）。 */
    private fun findAnyRecyclerView(root: Any?): View? {
        val type = recyclerViewClass ?: return null
        if (root is View && type.isInstance(root)) return root
        val queue = ArrayDeque<Any?>()
        queue.add(root)
        var depth = 0
        while (queue.isNotEmpty() && depth++ < 3) {
            val current = queue.removeFirst() ?: continue
            if (current is View && type.isInstance(current)) return current
            if (current is Number || current is Boolean || current is CharSequence || current is Enum<*>) continue
            for (field in current.javaClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                runCatching {
                    field.isAccessible = true
                    queue.add(field.get(current))
                }
            }
        }
        return null
    }

    /**
     * 全部应用面板：列数固定 4，背景宽度完全沿用宿主给的值（不修改），
     * 只把每个 item 在背景宽度内均匀分配，保证内外屏一致且不越界。
     */
    private fun applyAllAppsGrid(module: XposedModule, recycler: View, host: View? = null) {
        // 定位开关：true 时应用面板完全交给宿主原生，只保留侧边栏双列。
        if (DIAGNOSTIC_DISABLE_ALL_APPS) {
            logWarn(module, "DIAG all-apps untouched (native)")
            return
        }
        allAppsTargets.add(recycler)
        if (host != null) allAppsHosts[recycler] = WeakReference(host)
        val columns = desiredAllAppsColumns(recycler)
        applyAllAppsSpan(module, recycler, columns)
        installAllAppsLayoutHook(module, recycler, host, columns)
        // attach 阶段父容器已有宽度，先按目标宽度把面板/列表/item 一次对齐，
        // 避免“第一帧窄、随后突然变宽但图标没跟上”。
        val target = host ?: recycler
        ensureAllAppsLayout(target, recycler, columns)
        if (host != null) {
            // 宿主完成首帧布局后可能写回自己的宽度，再对齐一次。
            host.post {
                val cols = desiredAllAppsColumns(recycler)
                ensureAllAppsLayout(host, recycler, cols)
            }
        }
        logWarn(module, "all-apps apply columns=$columns target=${computeAllAppsTargetWidth(recycler)} " +
            "host=${host?.width} recycler=${recycler.width} children=${(recycler as? ViewGroup)?.childCount}")
        logAllAppsTypes(module, recycler)
    }

    /** 设置 span 列数；宿主可能写回默认值，因此每次调用都强制落一次。 */
    private fun applyAllAppsSpan(module: XposedModule, recycler: View, columns: Int) {
        val setLm = setLayoutManagerMethod
        val current = runCatching { getLayoutManagerMethod?.invoke(recycler) }.getOrNull()
        if (current != null && gridClass?.isInstance(current) == true) {
            installAllAppsSpanLookup(module, current, recycler, columns)
            forceExistingGridSpan(recycler, columns)
            appliedColumns[recycler] = columns
            bindLookup(current)
            return
        }
        val grid = buildGrid(recycler.context, columns) ?: run {
            logWarn(module, "all-apps buildGrid failed")
            return
        }
        selfSetting.set(true)
        val ok = runCatching { setLm?.invoke(recycler, grid) }.isSuccess
        selfSetting.remove()
        if (ok) {
            appliedColumns[recycler] = columns
            installAllAppsSpanLookup(module, grid, recycler, columns)
            forceExistingGridSpan(recycler, columns)
            bindLookup(grid)
        } else {
            logWarn(module, "all-apps setLayoutManager failed")
        }
    }

    /**
     * 在 RecyclerView.onLayout 之后重新分配 item 宽度。
     *
     * 不能只靠 OnLayoutChangeListener：它只在 RecyclerView 自身尺寸变化时触发，
     * 滚动复用 item 时不会回调，新绑定的 item 会退回宿主默认宽度。
     */
    private fun installAllAppsLayoutHook(
        module: XposedModule,
        recycler: View,
        host: View?,
        columns: Int,
    ) {
        if (allAppsFitters.containsKey(recycler)) return
        // 定位开关：为 true 时不装 onLayout hook，只在 attach 后设一次尺寸。
        if (DIAGNOSTIC_NO_LAYOUT_HOOK) {
            logWarn(module, "DIAG onLayout hook disabled")
            allAppsFitters[recycler] = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> }
            return
        }
        val onLayout = generateSequence(recycler.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == "onLayout" && method.parameterCount == 5 &&
                    method.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }
        if (onLayout == null) {
            logWarn(module, "all-apps onLayout hook unavailable; falling back to layout listener")
            val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                repositionAllAppsItems(v, desiredAllAppsColumns(v))
            }
            recycler.addOnLayoutChangeListener(listener)
            allAppsFitters[recycler] = listener
            return
        }
        onLayout.isAccessible = true
        // 占位 listener，仅用于标记该 RecyclerView 已装过 hook。
        allAppsFitters[recycler] = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> }
        runCatching {
            module.hook(onLayout).intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                // 类级 hook 会拦到侧边栏 dock 的列表；只处理确认过的应用面板实例。
                if (view != null && allAppsTargets.contains(view)) {
                    val n = allAppsLayoutCount.incrementAndGet()
                    if (n % 30 == 0) logWarn(module, "DIAG all-apps onLayout count=$n")
                    val cols = desiredAllAppsColumns(view)
                    // Q(int) 会 requestLayout，若每帧都重设会自激；只在列数不符时纠正。
                    if (appliedColumns[view] != cols) {
                        applyAllAppsSpan(module, view, cols)
                    }
                    val panel = allAppsHosts[view]?.get()
                    if (panel != null) ensureAllAppsLayout(panel, view, cols)
                    else ensureAllAppsPanelLayout(module, view, cols)
                }
                result
            }
            logWarn(module, "all-apps onLayout hook installed")
        }.onFailure { logWarn(module, "all-apps onLayout hook failed: ${it.message}") }
    }

    /** 读 GridLayoutManager 当前的 spanCount（R8 把字段名混淆成 f4975b）。 */
    private fun readSpanCount(lm: Any): Int =
        generateSequence(lm.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { it.type == Integer.TYPE && it.name.contains("f4975b") }
            ?.let { field ->
                runCatching {
                    field.isAccessible = true
                    field.get(lm) as? Int
                }.getOrNull()
            } ?: -1

    /** 取某个 GridLayoutManager 当前的 SpanSizeLookup；自旋前先确保 span 类型已解析。 */
    private fun spanLookupOf(grid: Any): Any? {
        resolveSpanTypesQuietly()
        val base = spanBase ?: return null
        val getter = runCatching {
            gridClass?.methods?.firstOrNull {
                it.parameterCount == 0 && it.returnType == base
            }?.apply { isAccessible = true }
        }.getOrNull() ?: return null
        return runCatching { getter.invoke(grid) }.getOrNull()
    }

    /** 不依赖 module 的 span 类型解析（只用于读取，失败返回 false）。 */
    private fun resolveSpanTypesQuietly(): Boolean {
        if (spanBase != null && spanSetter != null) return true
        val gridType = gridClass ?: return false
        val base = gridType.declaredClasses.firstOrNull { type ->
            Modifier.isAbstract(type.modifiers) && type.declaredMethods.any { method ->
                Modifier.isAbstract(method.modifiers) && method.returnType == Int::class.javaPrimitiveType &&
                    method.parameterCount == 1 && method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
        } ?: return false
        spanBase = base
        spanSetter = runCatching {
            gridType.methods.firstOrNull { method ->
                method.returnType == Void.TYPE && method.parameterCount == 1 && method.parameterTypes[0] == base
            }?.apply { isAccessible = true }
        }.getOrNull()
        return true
    }

    /** 把 grid 当前的 SpanSizeLookup 记进 [lookupGrids]。 */
    private fun bindLookup(grid: Any) {
        val lookup = spanLookupOf(grid) ?: return
        lookupGrids[lookup] = grid
    }

    /**
     * 该 SpanSizeLookup 所属 grid 的真实列数；没登记过返回 null。
     *
     * 快捷方式注入侧只用它做上限：面板被钉成 4 列，宿主 lookup 返回的 5 会直接崩掉侧边栏。
     */
    internal fun panelSpanCount(lookup: Any?): Int? {
        if (lookup == null) return null
        val grid = lookupGrids[lookup] ?: return null
        if (gridClass?.isInstance(grid) != true) return null
        return readSpanCount(grid).takeIf { it > 0 }
    }

    /**
     * 宿主给 grid 设置 SpanSizeLookup 时登记实例映射。
     *
     * 宿主自己创建 SpanSizeLookup 的时机不固定（构造 / 布局 / 数据到达都可能），
     * 只在 apply 时读一次会漏；hook 住 setter 才能覆盖它后续的替换。
     */
    private fun hookSpanSizeLookupSetter(module: XposedModule) {
        if (spanSetterHooked) return
        if (!resolveSpanTypesQuietly()) return
        val setter = spanSetter ?: return
        runCatching {
            module.hook(setter).intercept { chain ->
                val grid = chain.thisObject
                val lookup = chain.args.getOrNull(0)
                val result = chain.proceed()
                if (grid != null && lookup != null) lookupGrids[lookup] = grid
                result
            }
            spanSetterHooked = true
            log(module, "span lookup setter hooked ${setter.name}")
        }.onFailure { logWarn(module, "span lookup setter hook failed: ${it.message}") }
    }

    /**
     * 全部应用面板的目标宽度：内外屏统一按 [ALL_APPS_PANEL_WIDTH_PX]，
     * 只用当前屏真实可用宽度（屏宽 − 侧边栏容器宽 − 宿主左右外边距）做上限。
     *
     * 不能用 TurboLayout.width 或面板自身当前宽度算上限：这两个值在展开动画
     * 过程中是上一帧/半展开状态，会导致第一帧按旧屏宽算出 460dp，把外屏顶出去。
     */
    private fun computeAllAppsTargetWidth(recycler: View): Int {
        val metrics = recycler.resources?.displayMetrics ?: return 0
        val density = metrics.density.takeIf { it > 0f } ?: return 0
        val wanted = ALL_APPS_PANEL_WIDTH_PX
        val turbo = turboOf(recycler) ?: return wanted
        val dockWidth = runCatching {
            turbo.javaClass.getMethod("getDockContainerWidth").invoke(turbo) as? Int
        }.getOrNull()?.takeIf { it > 0 } ?: targetWidth(recycler.context, COLUMN_COUNT)
        val margin = (ALL_APPS_SIDE_MARGIN_DP * density).roundToInt()
        val available = metrics.widthPixels - dockWidth - margin * 2
        return if (available > 0) minOf(wanted, available) else wanted
    }

    /**
     * 全部应用面板内容容器：RecyclerView 父链上、TurboLayout 直接子面板里的那一层。
     *
     * 当前 ROM 的面板根 View 是 `com.miui.dock.allapps.y`（宿主会改名），它把
     * 实际宽度写在内部 rootView 上，而不是自己身上。所以按结构找：越过 TurboLayout
     * 下面那一层面板根，取通往 RecyclerView 的直接子 View，宽度写在这一层。
     */
    private fun allAppsPanelContent(recycler: View): View? {
        val turbo = turboClass ?: return null
        var current: View = recycler
        var contentBelowPanel: View? = null
        var depth = 0
        while (depth++ < MAX_PARENT_DEPTH) {
            val parent = current.parent as? View ?: return null
            if (turbo.isInstance(parent)) return contentBelowPanel ?: current
            contentBelowPanel = current
            current = parent
        }
        return null
    }

    /** 按当前屏宽度把整个全部应用面板（内容根、中间容器、RecyclerView）一次对齐。 */
    private fun ensureAllAppsPanelLayout(module: XposedModule, recycler: View, columns: Int) {
        val content = allAppsPanelContent(recycler) ?: return
        (content.parent as? View)?.let { lastAllAppsPanel = WeakReference(it) }
        val before = content.layoutParams?.width
        ensureAllAppsLayout(content, recycler, columns)
        val after = content.layoutParams?.width
        if (before != after) {
            log(
                module,
                "all-apps width=$before->$after recyclerW=${recycler.width} " +
                    "screen=${recycler.resources?.displayMetrics?.widthPixels}x${recycler.resources?.displayMetrics?.heightPixels}",
            )
        }
    }

    /**
     * 当前可见的全部应用面板在屏幕上的矩形。
     *
     * 搜索框弹出输入法后，需要把整个面板抬到 IME 上方，这里给输入法代理提供
     * 实测的面板上下边界（包含宿主给面板加的边距），不用猜 dp。
     */
    internal fun allAppsPanelBoundsOnScreen(): Rect? {
        val turbo = turboClass ?: return null
        val recycler = allAppsRecycler()
        var panel: View? = null
        if (recycler != null) {
            var current: View = recycler
            var depth = 0
            while (depth++ < MAX_PARENT_DEPTH) {
                val parent = current.parent as? View ?: break
                if (turbo.isInstance(parent)) {
                    panel = current
                    break
                }
                current = parent
            }
        }
        if (panel == null) panel = lastAllAppsPanel?.get()
        val view = panel ?: return null
        if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) return null
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    /**
     * 让面板容器、列表、以及每个 item 都按同一个目标宽度对齐。
     *
     * item 宽度必须用目标宽度算，不能等 RecyclerView 重新测量后再读 recycler.width —
     * 那一帧列表还没变宽，图标会继续挤在窄宽度里。
     */
    private fun ensureAllAppsLayout(host: View, recycler: View, columns: Int) {
        val target = computeAllAppsTargetWidth(recycler)
        if (target <= 0) return
        val hostParams = host.layoutParams
        if (hostParams != null && hostParams.width != target) {
            hostParams.width = target
            runCatching { host.layoutParams = hostParams }
        }
        forceFillWidth(recycler, host)
        // 已测量就用真实宽度（此时中间层也已铺满），否则用目标宽度兜底。
        val base = if (recycler.width > 0) recycler.width else target
        repositionAllAppsItems(recycler, columns, base)
    }

    /**
     * item 宽度交给 GridLayoutManager 按 span 均分，这里只统一 margin。
     *
     * 之前强制给 item 设固定宽度，会和 Grid 的 span 分配冲突：item 超出自己的
     * span 区域，表现为“图标很紧且第 4 列被裁掉”。用 MATCH_PARENT + 固定 margin
     * 才能保证每列恰好均分、间距一致、永不越界。
     */
    private fun repositionAllAppsItems(recycler: View, columns: Int, panelWidth: Int = 0) {
        val container = recycler as? ViewGroup ?: return
        if (columns < 1) return
        val density = recycler.context?.resources?.displayMetrics?.density ?: 1f
        val margin = (10f * density).roundToInt()
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index) ?: continue
            val lp = child.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
            if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT &&
                lp.leftMargin == margin && lp.rightMargin == margin
            ) {
                continue
            }
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.leftMargin = margin
            lp.rightMargin = margin
            runCatching { child.layoutParams = lp }
        }
    }

    /**
     * 把 recycler 到 host 之间的容器链全部设成铺满。
     *
     * 宿主在面板内部还套了 LinearLayout / FrameLayout，它们若保持固定宽度，
     * RecyclerView 设成 MATCH_PARENT 也只能跟着中间层走 —— 背景变宽了图标区没变。
     */
    private fun forceFillWidth(recycler: View, host: View) {
        var current: View? = recycler
        var depth = 0
        // 只处理 host 内部的中间层：host 自己必须保留算好的目标宽度，
        // 否则面板会被撑满剩余空间（内屏表现为比外屏宽一倍）。
        while (current != null && current !== host && depth++ < 12) {
            val lp = current.layoutParams
            if (lp != null && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                runCatching { current.layoutParams = lp }
            }
            current = current.parent as? View
        }
    }

    /** 宿主可能在 setLayoutManager 之后再把 span 写回默认值，这里直接改现有实例。 */
    private fun forceExistingGridSpan(recycler: View, columns: Int) {
        val lm = runCatching { getLayoutManagerMethod?.invoke(recycler) }.getOrNull() ?: return
        if (gridClass?.isInstance(lm) != true) return
        if (readSpanCount(lm) == columns) return
        val renamed = lm.javaClass.methods.firstOrNull {
            it.name == "Q" && it.parameterCount == 1 && it.parameterTypes[0] == Integer.TYPE
        }
        // 只走官方 setSpanCount；直接改字段会绕过库自己的缓存失效，
        // 那次越界闪退就是这条路径造成的，已经删掉。
        if (renamed != null && runCatching { renamed.invoke(lm, columns) }.isSuccess) {
            invalidateSpanCache(lm)
        }
    }

    /**
     * 把应用面板的 spanCount 钉死为目标列数。
     *
     * 崩溃根因：宿主中途把 spanCount 改小，而我们的 SpanSizeLookup 仍返回 4，
     * GridLayoutManager 按 spanCount 分配的索引数组就会越界。拦下 setSpanCount
     * （R8 改名为 Q(int)）让面板列数恒定，标题才能安全地占满整行。
     */
    private fun lockSpanCount(module: XposedModule, grid: Any, columns: Int) {
        if (spanCountLocked) return
        val gridType = gridClass ?: return
        val setter = gridType.methods.firstOrNull {
            it.returnType == Void.TYPE && it.parameterCount == 1 &&
                it.parameterTypes[0] == Integer.TYPE
        } ?: return
        setter.isAccessible = true
        runCatching {
            module.hook(setter).intercept { chain ->
                val target = chain.thisObject
                if (target == null || !allAppsGrids.contains(target)) {
                    return@intercept chain.proceed()
                }
                val wanted = allAppsGridColumns[target] ?: return@intercept chain.proceed()
                if ((chain.args.getOrNull(0) as? Int) == wanted) {
                    return@intercept chain.proceed()
                }
                chain.proceed(arrayOf<Any?>(wanted))
            }
            spanCountLocked = true
            logWarn(module, "all-apps span count locked via ${setter.name}")
        }.onFailure { logWarn(module, "span count lock failed: ${it.message}") }
    }

    /**
     * 清掉 SpanSizeLookup 的 span 索引缓存。
     *
     * 直接改 spanCount 会绕过 invalidate，缓存里仍按旧列数记录的索引在滚动
     * layoutChunk 时就会越界 —— 表现为“往上滑闪退”。
     */
    private fun invalidateSpanCache(grid: Any) {
        val base = spanBase ?: return
        val getter = runCatching {
            gridClass?.methods?.firstOrNull {
                it.parameterCount == 0 && it.returnType == base
            }?.apply { isAccessible = true }
        }.getOrNull() ?: return
        val lookup = runCatching { getter.invoke(grid) }.getOrNull() ?: return
        base.declaredMethods.asSequence()
            .filter { it.parameterCount == 0 && it.returnType == Void.TYPE }
            .forEach { method -> runCatching { method.isAccessible = true; method.invoke(lookup) } }
    }

    /**
     * 视频工具箱 / 游戏工具箱出现时回退单列。
     *
     * TurboLayout 里 dock 布局和「box 面板」是横向排列的：box 用 WRAP_CONTENT 宽 +
     * `addRule(RIGHT_OF, dockLayout)` 贴在 dock 右边，自身宽度写死
     * （视频工具箱 `vtb_pannel_width_new` = 289dp、游戏工具箱 `gb_gamebox_width_*`），
     * 不会跟着 dock 收缩。两列把 dock 从 72dp 加宽到 132dp 后，box 直接被挤出屏幕，
     * 表现为「视频工具箱显示不完全」。与其逐个面板改宽度，不如在 box 出现时退回单列，
     * 让 TurboLayout 回到原生布局。
     *
     * 两个挂载点：
     * - DexKit 查找调用 `getTargetBox()` 的无参加载入口，通过 `getBoxView()` 取面板；
     * - 按 `(View, FrameLayout.LayoutParams)` 唯一签名定位游戏工具箱添加入口。
     */
    private fun hookBoxPanel(module: XposedModule, turbo: Class<*>) {
        val boxGetter = runCatching { turbo.getMethod("getBoxView") }.getOrNull()
        val loadBox = runCatching {
            System.loadLibrary("dexkit")
            DexKitBridge.create(turbo.classLoader, false).use { bridge ->
                bridge.getClassData(turbo)?.findMethod {
                    matcher {
                        returnType("void")
                        paramTypes()
                        invokeMethods {
                            add {
                                declaredClass(turbo.name)
                                name("getTargetBox")
                                returnType("android.view.View")
                                paramTypes()
                            }
                        }
                    }
                }?.mapNotNull { runCatching { it.getMethodInstance(turbo.classLoader) }.getOrNull() }
                    ?.singleOrNull { !it.isSynthetic }
            }
        }.getOrNull()
        val frameParams = runCatching {
            Class.forName("android.widget.FrameLayout\$LayoutParams", false, turbo.classLoader)
        }.getOrNull()
        val addBox = frameParams?.let {
            turbo.declaredMethods.singleOrNull { method ->
                method.returnType == Void.TYPE && !method.isSynthetic &&
                    method.parameterTypes.contentEquals(arrayOf(View::class.java, it))
            }
        }
        if (loadBox == null && addBox == null) {
            logWarn(module, "box panel entry points unavailable; toolbox fallback disabled")
            return
        }
        listOfNotNull(loadBox, addBox).forEach { method ->
            method.isAccessible = true
            runCatching {
                module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val self = chain.thisObject as? View ?: return@runCatching
                        refreshOrientation(self)
                        val box = if (method === addBox) {
                            chain.args.firstOrNull() as? View
                        } else {
                            boxGetter?.invoke(self) as? View
                        } ?: return@runCatching
                        val isNew = boxPanels.put(self, WeakReference(box))?.get() !== box
                        if (isNew) {
                            log(module, "box panel ${box.javaClass.simpleName} via ${method.name}()")
                            // box 刚 addView 时还没量过宽度，先按「放得下」走两列；
                            // 首次布局完成后按最终几何重新决策一次（窄屏才回退单列）。
                            box.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                                override fun onLayoutChange(
                                    view: View,
                                    left: Int,
                                    top: Int,
                                    right: Int,
                                    bottom: Int,
                                    oldLeft: Int,
                                    oldTop: Int,
                                    oldRight: Int,
                                    oldBottom: Int,
                                ) {
                                    if (view.width <= 0) return
                                    view.removeOnLayoutChangeListener(this)
                                    runCatching {
                                        dockLayoutOf(self, turbo)?.let { apply(module, it, converge = false) }
                                    }
                                }
                            })
                        }
                        dockLayoutOf(self, turbo)?.let { apply(module, it, converge = true) }
                    }.onFailure { logWarn(module, "box panel apply failed: ${it.message}") }
                    result
                }
            }.onFailure { logWarn(module, "box panel hook failed(${method.name}): ${it.message}") }
        }
        log(module, "box panel hooks installed load=${loadBox != null} add=${addBox != null}")
    }

    /** 当前可见的工具箱面板（音频/视频/会议/游戏等功能调整）；没有可见面板时返回 null。 */
    private fun visibleBoxPanel(dock: View): View? {
        val turbo = turboOf(dock) ?: return null
        val box = boxPanels[turbo]?.get() ?: return null
        var current: View? = box
        while (current != null) {
            if (!current.isAttachedToWindow || current.visibility != View.VISIBLE ||
                current.windowVisibility != View.VISIBLE || current.alpha <= 0.01f
            ) return null
            if (current === turbo) return box
            current = current.parent as? View
        }
        return null
    }

    /**
     * 两列的 dock 是否仍放得下当前可见的 box 面板。
     *
     * TurboLayout 把 box 贴在 dock 右边（`addRule(RIGHT_OF, dockLayout)`），dock 加宽
     * 多少，box 就整体右移多少；box 自身宽度写死（视频工具箱
     * `vtb_pannel_width_new` = 289dp、游戏工具箱 `gb_gamebox_width_*`），不会跟着收缩。
     * 因此判据不是「有没有 box」，而是「按 [columns] 列的宽度预测的 box 右边缘会不会
     * 超出 TurboLayout」。外屏比内屏窄，这条只能按实测宽度算，不能写死。
     *
     * 宽度还没量到（box 刚 addView、dock 还没 layout）时返回 true：先按两列走，
     * box 布局完成后 [hookBoxPanel] 里的二次检查会按最终几何再收敛一次。
     */
    private fun boxFitsWithColumns(dock: View, box: View, columns: Int): Boolean {
        val container = turboOf(dock) ?: return true
        val context = dock.context ?: return true
        val target = targetWidth(context, columns)
        if (target <= 0 || dock.width <= 0 || box.width <= 0) return true
        val boxLocation = IntArray(2).also { box.getLocationInWindow(it) }
        val dockLocation = IntArray(2).also { dock.getLocationInWindow(it) }
        val containerLocation = IntArray(2).also { container.getLocationInWindow(it) }
        val available = container.width.takeIf { it > 0 }
            ?: ((dock.resources?.displayMetrics?.widthPixels ?: return true) - containerLocation[0])
        if (available <= 0) return true
        val boxLeft = boxLocation[0] - containerLocation[0]
        val dockLeft = dockLocation[0] - containerLocation[0]
        // 加宽后 box 会被推向远离 dock 的一侧：在左边就继续往左，在右边就继续往右。
        val shift = (target - dock.width).coerceAtLeast(0)
        val boxOnRight = boxLeft + box.width / 2 >= dockLeft + dock.width / 2
        return if (boxOnRight) {
            boxLeft + box.width + shift <= available
        } else {
            boxLeft - shift >= 0
        }
    }

    /** box 面板的列数决策只在结果变化时记一条，避免每次布局都刷日志。 */
    private fun logBoxColumns(module: XposedModule, box: View, dock: View, columns: Int) {
        val key = "columns=$columns dock=${dock.width} box=${box.width}"
        if (boxColumnsDecision == key) return
        boxColumnsDecision = key
        log(module, "box panel ${box.javaClass.simpleName} $key")
    }

    /**
     * 旋转后重新决策列数。
     *
     * 「竖屏开面板 → 转到横屏」这条路径上，宿主不一定会重新 `setLayoutManager`，
     * 那样面板会一直停在单列。这里补一个刷新点：宿主没重写
     * `onConfigurationChanged` 就整段跳过，靠重新布局兜底。
     */
    private fun hookRotation(module: XposedModule, turbo: Class<*>) {
        val method = runCatching { turbo.getDeclaredMethod("onConfigurationChanged", Configuration::class.java) }
            .getOrNull()
            ?: runCatching { turbo.getMethod("onConfigurationChanged", Configuration::class.java) }.getOrNull()
        if (method == null) {
            log(module, "no onConfigurationChanged on TurboLayout; rotation relies on relayout")
            return
        }
        runCatching {
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val self = chain.thisObject as? View ?: return@runCatching
                    refreshOrientation(self)
                    dockLayoutOf(self, turbo)?.let { apply(module, it, converge = true) }
                    log(module, "rotation applied landscape=$landscape panel=$allAppsPanelOpen")
                }.onFailure { logWarn(module, "rotation apply failed: ${it.message}") }
                result
            }
        }.onFailure { logWarn(module, "onConfigurationChanged hook failed: ${it.message}") }
        log(module, "rotation hook installed")
    }

    private fun dockLayoutOf(turboView: View, turbo: Class<*>): View? =
        runCatching { turbo.getMethod("getDockLayout").invoke(turboView) }.getOrNull() as? View

    private fun hookDockConstructors(module: XposedModule, dock: Class<*>) {
        dock.declaredConstructors.forEach { constructor ->
            runCatching {
                constructor.isAccessible = true
                module.hook(constructor).intercept { chain ->
                    val result = chain.proceed()
                    val self = chain.thisObject as? View ?: return@intercept result
                    appliedDocks.add(self)
                    // View.post 在未 attach 时会排进 run queue，等到 addView 后执行，
                    // 那时 parent（TurboLayout）已经可用。
                    self.post { apply(module, self, converge = false) }
                    result
                }
            }.onFailure { logWarn(module, "dock constructor hook failed: ${it.message}") }
        }
    }

    /**
     * 底部「全部应用」图标的选中态回调，是原生唯一的面板开合信号：
     * true = 面板展开，false = 收起。
     */
    private fun hookBottomIconSelected(module: XposedModule, dock: Class<*>) {
        val method = findBottomIconSelectionMethod(dock, module)
        if (method == null) {
            logWarn(module, "bottom icon selection callback unavailable")
            return
        }
        method.isAccessible = true
        log(module, "hooking ${method.declaringClass.name}.${method.name}")
        runCatching {
            module.hook(method).intercept { chain ->
                val selected = chain.args.firstOrNull() as? Boolean ?: return@intercept chain.proceed()
                allAppsPanelOpen = selected
                // 面板刚展开：等这次列表提交后把视图定位到最近应用那一段。
                if (selected) SidebarShortcutController.notifySidebarOpened()
                val self = chain.thisObject as? View
                val result = chain.proceed()
                if (self != null) {
                    appliedDocks.add(self)
                    // 原生会在同一条流程里（例如 J() -> K()）再次写回高度，
                    // 因此除了立即应用，再补一次延迟应用把状态收敛回来。
                    apply(module, self, converge = true)
                    self.postDelayed({ apply(module, self, converge = false) }, CONVERGE_DELAY_MS)
                }
                log(module, "all-apps panel open=$selected")
                result
            }
        }.onFailure { logWarn(module, "bottom icon selection hook failed: ${it.message}") }
    }

    private fun findBottomIconSelectionMethod(dock: Class<*>): Method? {
        // 名字稳定：`SidebarDefaultExpandHook` 也用它同步展开态。
        runCatching {
            dock.getMethod("setBottomIconSelected", Boolean::class.javaPrimitiveType)
        }.getOrNull()?.let { return it }
        // 兜底：宿主自有层次里唯一的 void(boolean)。
        // android.view.* 自带一堆同签名方法，因此遍历到框架类就停。
        val candidates = generateSequence(dock as Class<*>?) { it.superclass }
            .takeWhile { !it.name.startsWith("android.") }
            .flatMap { runCatching { it.declaredMethods.asSequence() }.getOrDefault(emptySequence()) }
            .filter { candidate ->
                !Modifier.isStatic(candidate.modifiers) &&
                    candidate.returnType == Void.TYPE &&
                    candidate.parameterCount == 1 &&
                    candidate.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }
            .toList()
        if (candidates.size != 1) return null
        return candidates.single()
    }

    private fun findBottomIconSelectionMethod(dock: Class<*>, module: XposedModule): Method? =
        findBottomIconSelectionMethod(dock).also {
            if (it == null) {
                val names = runCatching { dock.declaredMethods.map { m -> "${m.name}(${m.parameterTypes.joinToString()})" } }
                    .getOrDefault(emptyList())
                logWarn(module, "no unique void(boolean) on ${dock.name}; candidates=${names.take(12)}")
            }
        }

    // ── 应用 ──────────────────────────────────────────────────────────────────

    private fun apply(module: XposedModule, dock: Any?, converge: Boolean) {
        val view = dock as? View ?: return
        refreshOrientation(view)
        val recycler = findRecyclerView(view) ?: return
        // 先落宽度再定列数：宽度没跟上就退回原生单列。反过来的话，旋转后第一次
        // 呼出会拿到「单列宽度 + 两列图标」（dock 还没挂上 / 原生宽度变了，
        // 宽度那一步会被整片跳过，而列数照切）。
        //
        // 注意宽度**无条件落一次**，不能只在 wanted > 1 时落：竖屏展开全部应用
        // 面板时 wanted 直接就是 1，只在两列分支落宽度的话 dock 会一直停在
        // 394px，表现为「图标回到单列、面板还是两列那么宽」。
        val wanted = desiredColumns(module, view)
        var columns = wanted
        var sizeOk = applyPanelSize(module, view, recycler, columns)
        if (wanted > 1 && !sizeOk) {
            columns = 1
            sizeOk = applyPanelSize(module, view, recycler, 1)
            log(module, "two columns deferred: panel width not applied")
        }
        if (!sizeOk) logWarn(module, "panel width not applied for columns=$columns")
        applyColumnCount(module, recycler, columns)
        if (converge) {
            view.postDelayed({ apply(module, view, converge = false) }, CONVERGE_DELAY_MS)
        }
        // 布局完成后再测一次容量：面板高度是 WRAP_CONTENT，能放几行完全由屏幕
        // 和宿主给的上限决定，只能量，不能按 dp 猜。展开动画约 300ms，因此
        // 600ms 后再量一次 —— 第二次才是稳定值（第一次常常 listH=0）。
        view.post { logCapacity(module, view, recycler, columns) }
        view.postDelayed({ logCapacity(module, view, recycler, columns) }, 600L)
    }

    /**
     * 容量自检：把「面板/列表实际高度 ÷ 单行高度」算成可见行数写进日志。
     *
     * 侧边栏列表高度是 WRAP_CONTENT（见 [applyListHeight]），行数上限来自屏幕可用
     * 高度；用户问「到底能放几个应用」时，这个日志就是实测答案。
     * 单行高度优先量第一个子 View（最准），量不到时按 dock_item_edge + padding 估。
     */
    private fun logCapacity(module: XposedModule, dock: View, recycler: View?, columns: Int) {
        val density = dock.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: return
        val rowFromChild = (recycler as? ViewGroup)?.let { group ->
            var best = 0
            for (index in 0 until group.childCount) {
                best = maxOf(best, group.getChildAt(index)?.height ?: 0)
            }
            best
        } ?: 0
        val row = rowFromChild.takeIf { it > 0 } ?: run {
            val edge = dimension(dock.context, "dock_item_edge", FALLBACK_ITEM_EDGE_DP)
            val padding = dimension(dock.context, "dock_item_padding", FALLBACK_ITEM_PADDING_DP)
            ((edge + padding) * density).roundToInt()
        }
        if (row <= 0) return
        val listHeight = recycler?.height ?: 0
        val panelHeight = dock.height
        val rowsInList = if (listHeight > 0) listHeight / row else 0
        val rowsInPanel = if (panelHeight > 0) panelHeight / row else 0
        val metrics = dock.resources?.displayMetrics
        val parentHeight = (dock.parent as? View)?.height ?: 0
        val children = (recycler as? ViewGroup)?.childCount ?: 0
        log(
            module,
            "capacity columns=$columns row=${row}px listH=${listHeight}px panelH=${panelHeight}px " +
                "parentH=$parentHeight children=$children " +
                "screen=${metrics?.widthPixels}x${metrics?.heightPixels} " +
                "rows=list:$rowsInList panel:$rowsInPanel " +
                "items≈max(list,panel)×columns=${maxOf(rowsInList, rowsInPanel) * columns}",
        )
    }

    /**
     * 当前是否存在可见的工具箱面板（音频/视频/会议/游戏等功能调整）。
     *
     * 必须按「真的挂在屏幕上」判断，不能只看 visibility：侧边栏收起后宿主的
     * 面板缓存会把 box 留在内存里，visibility 仍是 VISIBLE，但窗口已经不可见。
     * 只看 visibility 会让自动展开永远被这个残留面板挡住（外屏视频状态开过一次
     * 工具箱之后，普通侧边栏就再也不自动展开全部应用）。
     */
    internal fun boxPanelVisible(): Boolean = boxPanels.values.any { ref ->
        val box = ref.get() ?: return@any false
        runCatching {
            if (!box.isAttachedToWindow || !box.isShown) return@runCatching false
            if (box.visibility != View.VISIBLE || box.windowVisibility != View.VISIBLE) {
                return@runCatching false
            }
            if (box.alpha <= 0.01f || box.width <= 0) return@runCatching false
            // 侧边栏收起可能只是把整个窗口平移到屏幕外（window 仍 VISIBLE），
            // 还要确认面板真的落在屏幕范围内。
            val location = IntArray(2)
            box.getLocationInWindow(location)
            val screenWidth = box.resources?.displayMetrics?.widthPixels ?: return@runCatching true
            location[0] + box.width > 0 && location[0] < screenWidth
        }.getOrDefault(false)
    }

    /**
     * 当前存活且可见的「全部应用」面板列表；展开后定位滚动要用它。
     *
     * 优先取已经挂到窗口上的那个；刚展开的一瞬间列表可能还没 attach，此时退回
     * 「可见但尚未 attach」的实例——对它设置滚动位置同样有效，宿主 attach 后即生效。
     */
    internal fun allAppsRecycler(): View? {
        val all = allAppsTargets.toList()
        if (all.isEmpty()) return null
        // 面板重建过会留下多个实例：优先「已 attach + 可见 + 有子 View」中面积最大的那个，
        // 避免把滚动下给一个已经离屏的旧列表。
        val shown = all.filter { it.isAttachedToWindow && it.isShown && (it as? ViewGroup)?.childCount ?: 0 > 0 }
        return (shown.ifEmpty {
            all.filter { it.visibility == View.VISIBLE }.ifEmpty { all }
        }).maxByOrNull { it.width * it.height }
    }

    /**
     * 把「全部应用」面板滚到指定位置。
     *
     * 模块与宿主用的是两个 ClassLoader，直接引用 RecyclerView 类型会走到
     * `as? RecyclerView` 的类型不匹配（本 Hook 其余地方也都用反射），因此这里
     * 用宿主实例上的方法反射调用：先 `scrollToPosition`，失败再试
     * `scrollToPositionWithOffset`。
     */
    internal fun scrollPanelTo(position: Int) {
        scrollPanelTo(position, attempt = 0)
    }

    /**
     * @param attempt 重试序号。面板刚展开时列表可能还没有任何子 View，或者宿主在
     *  提交数据后自己 `scrollToPosition(0)`，一次滚动会被覆盖；因此前几次重试
     *  只是把同一个位置再落一遍（幂等），几百毫秒内收敛。
     */
    private fun scrollPanelTo(position: Int, attempt: Int) {
        if (position <= 0) return
        val recycler = allAppsRecycler()
        if (recycler == null) {
            if (attempt < 4) {
                allAppsTargets.firstOrNull()?.postDelayed({ scrollPanelTo(position, attempt + 1) }, 120L)
                    ?: android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed({ scrollPanelTo(position, attempt + 1) }, 150L)
            }
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            val firstVisible = firstVisiblePosition(recycler)
            if (firstVisible >= position - 1) {
                // 已经在目标位置（或更下面），不再打断。
                return@post
            }
            // GridLayoutManager 下 scrollToPositionWithOffset 才是精确落位；先走它，
            // 失败再退回 RecyclerView.scrollToPosition。
            val lm = runCatching { getLayoutManagerMethod?.invoke(recycler) }.getOrNull()
            val viaLayoutManager = runCatching {
                lm?.javaClass?.methods
                    ?.firstOrNull { method ->
                        method.name.startsWith("scrollToPositionWithOffset") &&
                            method.parameterCount == 2 &&
                            method.parameterTypes.all { it == Integer.TYPE }
                    }
                    ?.apply { isAccessible = true }
                    ?.invoke(lm, position, 0)
                true
            }.getOrDefault(false)
            if (!viaLayoutManager) {
                runCatching {
                    recycler.javaClass
                        .getMethod("scrollToPosition", Integer.TYPE)
                        .invoke(recycler, position)
                }
            }
            // 宿主提交数据后常会自己滚回顶部，用「首可见位置」校验后补滚。
            if (attempt < 4) {
                handler.postDelayed({ scrollPanelTo(position, attempt + 1) }, 120L)
            }
        }
    }

    /** 列表首个可见项位置；取不到返回 -1。全部应用面板由 LinearLayoutManager 派生。 */
    private fun firstVisiblePosition(recycler: View): Int {
        val lm = runCatching { getLayoutManagerMethod?.invoke(recycler) }.getOrNull() ?: return -1
        runCatching {
            lm.javaClass.methods
                .firstOrNull { it.name.startsWith("findFirstVisibleItemPosition") && it.parameterCount == 0 }
                ?.apply { isAccessible = true }
                ?.invoke(lm) as? Int
        }.getOrNull()?.let { return it }
        val group = recycler as? ViewGroup ?: return -1
        if (group.childCount == 0) return -1
        val child = group.getChildAt(0) ?: return -1
        return runCatching {
            recycler.javaClass
                .getMethod("getChildAdapterPosition", View::class.java)
                .invoke(recycler, child) as? Int
        }.getOrNull() ?: -1
    }

    /** 列表实际已应用的列数，宽度尚未就绪时不能把目标两列当作已生效。 */
    internal fun currentColumns(recycler: View): Int = appliedColumns[recycler] ?: 1

    /** 展开后的全部应用面板 RecyclerView：祖先是 com.miui.dock.allapps.* 的 View。 */
    private fun isAllAppsRecycler(view: View): Boolean {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth++ < MAX_PARENT_DEPTH) {
            if (parent.javaClass.name.startsWith("com.miui.dock.allapps")) return true
            parent = parent.parent
        }
        return false
    }

    /** 应用面板固定 4 列：内外屏一致，不再提供列数设置。 */
    private fun desiredAllAppsColumns(view: View): Int = ALL_APPS_PANEL_COLUMNS

    /**
     * 面板实际列数，供 SpanSizeLookup 侧裁剪 span 用。
     *
     * 只有「全部应用面板」会被改成 [ALL_APPS_PANEL_COLUMNS] 列，宿主 SidebarShortcut
     * 的跨列 hook 命中同样的面板 lookup，必须以同一列数为上限，否则 layoutChunk 抛越界。
     */
    internal fun allAppsColumns(): Int = ALL_APPS_PANEL_COLUMNS

    /** 全部应用面板当前是否处于展开态（宿主 `setBottomIconSelected(true)` 之后）。 */
    internal fun allAppsPanelOpened(): Boolean = allAppsPanelOpen

    /**
     * 目标列数：默认两列（由 [PREF_ENABLED] 开关控制）。
     *
     * 唯一会让位的情况是竖屏下工具箱（box）面板与加宽后的 dock 横向放不下 ——
     * 判据见 [boxFitsWithColumns]，按实测宽度算，不再「一出现工具箱就退回单列」。
     * 横屏横向空间充足，保持两列。
     */
    private fun desiredColumns(module: XposedModule, dock: View): Int {
        // 全部应用面板展开时不再把侧边栏本体退回单列：那会造成展开瞬间
        // dock 缩短、收起时又变宽，表现为双列间歇失效/来回闪烁。
        if (!ConfigManager.getBoolean(PREF_ENABLED, false)) return 1
        if (!landscape) {
            // 工具箱（视频/游戏/音频）展开时不再一律退回单列：只要两列的 dock 没把
            // box 挤出 TurboLayout 就保持两列（外屏 1168px 放得下，内屏更宽）。
            val box = visibleBoxPanel(dock)
            if (box != null) {
                val fits = boxFitsWithColumns(dock, box, COLUMN_COUNT)
                logBoxColumns(module, box, dock, if (fits) COLUMN_COUNT else 1)
                if (!fits) return 1
            }
        }
        return COLUMN_COUNT
    }

    /**
     * 给刚装上的 GridLayoutManager 挂一个 SpanSizeLookup：
     * 两列时让分割线（以及未配置速记旁图标时的速记）占满整行。
     *
     * 宿主把 `SpanSizeLookup` 重命名成 `GridLayoutManager$c`、`getSpanSize` 改成
     * `f(int)`、`setSpanSizeLookup` 改成 `R(GridLayoutManager$c)`，所以全部按签名
     * 反查；默认实现 `GridLayoutManager$a` 可以直接 new 出来，再 hook 它的
     * `getSpanSize`，按实例身份分流（其它 GridLayoutManager 不受影响）。
     */
    /** SpanSizeLookup 的基类/默认实现/取值方法/setter，只解析一次。 */
    private var spanBase: Class<*>? = null
    private var spanDefault: Class<*>? = null
    private var spanGetter: Method? = null
    private var spanSetter: Method? = null

    private fun resolveSpanTypes(module: XposedModule): Boolean {
        if (spanGetter != null && spanSetter != null) return true
        val gridType = gridClass ?: return false
        val base = gridType.declaredClasses.firstOrNull { type ->
            Modifier.isAbstract(type.modifiers) && type.declaredMethods.any { method ->
                Modifier.isAbstract(method.modifiers) && method.returnType == Int::class.javaPrimitiveType &&
                    method.parameterCount == 1 && method.parameterTypes[0] == Int::class.javaPrimitiveType
            }
        }
        val defaultType = gridType.declaredClasses.firstOrNull { type ->
            type.superclass == base && !Modifier.isAbstract(type.modifiers) &&
                runCatching { type.getConstructor() }.isSuccess
        }
        val getSpanSize = defaultType?.declaredMethods?.singleOrNull { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType && method.parameterCount == 1 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        val setter = gridType.methods.firstOrNull { method ->
            method.returnType == Void.TYPE && method.parameterCount == 1 && method.parameterTypes[0] == base
        }
        if (base == null || defaultType == null || getSpanSize == null || setter == null) {
            logWarn(module, "span lookup wiring unavailable; dividers stay in one cell")
            return false
        }
        spanBase = base
        spanDefault = defaultType
        spanGetter = getSpanSize
        spanSetter = setter
        return true
    }

    private fun ensureSpanHook(module: XposedModule): Boolean {
        if (!resolveSpanTypes(module)) return false
        if (spanLookupInstalled) return true
        val getSpanSize = spanGetter ?: return false
        getSpanSize.isAccessible = true
        runCatching {
            module.hook(getSpanSize).intercept { chain ->
                val columnsNow = spanLookupColumns[chain.thisObject] ?: 1
                if (columnsNow <= 1) return@intercept chain.proceed()
                val position = chain.args.firstOrNull() as? Int ?: return@intercept chain.proceed()
                val allAppsAdapter = allAppsSpanLookups[chain.thisObject]
                if (allAppsAdapter != null) {
                    // span 绝不能超过当前真实 spanCount，否则 GridLayoutManager
                    // 会按 spanCount 分配的索引数组越界（ArrayIndexOutOfBounds）。
                    val grid = allAppsGridByLookup[chain.thisObject]
                    val live = grid?.let { readSpanCount(it) }?.takeIf { it > 0 } ?: columnsNow
                    val span = allAppsSpanFor(allAppsAdapter, position, live)
                    return@intercept span.coerceIn(1, live)
                }
                SidebarDockState.spanFor(position, columnsNow)
            }
        }.onFailure { logWarn(module, "span lookup hook failed: ${it.message}") }
        spanLookupInstalled = true
        log(module, "span lookup hooked ${spanDefault?.name}.${getSpanSize.name}")
        return true
    }

    private fun installSpanLookup(module: XposedModule, grid: Any, columns: Int) {
        if (!ensureSpanHook(module)) return
        val instance = runCatching { spanDefault?.getConstructor()?.newInstance() }.getOrNull() ?: return
        spanLookupColumns[instance] = columns
        runCatching {
            spanSetter?.isAccessible = true
            spanSetter?.invoke(grid, instance)
        }.onFailure { logWarn(module, "setSpanSizeLookup failed: ${it.message}") }
    }

    /**
     * 应用面板的 SpanSizeLookup。
     *
     * 目前停用：宿主的 GridLayoutManager 内部索引数组按它自己的 spanCount 分配，
     * 只要我们的 lookup 返回的 span 与它不一致（宿主会中途改列数），滚动
     * layoutChunk 时就会 ArrayIndexOutOfBounds 闪退。改用默认均分（每项占一格），
     * 稳定之后再想标题满行的其它做法。
     */
    private fun installAllAppsSpanLookup(module: XposedModule, grid: Any, recycler: View, columns: Int) {
        // 满行（标题/分割线）由 SidebarShortcutController 的 span hook 负责：
        // 它按 titleModelType/dividerModel 精确判断，且只 hook 宿主自己的
        // SpanSizeLookup，不会出现 span 超过 spanCount 的越界。
        // 这里再装一套会与之叠加、互相覆盖，之前的滚动闪退就是这么来的。
        return
    }

    @Suppress("unused")
    private fun installAllAppsSpanLookupLegacy(module: XposedModule, grid: Any, recycler: View, columns: Int) {
        if (!ensureSpanHook(module)) return
        val adapter = runCatching { getAdapterMethod?.invoke(recycler) }.getOrNull() ?: return
        val instance = runCatching { spanDefault?.getConstructor()?.newInstance() }.getOrNull() ?: return
        spanLookupColumns[instance] = columns
        allAppsSpanLookups[instance] = adapter
        allAppsSpanRecyclers[adapter] = recycler
        allAppsGridByLookup[instance] = grid
        allAppsGrids.add(grid)
        allAppsGridColumns[grid] = columns
        runCatching {
            spanSetter?.isAccessible = true
            spanSetter?.invoke(grid, instance)
            logWarn(module, "all-apps span lookup installed columns=$columns adapter=${adapter.javaClass.simpleName}")
        }.onFailure { logWarn(module, "all-apps span lookup failed: ${it.message}") }
    }

    /** 保存宿主原本的 SpanSizeLookup 和列数，供后面继承它的“满行”规则。 */
    private fun captureOriginalSpanLookup(recycler: View, originalLm: Any?) {
        if (originalLm == null) return
        val base = spanBase ?: return
        val getter = runCatching {
            gridClass?.methods?.firstOrNull {
                it.parameterCount == 0 && it.returnType == base
            }?.apply { isAccessible = true }
        }.getOrNull() ?: return
        val lookup = runCatching { getter.invoke(originalLm) }.getOrNull() ?: return
        val columns = readSpanCount(originalLm).takeIf { it > 0 } ?: return
        allAppsOriginalLookups[recycler] = lookup to columns
    }

    /**
     * 某个位置应占几列。
     *
     * 实测面板模型分布：Title=3（分类标题）、b=2（分割线/分组）、
     * Shortcut=11（快捷功能）、App=168（图标）。
     * 标题和分割线必须占满整行，否则分割线会被压成一格宽而“消失”；
     * 快捷功能和应用各占一格。
     *
     * 判据：类名含 Shortcut/App 的永远单格；其余按「该类型实例数很少」
     * 认定为标题/分割线并占满整行。
     */
    private fun allAppsSpanFor(adapter: Any, position: Int, columns: Int): Int {
        val list = allAppsListOf(adapter) ?: return 1
        val item = list.getOrNull(position) ?: return 1
        if (!isFullRowModel(adapter, list, item)) return 1
        // 必须保证 spanIndex + span <= columns，否则 GridLayoutManager
        // 用它按 spanCount 分配的索引数组会越界（滚动时闪退）。
        // 只有正好落在行首（spanIndex == 0）的标题/分割线才占满整行。
        return if (spanIndexAt(adapter, list, position, columns) == 0) columns else 1
    }

    /** 该模型是否为标题/分割线：类名带 App/Shortcut 的永远不是，其余看实例数。 */
    private fun isFullRowModel(adapter: Any, list: List<*>, item: Any): Boolean {
        val name = item.javaClass.simpleName
        if (name.contains("Shortcut", ignoreCase = true) ||
            name.contains("App", ignoreCase = true)
        ) {
            return false
        }
        val counts = allAppsTypeCounts(adapter, list) ?: return false
        val count = counts[name] ?: return false
        return count <= TITLE_MAX_INSTANCES
    }

    /**
     * 按「标题占满整行、其余一格」的规则，算出该 position 的行内起始列。
     *
     * 与 GridLayoutManager 的 SpanSizeLookup 计算方式一致：把前面所有 item
     * 的 span 累加后对列数取模。
     */
    private fun spanIndexAt(adapter: Any, list: List<*>, position: Int, columns: Int): Int {
        var index = 0
        for (i in 0 until position) {
            val current = list.getOrNull(i)
            val fullRow = current != null && isFullRowModel(adapter, list, current)
            // 与实际返回的 span 保持一致：满行项只有在行首才真正占满。
            val span = if (fullRow && index == 0) columns else 1
            index = (index + span) % columns
        }
        return index
    }

    /** 面板 adapter 持有的数据列表。 */
    private fun allAppsListOf(adapter: Any): List<*>? = runCatching {
        generateSequence(adapter.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull { List::class.java.isAssignableFrom(it.type) }
            ?.let { field ->
                field.isAccessible = true
                field.get(adapter) as? List<*>
            }
    }.getOrNull()

    /** 各模型类型的实例数；列表引用变化时重算。 */
    private fun allAppsTypeCounts(adapter: Any, list: List<*>): Map<String, Int>? {
        val cached = allAppsCounts[adapter]
        if (cached != null && cached.first === list) return cached.second
        val counts = runCatching {
            list.filterNotNull().groupingBy { it.javaClass.simpleName }.eachCount()
        }.getOrNull() ?: return null
        allAppsCounts[adapter] = list to counts
        return counts
    }

    /** 诊断：打印面板列表里实际出现的模型类型和数量，用于确认标题类。 */
    private fun logAllAppsTypes(module: XposedModule, recycler: View) {
        val adapter = runCatching { getAdapterMethod?.invoke(recycler) }.getOrNull() ?: return
        val list = runCatching {
            generateSequence(adapter.javaClass as Class<*>?) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { List::class.java.isAssignableFrom(it.type) }
                ?.let { field ->
                    field.isAccessible = true
                    field.get(adapter) as? List<*>
                }
        }.getOrNull() ?: return
        val counts = list.filterNotNull().groupingBy { it.javaClass.simpleName }.eachCount()
        logWarn(module, "all-apps types=$counts")
    }

    private fun applyColumnCount(module: XposedModule, recycler: View, columns: Int) {
        val tracked = appliedColumns[recycler]
        if (tracked == columns) return
        // 从没动过又要回到单列：保持原生 LinearLayoutManager，不做无谓替换。
        if (tracked == null && columns == 1) return
        val next = if (columns > 1) {
            buildGrid(recycler.context, columns)
        } else {
            buildLinear(recycler.context) ?: buildGrid(recycler.context, 1)
        }
        if (next == null) {
            logWarn(module, "layout manager build failed for columns=$columns")
            return
        }
        val method = setLayoutManagerMethod
        if (method == null) {
            logWarn(module, "setLayoutManager unresolved; cannot change columns")
            return
        }
        val ok = runCatching {
            selfSetting.set(true)
            method.isAccessible = true
            method.invoke(recycler, next)
        }.onFailure { logWarn(module, "setLayoutManager failed: ${it.message}") }.isSuccess
        selfSetting.set(false)
        if (ok) {
            appliedColumns[recycler] = columns
            if (gridClass?.isInstance(next) == true) installSpanLookup(module, next, columns)
            val current = runCatching { getLayoutManagerMethod?.invoke(recycler)?.javaClass?.name }.getOrNull()
            log(module, "columns=$columns applied via re-apply; lm=$current")
        }
    }

    private fun refreshOrientation(view: View) {
        val config = runCatching { view.resources?.configuration }.getOrNull() ?: return
        landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    /**
     * 面板尺寸：dock 及其同宽兄弟 View 一起加宽/还原，高度同步切换。
     *
     * @return 宽度是否已经按 [columns] 落到 dock 上。调用方要据此决定列数 ——
     *         宽度没跟上却切了列数，就是两列图标挤在单列宽的面板里。
     */
    private fun applyPanelSize(module: XposedModule, dock: View, recycler: View?, columns: Int): Boolean {
        val context = dock.context ?: return false
        val wide = targetWidth(context, COLUMN_COUNT)
        val base = nativeWidthOf(dock, wide)
        val dockParams = dock.layoutParams
        if (base <= 0 || wide <= 0 || dockParams == null) return false
        val target = if (columns > 1) wide else base

        // 只记录原生高度：此刻若已是 WRAP_CONTENT 说明两列正在生效，不能记成原生值。
        if (dockParams.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            nativeHeights[dock] ?: run { nativeHeights[dock] = dockParams.height }
        }
        val wantedHeight = if (columns > 1) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            nativeHeights[dock]?.takeIf { it > 0 }
        }
        applyListHeight(module, recycler, columns)

        // dock 自己**无条件**改：宿主旋转后第一次呼出时它可能还没挂到 TurboLayout 上
        // （`dock.parent == null`），只遍历兄弟节点会把宽度整片跳过，
        // 而列数已经切到两列 —— 这就是「单列宽度 + 两列图标」。
        var applied = dockParams.width == target
        if (!applied) {
            dockParams.width = target
            applied = runCatching { dock.layoutParams = dockParams }.isSuccess
            if (!applied) logWarn(module, "panel width apply failed (target=$target)")
        }
        if (wantedHeight != null && dockParams.height != wantedHeight) {
            dockParams.height = wantedHeight
            runCatching { dock.layoutParams = dockParams }
                .onFailure { logWarn(module, "panel height apply failed: ${it.message}") }
        }
        appliedWidths[dock] = target

        val container = dock.parent as? ViewGroup
        var siblings = 0
        if (container != null) {
            for (index in 0 until container.childCount) {
                val child = container.getChildAt(index) ?: continue
                if (child === dock) continue
                val params = child.layoutParams ?: continue
                val current = params.width
                // 只动「宽度跟 dock 原生宽度一致」或「我们之前已经动过」的兄弟节点，
                // 免得把 box 面板之类写死宽度的东西一起改掉。
                if (current != base && current != wide && current != appliedWidths[child]) continue
                if (current == target) continue
                params.width = target
                appliedWidths[child] = target
                runCatching { child.layoutParams = params }
                    .onSuccess { siblings++ }
                    .onFailure { logWarn(module, "panel size apply failed: ${it.message}") }
            }
            applyTurboWidthField(container, base, target)
        }
        log(
            module,
            "panel size columns=$columns base=${base}px target=${target}px " +
                "dockWidth=${dock.layoutParams?.width} siblings=$siblings container=${container != null}",
        )
        return applied
    }

    /**
     * 列表高度：原生按「图标数 × 60 + 72」写死成 px，两列后行数减半，
     * 不改成自适应就会在面板底部留出一片空白。
     */
    private fun applyListHeight(module: XposedModule, recycler: View?, columns: Int) {
        val view = recycler ?: return
        val params = view.layoutParams ?: return
        if (columns > 1) {
            if (params.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                nativeListHeights[view] ?: run { nativeListHeights[view] = params.height }
                params.height = ViewGroup.LayoutParams.WRAP_CONTENT
                runCatching { view.layoutParams = params }
                    .onFailure { logWarn(module, "list height apply failed: ${it.message}") }
            }
            return
        }
        val native = nativeListHeights[view]?.takeIf { it > 0 } ?: return
        if (params.height == native) return
        params.height = native
        runCatching { view.layoutParams = params }
            .onFailure { logWarn(module, "list height restore failed: ${it.message}") }
    }

    /**
     * TurboLayout 用同一个 int 字段（`dock_panel_width`）推导侧边栏宽度，它同时
     * 决定 `getDockContainerWidth()` 等一系列位置计算 —— 收起动画的位移量就是按
     * 它算的。只改布局参数会让收起时只位移 72dp，加宽后的面板退不干净。
     */
    private fun applyTurboWidthField(container: ViewGroup, base: Int, target: Int) {
        // 回退单列时也要写回：`h` 只在这里被改过，留在加宽值上会让
        // getDockContainerWidth()/getContainerWidth() 继续按 132dp 排布 box 面板。
        val field = turboWidthField ?: if (turboWidthFieldSearched) null else {
            findWidthField(container.javaClass, container, base).also {
                turboWidthField = it
                turboWidthFieldSearched = true
            }
        } ?: return
        runCatching {
            field.isAccessible = true
            field.set(container, target)
        }
    }

    // ── 视图定位 ──────────────────────────────────────────────────────────────

    /** 该 RecyclerView 是否侧边栏列表：父链上能摸到 TurboLayout。 */
    private fun isDockRecycler(view: View): Boolean {
        val turbo = turboClass ?: return false
        var parent = view.parent
        var depth = 0
        while (parent is View && depth++ < MAX_PARENT_DEPTH) {
            if (turbo.isInstance(parent)) return true
            parent = parent.parent
        }
        return false
    }

    /** 侧边栏列表的宿主容器：TurboLayout 的直接子 View。 */
    private fun dockOf(recycler: View): View? {
        val turbo = turboClass ?: return recycler.parent as? View
        var current: View = recycler
        var depth = 0
        while (depth++ < MAX_PARENT_DEPTH) {
            val parent = current.parent as? View ?: return null
            if (turbo.isInstance(parent)) return current
            current = parent
        }
        return null
    }

    /** 从任意子 View 往上找到 TurboLayout 实例。 */
    private fun turboOf(view: View): View? {
        val turbo = turboClass ?: return null
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < MAX_PARENT_DEPTH) {
            if (turbo.isInstance(current)) return current
            current = current.parent as? View
        }
        return null
    }

    /** 在 DockLayout 的子树里找 RecyclerView（宿主字段名不可靠，直接遍历）。 */
    private fun findRecyclerView(dock: View): View? {
        if (isRecyclerView(dock.javaClass)) return dock
        if (dock !is ViewGroup) return null
        for (index in 0 until dock.childCount) {
            val child = dock.getChildAt(index) ?: continue
            if (isRecyclerView(child.javaClass)) return child
        }
        for (index in 0 until dock.childCount) {
            val child = dock.getChildAt(index) ?: continue
            findRecyclerView(child)?.let { return it }
        }
        return null
    }

    private fun findDockLayoutClass(turboClass: Class<*>): Class<*>? {
        runCatching { turboClass.getMethod("getDockLayout") }.getOrNull()?.returnType?.let { return it }
        // 兜底：TurboLayout 字段里唯一的 ViewGroup 子类，且其子树里有 RecyclerView。
        return allFields(turboClass).map { it.type }.firstOrNull { type ->
            !type.isPrimitive &&
                isAssignableTo(type, "android.view.ViewGroup") &&
                allFields(type).any { isRecyclerView(it.type) }
        }
    }

    private fun findDockLayout(wrapper: Any?, turboClass: Class<*>): Any? {
        val owner = wrapper ?: return null
        val turbo = owner.javaClass.declaredFields.firstNotNullOfOrNull { field ->
            runCatching {
                field.isAccessible = true
                field.get(owner)?.takeIf { turboClass.isInstance(it) }
            }.getOrNull()
        } ?: return null
        return runCatching { turboClass.getMethod("getDockLayout").invoke(turbo) }.getOrNull()
    }

    // ── 反射助手 ──────────────────────────────────────────────────────────────

    /**
     * `RecyclerView$LayoutManager` 在安全服务里被 R8 重命名成 `RecyclerView$n` 之类，
     * 但 `LinearLayoutManager` 的直接父类永远是它，按父类反查即可，不猜名字。
     */
    private fun resolveLayoutManagerClass(loader: ClassLoader): Class<*>? {
        runCatching { Class.forName(LAYOUT_MANAGER_CLASS, false, loader) }.getOrNull()?.let { return it }
        val byLinear = linearClass?.superclass?.takeIf { it.name != RECYCLER_VIEW_CLASS && it.name != "java.lang.Object" }
        if (byLinear != null) return byLinear
        return gridClass?.superclass?.superclass?.takeIf { it.name != RECYCLER_VIEW_CLASS && it.name != "java.lang.Object" }
    }

    private fun buildGrid(context: Context, columns: Int): Any? =
        runCatching { gridCtor?.newInstance(context, columns) }
            .onFailure { Log.w(TAG, "GridLayoutManager(${columns}) ctor failed: ${it.message}") }
            .getOrNull()

    private fun buildLinear(context: Context): Any? =
        runCatching { linearCtor?.newInstance(context) }
            .onFailure { Log.w(TAG, "LinearLayoutManager ctor failed: ${it.message}") }
            .getOrNull()

    /**
     * 只在容器类自身声明的字段里找宽度为 [value] 的 int 字段。
     * 不往框架父类里找：`View` 有大量 int 字段，撞值会把无关字段改坏。
     */
    private fun findWidthField(type: Class<*>, instance: Any, value: Int): Field? =
        type.declaredFields.filter { field ->
            field.type == Int::class.javaPrimitiveType
        }.let { candidates ->
            candidates.singleOrNull { field ->
                runCatching {
                    field.isAccessible = true
                    field.getInt(instance) == value
                }.getOrDefault(false)
            }
        }

    private fun allFields(type: Class<*>): Sequence<Field> = sequence {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            current.declaredFields.forEach { yield(it) }
            current = current.superclass
        }
    }

    private fun isRecyclerView(type: Class<*>): Boolean = isAssignableTo(type, RECYCLER_VIEW_CLASS)

    private fun isAssignableTo(type: Class<*>, ancestor: String): Boolean {
        var current: Class<*>? = type
        while (current != null) {
            if (current.name == ancestor) return true
            current = current.superclass
        }
        return false
    }

    // ── 尺寸计算 ──────────────────────────────────────────────────────────────

    /** 记录并返回原生单列宽度（px）。只记录一次，且只在看到真实像素值时记录。 */
    private fun nativeWidthOf(dock: View, wide: Int): Int {
        nativeDockWidths[dock]?.takeIf { it > 0 }?.let { return it }
        val width = dock.layoutParams?.width ?: 0
        // 我们自己写进去的宽度（以及两列的目标宽度）都不是原生值，不能记。
        if (width > 0 && width != wide && width != appliedWidths[dock]) {
            nativeDockWidths[dock] = width
            return width
        }
        // 实例尚未提供原生宽度时等待下一次布局，不能借用旋转前其它 dock 的值。
        return 0
    }

    /**
     * 宽度现在能不能落下去。
     *
     * 列数切换**必须**先过这一关：拿不到原生宽度（dock 还没 inflate 完、布局参数
     * 尚不可用）时就把两列塞进单列宽的面板，就是「旋转后第一次呼出挤成一团」。
     */
    private fun canWiden(dock: View): Boolean {
        val wide = dock.context?.let { targetWidth(it, COLUMN_COUNT) } ?: 0
        if (wide <= 0) return false
        if (dock.layoutParams == null) return false
        return nativeWidthOf(dock, wide) > 0
    }

    /**
     * 目标面板宽度：`列数 × dock_item_edge + (列数 + 1) × dock_item_padding`。
     * 单列时正好等于原生 `dock_panel_width`（48 + 12 × 2 = 72dp）。
     * 资源按名字读取，避免依赖可能漂移的资源 id。
     */
    private fun targetWidth(context: Context, columns: Int): Int {
        val metrics = context.resources?.displayMetrics ?: return 0
        val density = metrics.density.takeIf { it > 0f } ?: return 0
        val edge = dimension(context, "dock_item_edge", FALLBACK_ITEM_EDGE_DP)
        val padding = dimension(context, "dock_item_padding", FALLBACK_ITEM_PADDING_DP)
        return ((columns * edge + (columns + 1) * padding) * density).roundToInt()
    }

    private fun dimension(context: Context, name: String, fallbackDp: Float): Float {
        val resources = context.resources ?: return fallbackDp
        val id = runCatching { resources.getIdentifier(name, "dimen", context.packageName) }.getOrDefault(0)
        if (id == 0) return fallbackDp
        return runCatching { resources.getDimension(id) / resources.displayMetrics.density }.getOrDefault(fallbackDp)
    }

    private fun isUiProcess(packageName: String, processName: String): Boolean {
        if (processName.isEmpty()) return true
        return processName == packageName || processName == "$packageName:ui"
    }
}
