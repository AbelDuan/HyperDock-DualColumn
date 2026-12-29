package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import io.github.z1812.hyperdock.xposed.LogUtil as Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.quicklaunch.QuickLaunchFormat
import io.github.z1812.hyperdock.systemtile.SystemTileCatalogProtocol
import io.github.z1812.hyperdock.systemtile.SystemTileSpecs
import io.github.z1812.hyperdock.utils.IconNormalizer
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.HashSet
import java.util.WeakHashMap
import java.util.Locale
import java.util.concurrent.Executors
import org.luckypray.dexkit.DexKitBridge

/**
 * 快捷方式栏目注入。
 *
 * 在全部应用面板（侧边栏）顶部注入一条“快捷方式”栏目：一个 [Model.Title] 头 + 若干 [Model.Shortcut]。
 * 注入点优先选择全部应用 ViewModel 的 StateFlow setter，
 * 在列表发射前把自定义条目拼到列表最前面。这样 adapter 与 SpanSizeLookup
 * 读取的是同一份数据，不会因 adapter 侧二次注入造成栏目错位。
 *
 * 快捷方式数据来自模块侧白名单（PrefKeys.SHORTCUTS_ADDED），由本 Hook 侧做 id -> 展示名 映射，
 * 并复用原生 QuickInfo / Model.Shortcut 结构。点击动作由原生 ShortcutViewHolder 依据
 * QuickInfo 的 packageName/className/type 决定：第三方条目携带真实 TileService 组件，
 * 由原生点击逻辑继续处理；系统开关保留 SystemUI 归属，避免伪造应用组件。
 */
/**
 * Implementation controller for the sidebar shortcut feature.
 *
 * Registration is intentionally kept in [SidebarShortcutHook]; this object only
 * owns discovery, model injection and UI binding so the public Hook entry point
 * stays small and stable across SecurityCenter versions.
 */
internal object SidebarShortcutController {
    private const val TAG = "HyperDock[SidebarShortcut]"
    private const val SECTION_ALL_APPS = SidebarSectionConfig.ALL_APPS
    private const val SECTION_NATIVE_QUICK_FUNCTIONS = SidebarSectionConfig.NATIVE_QUICK_FUNCTIONS
    private const val CUSTOM_SHORTCUTS = SidebarSectionConfig.SHORTCUTS
    private const val CUSTOM_QUICK_ACTIONS = SidebarSectionConfig.QUICK_ACTIONS

    // 下面的类均在 prepare() 中按方法/字段签名从当前 APK dex 自动发现。

    /** 注入标题的哨兵 textRes。原生标题一定使用有效资源 id，-1 不会与之冲突。 */
    private const val TITLE_SENTINEL = -1
    // 有效框架资源作为独立身份，避免宿主 DiffUtil 配对到原生标题。
    private const val SHORTCUTS_TITLE_ID = android.R.string.copy
    private const val QUICK_ACTIONS_TITLE_ID = android.R.string.paste

    /** 注入快捷方式的 QuickInfo id 前缀，避免与原生快捷方式 id 冲突。 */
    private const val ID_PREFIX = "hyperdock::"

    /** 条目类别，只在「点击后是否收起侧边栏」的分流里用。 */
    private const val CATEGORY_APP = "app"
    private const val CATEGORY_SHORTCUT = "shortcut"
    private const val CATEGORY_QUICK_LAUNCH = "quick_launch"

    /**
     * 图标归一化后的画布边长（px）。
     *
     * 远大于控件实际尺寸（46dp 去掉 8dp padding 后约 30dp）—— 留足余量让
     * `ScaleType.FIT_CENTER` 往下缩，而不是往上放。详见 [IconNormalizer]。
     */
    private const val ICON_CANVAS_SIZE = 256

    /**
     * 快速启动里应用图标的圆角半径（占图标边长比例）。
     *
     * MIUI 会给应用图标套一个圆角容器，而静态（非自适应）图标本身是满幅方图，
     * 不切就是"方形、没有圆角"。0.2 是安全上限 —— 用了遮罩的自适应图标不受影响，
     * 理由见 [IconNormalizer] 的圆角裁切说明。
     */
    private const val QUICK_LAUNCH_ICON_CORNER_PERCENT = 0.2f

    /**
     * 快速启动里应用图标的四周留白比例（占边长）。
     *
     * 归一化会把内容放大到铺满画布，再按宿主原生尺寸显示 —— 相当于顶满单元格，
     * 视觉上比原生快捷功能大一整圈：原生应用图标用的是自适应图标，108dp 画布里
     * 只画约 72dp（含遮罩安全区），本身就带一圈内边距。这里补回这层留白。
     *
     * 0 = 顶满，0.4 = 内容只剩 60%。太大圆角会显得孤立，超过 0.15 就没有原生味了。
     */
    private const val QUICK_LAUNCH_ICON_INSET_PERCENT = 0.08f

    /** 模块内置 drawable 的资源名，经 createPackageContext 跨进程按名取用。 */
    private const val HYPER_ISLAND_ICON_RES = "ic_focus_ticker_screen_recorder"

    /** URL 快速启动条目的兜底图标。 */
    private const val URL_ICON_RES = "ic_quick_launch_url"

    /** 系统磁贴 drawable 的查找顺序：先 SystemUI 自带磁贴图标，再框架通用图标。 */
    private val DRAWABLE_PACKAGES = arrayOf("com.android.systemui", "android")

    /**
     * 系统磁贴文案表，同时充当"哪些系统磁贴可以注入"的判定依据。
     *
     * 目录就绪时用 [SystemTileCatalogStore] 的合并结果：它只保留**本机确实支持**的
     * 磁贴（SystemUI 侧用 `createTile` + `isAvailable()` 逐个筛过），所以本机没有的
     * 功能既不会出现在选择器里，也不会在侧边栏留下点了没反应的僵尸条目。
     * 目录未就绪时回退内置表，行为与引入目录前完全一致。
     */
    private val SYSTEM_LABELS
        get() = SystemTileCatalogStore.labelsOrNull() ?: SidebarShortcutCatalog.systemLabels

    private val tileLabelCache = HashMap<String, String>()
    private val tileState = HashMap<String, Boolean>()
    private val toggleableTiles = HashSet<String>()
    private val tileViews = HashMap<String, ImageView>()
    private val queriedStates = HashSet<String>()
    private val originalIconBounds = java.util.WeakHashMap<ImageView, IntArray>()

    /**
     * 归一化结果缓存。
     *
     * [IconNormalizer] 每次都要把 drawable 铺到 512×512 再逐像素量边界，而侧边栏
     * 跑在 SystemUI 进程里、条目还会被反复绑定。同一 drawable 实例（由
     * [SystemTileCatalogStore] 的 iconCache 保证复用）只算一次即可。key 用弱引用，
     * source 被回收时缓存自动失效。
     */
    /**
     * 归一化结果缓存：`source 实例 → (处理参数 → 结果)`。
     *
     * 内层按参数再分一层：同一个 drawable 实例在两条链路上要求不同的处理
     * （磁贴剔白底、应用图标切圆角），只按 source 缓存会把先到的那份串给另一个。
     */
    private val normalizedIconCache = java.util.WeakHashMap<Drawable, MutableMap<String, Drawable>>()
    private val quickIconCache = LruCache<String, Drawable>(64)
    private val quickIconLock = Any()
    private val pendingQuickIcons = HashSet<String>()
    private val quickIconBindings = WeakHashMap<ImageView, String>()
    private val quickIconExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "hyperdock-quick-icons").apply { isDaemon = true }
    }
    private val iconHandler = Handler(Looper.getMainLooper())
    private var quickIconGeneration = 0L
    @Volatile private var stateReceiverInstalled = false
    /** 记录本 Hook 创建的标题对象，避免使用无效 textRes 作为识别标记。 */
    private val injectedTitles = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    // ── 反射缓存 ──────────────────────────────────────────────────────────────
    private var adapterMethod: Method? = null
    private var adapterModelsField: Field? = null
    private var stateFlowSetMethods: List<Method> = emptyList()
    @Volatile private var stateFlowMethod: Method? = null
    @Volatile private var stateFlowInstance: Any? = null
    @Volatile private var adapterInstance: Any? = null
    @Volatile private var configListenerRegistered = false
    private var titleBindMethod: Method? = null
    private var shortcutBindMethod: Method? = null
    private var genericBindMethod: Method? = null
    private var adapterBindMethods: List<Method> = emptyList()
    private var shortcutClickMethod: Method? = null
    private var clickDispatchMethod: Method? = null
    private var shortcutCtor: Constructor<*>? = null
    private var titleCtor: Constructor<*>? = null
    private var quickInfoCtor: Constructor<*>? = null
    private var quickInfoStringFields: List<Field> = emptyList()
    private var quickInfoTypeField: Field? = null
    private var quickInfoTypeClass: Class<*>? = null
    private var shortcutQuickInfoField: Field? = null
    private var editStateNone: Any? = null
    private var titleIntField: Field? = null
    private var titleStringField: Field? = null
    private var holderTextViewField: Field? = null
    private var shortcutIconViewField: Field? = null
    private var shortcutModelField: Field? = null
    private var holderCurrentModelField: Field? = null
    private var discoveredClasses: List<Class<*>>? = null
    private var modelItemType: Class<*>? = null
    private var spanSizeMethods: List<Method> = emptyList()
    @Volatile private var injectedPrefixSize = 0
    @Volatile private var stateFlowSynchronized = false
    @Volatile private var officialItemCount = 0
    @Volatile private var injectedTail: List<Any> = emptyList()
    @Volatile private var activeAdapterModels: List<Any> = emptyList()
    /** 当前生效的 SpanSizeLookup 实例。 */
    @Volatile private var activeSpanLookup: Any? = null
    private var modelRootType: Class<*>? = null
    private var titleModelType: Class<*>? = null
    private var shortcutModelType: Class<*>? = null
    private var dividerModel: Any? = null
    private var prepareRetryCount = 0
    private var prepareRetryScheduled = false
    private var lastPrepareFailure: String? = null
    private var preparePermanentlyFailed = false
    private var injectionLogged = false
    @Volatile private var cachedNativeModels: List<Any>? = null
    // 宿主会把上次提交给它的列表原样传回来。若每次都 new 一个列表，
    // ListAdapter 的实例短路失效、DiffUtil 反复重绑，表现为“点击添加闪一下就没了”。
    @Volatile private var configGeneration = 0

    /** 定位开关：true 时完全跳过自定义快捷方式注入。 */
    private val DIAGNOSTIC_BYPASS_INJECT = false
    @Volatile private var lastInjectSource: List<Any> = emptyList()
    @Volatile private var lastInjectResult: List<Any> = emptyList()
    @Volatile private var lastInjectGeneration = -1

    /** 注入后的列表里「全部应用」段的起始下标；-1 表示本次没有应用段。 */
    @Volatile private var appsSectionStart = -1
    /** 侧边栏刚打开：下一次列表提交后把面板滚到应用段（最近使用/多任务应用）。 */
    @Volatile private var scrollToAppsPending = false

    private fun log(module: XposedModule, message: String) {
        Log.log(module, Log.DEBUG, TAG, message)
    }

    private fun logWarn(module: XposedModule, message: String) {
        Log.log(module, Log.WARN, TAG, message)
    }

    private fun logError(module: XposedModule, message: String) {
        Log.log(module, Log.ERROR, TAG, message)
    }

    fun onInit(module: XposedModule, param: PackageLoadedParam) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        if (!isUiProcess(param.packageName, processName)) {
            //log(module, "skip non-UI process: $processName")
            return
        }
        installStateReceiver()
        bootstrapSystemCatalog()
        installConfigChangeListener()
        if (preparePermanentlyFailed) return
        if (!prepare(module, param.defaultClassLoader)) {
            schedulePrepareRetry(module, param)
            return
        }
        prepareRetryCount = 0

        // 优先保留 StateFlow；同时保留 Adapter 列表提交入口作为运行时兜底，
        // 因为部分版本的 setter 只用于缓存，展开面板实际走 adapter 提交。
        if (stateFlowSetMethods.isNotEmpty()) {
            log(module, "injection mode=STATE_FLOW (${stateFlowSetMethods.size} setter(s))")
            stateFlowSetMethods.forEach { m ->
                try {
                    module.hook(m).intercept { chain ->
                        if (stateFlowInstance !== chain.thisObject) stateFlowInstance = chain.thisObject
                        if (stateFlowMethod !== m) stateFlowMethod = m
                        val value = chain.args.getOrNull(0)
                        if (value is List<*>) {
                            @Suppress("UNCHECKED_CAST")
                            val list = value as List<Any>
                            // SecurityCenter reuses the same MutableStateFlow implementation
                            // for search/pinned/edit-state lists. Only mutate the flow whose
                            // payload is actually Model (App/Title/Shortcut); touching an
                            // unrelated list makes native titles get sorted as tiles.
                            if (list.isEmpty() && ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)) {
                                cachedNativeModels?.let { cached ->
                                    return@intercept chain.proceed(arrayOf<Any?>(inject(module, cached)))
                                }
                            }
                            if (isLikelyAllAppsList(list)) {
                                val injected = inject(module, list)
                                if (injected !== list) stateFlowSynchronized = true
                                val result = chain.proceed(arrayOf<Any?>(injected))
                                invalidateSpanCache()
                                return@intercept result
                            }
                            // 搜索/置顶这类旁路列表也要过黑名单：面板主列表藏住了，
                            // 搜一下又被搜出来，同样算「没藏住」。这里只删命中项，
                            // 不注入任何东西。编辑态一律放行（改列表会让编辑当场取消）。
                            if (!SidebarEditGuard.active) {
                                val filtered = dropBlacklistedApps(list)
                                if (filtered !== list) {
                                    return@intercept chain.proceed(arrayOf<Any?>(filtered))
                                }
                            }
                        } else {
                            // The main content flow emits C5724g0.c.b, not a raw
                            // List. SpanSizeLookup unwraps that object through its
                            // single List accessor, so rebuild the wrapper with
                            // the exact injected list as well.
                            val wrapped = injectWrappedState(module, value)
                            if (wrapped != null) {
                                stateFlowSynchronized = true
                                return@intercept chain.proceed(arrayOf(wrapped))
                            }
                        }
                        chain.proceed()
                    }
                } catch (t: Throwable) {
                    logError(module, "StateFlow hook failed: ${t.message}")
                }
            }
        }
        adapterMethod?.let { m ->
            log(module, if (stateFlowSetMethods.isEmpty()) "injection mode=ADAPTER_FALLBACK" else "adapter submit fallback enabled")
            try {
                module.hook(m).intercept { chain ->
                    if (adapterInstance !== chain.thisObject) adapterInstance = chain.thisObject
                    val original = chain.args.getOrNull(0) as? List<Any>
                        ?: return@intercept chain.proceed()
                    if (isLikelyAllAppsList(original)) {
                        val injected = inject(module, original)
                        activeAdapterModels = injected
                        val result = chain.proceed(arrayOf<Any?>(injected))
                        invalidateSpanCache()
                        result
                    } else if (!SidebarEditGuard.active) {
                        val filtered = dropBlacklistedApps(original)
                        if (filtered !== original) chain.proceed(arrayOf<Any?>(filtered)) else chain.proceed()
                    } else {
                        chain.proceed()
                    }
                }
            } catch (t: Throwable) {
                logError(module, "adapter hook failed: ${t.message}")
            }
        }
        spanSizeMethods.forEach { method ->
            try {
                module.hook(method).intercept { chain ->
                    val position = chain.args.getOrNull(0) as? Int
                        ?: return@intercept chain.proceed()
                    // 记下当前 lookup 实例，列表变化时要靠它清 span 索引缓存。
                    if (activeSpanLookup !== chain.thisObject) activeSpanLookup = chain.thisObject
                    // 命中的 lookup 全部来自 com.miui.dock.allapps（见 findSpanSizeMethods），
                    // 即「全部应用面板」自己的 SpanSizeLookup。面板被钉成固定列数，而宿主
                    // 仍按原生列数（本机 5）返回「标题/分割线占满整行」，原样透传会在滚动
                    // layoutChunk 时抛 ItemAtPositionRequiresMoreSpans，整个侧边栏闪退。
                    // 上限取该 lookup 所属 grid 的真实 spanCount（未登记时退到面板列数），
                    // 满行就取这个上限，其余一律单格。
                    val live = (SidebarColumnsHook.panelSpanCount(chain.thisObject)
                        ?: SidebarColumnsHook.allAppsColumns()).coerceAtLeast(1)
                    fun clamp(span: Int?): Int = (span ?: 1).coerceIn(1, live)
                    val displayed = activeAdapterModels
                    if (position in displayed.indices) {
                        val item = displayed[position]
                        val wholeLine = item.javaClass == titleModelType ||
                            dividerModel?.javaClass == item.javaClass
                        return@intercept if (wholeLine) live else 1
                    }
                    val officialCount = officialItemCount
                    val tail = injectedTail
                    if (position >= officialCount && position - officialCount in tail.indices) {
                        val item = tail[position - officialCount]
                        val wholeLine = item.javaClass == titleModelType ||
                            dividerModel?.javaClass == item.javaClass
                        return@intercept if (wholeLine) live else 1
                    }
                    if (stateFlowSynchronized) {
                        return@intercept clamp(chain.proceed() as? Int)
                    }
                    val prefix = injectedPrefixSize
                    val headSpan = clamp(chain.proceed(arrayOf<Any?>(0)) as? Int)
                    when {
                        prefix <= 0 -> clamp(chain.proceed() as? Int)
                        headSpan <= 1 -> clamp(chain.proceed() as? Int)
                        position == 0 -> headSpan
                        position < prefix -> 1
                        else -> clamp(chain.proceed(arrayOf<Any?>(position - prefix)) as? Int)
                    }
                }
            } catch (t: Throwable) {
                logError(module, "span lookup hook failed: ${t.message}")
            }
        }
        log(module, "shortcut hooks bind=${adapterBindMethods.size} click=${shortcutClickMethod != null} " +
            "dispatch=${clickDispatchMethod != null} span=${spanSizeMethods.size} divider=${dividerModel != null}")

        titleBindMethod?.let { m ->
            try {
                module.hook(m).intercept { chain ->
                    val title = chain.args.getOrNull(0)
                    if (title != null && isInjectedTitle(title)) {
                        // 原生 bind 会把 textRes=-1 交给 TextView.setText(int)，触发
                        // Resources.NotFoundException。标题样式来自 XML，直接改文案即可。
                        applyTitleText(chain.thisObject, readTitleResolvedText(title))
                        null
                    } else {
                        val result = chain.proceed()
                        applyNativeTitleStyle(chain.thisObject)
                        result
                    }
                }
            } catch (t: Throwable) {
                logError(module, "title bind hook failed: ${t.message}")
            }
        }

        shortcutBindMethod?.let { m ->
            try {
                module.hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val model = chain.args.getOrNull(0)
                    if (model != null && isInjectedShortcut(model)) {
                        bindInjectedIcon(chain.thisObject, model)
                    } else {
                        resetNativeIcon(chain.thisObject)
                    }
                    result
                }
            } catch (t: Throwable) {
                logError(module, "shortcut bind hook failed: ${t.message}")
            }
        }

        genericBindMethod?.let { m ->
            try {
                module.hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val model = chain.args.getOrNull(0)
                    if (model != null && isInjectedShortcut(model)) {
                        bindInjectedIcon(chain.thisObject, model)
                    } else {
                        resetNativeIcon(chain.thisObject)
                    }
                    result
                }
            } catch (t: Throwable) {
                logError(module, "generic shortcut bind hook failed: ${t.message}")
            }
        }

        shortcutClickMethod?.let { m ->
            try {
                module.hook(m).intercept { chain ->
                    Log.d(TAG, "shortcut click hook entered method=${m.name}")
                    val directModel = findShortcutModel(chain.thisObject)
                    val directQuickInfo = directModel?.let(::quickInfoFromModel)
                    if (directModel != null && directQuickInfo != null &&
                        quickInfoId(directQuickInfo).startsWith(ID_PREFIX)) {
                        val image = runCatching { shortcutIconViewField?.get(chain.thisObject) as? ImageView }.getOrNull()
                        val context = image?.context ?: appContext()
                        if (context != null) {
                            handleInjectedModelClick(directModel, context)
                            bindInjectedIcon(chain.thisObject, directModel)
                        }
                        return@intercept null
                    }
                    val handled = handleInjectedClick(chain.thisObject)
                    if (handled) null else chain.proceed()
                }
            } catch (t: Throwable) {
                logError(module, "shortcut click hook failed: ${t.message}")
            }
        }

        clickDispatchMethod?.let { m ->
            try {
                module.hook(m).intercept { chain ->
                    val handled = runCatching { handleInjectedClick(chain.thisObject) }
                        .onFailure { Log.e(TAG, "click dispatch exception", it) }
                        .getOrDefault(false)
                    if (handled) null else chain.proceed()
                }
            } catch (t: Throwable) {
                logError(module, "generic click dispatch hook failed: ${t.message}")
            }
        }

        adapterBindMethods.forEach { m ->
            try {
                module.hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val holder = chain.args.firstOrNull() ?: return@intercept result
                    val position = chain.args.getOrNull(1) as? Int ?: return@intercept result
                    val boundModel = runCatching {
                        (adapterModelsField?.get(chain.thisObject) as? List<*>)?.getOrNull(position)
                    }.getOrNull()
                    if (boundModel != null && isInjectedTitle(boundModel)) {
                        applyTitleText(holder, readTitleResolvedText(boundModel))
                        return@intercept result
                    }
                    val model = boundModel ?: findShortcutModel(holder) ?: return@intercept result
                    if (isInjectedShortcut(model)) {
                        installDirectShortcutClick(holder, model)
                    } else {
                        resetNativeIcon(holder)
                    }
                    result
                }
            } catch (t: Throwable) {
                logError(module, "adapter bind hook failed: ${t.message}")
            }
        }
    }

    // ── 初始化反射句柄 ─────────────────────────────────────────────────────────

    private fun prepare(module: XposedModule, loader: ClassLoader): Boolean {
        return try {
            stateFlowSynchronized = false
            injectedPrefixSize = 0
            officialItemCount = 0
            injectedTail = emptyList()
            activeAdapterModels = emptyList()
            val adapterClass = findAdapterClass(loader)
                ?: throw ClassNotFoundException("all-apps adapter by signature")
            val modelClass = findModelRootClass(loader)
                ?: throw ClassNotFoundException("all-apps model root by nested constructors")
            modelRootType = modelClass
            val titleClass = findTitleModelClass(modelClass)
                ?: throw ClassNotFoundException("Model.Title by constructor")
            val shortcutClass = findShortcutModelClass(modelClass)
                ?: throw ClassNotFoundException("Model.Shortcut by constructor")
            titleModelType = titleClass
            shortcutModelType = shortcutClass
            dividerModel = findDividerModel(modelClass)
            val shortcutCtorCandidate = shortcutClass.declaredConstructors.firstOrNull {
                it.parameterCount == 3 &&
                    !it.parameterTypes[0].isPrimitive &&
                    it.parameterTypes[2].isEnum &&
                    looksLikeQuickInfo(it.parameterTypes[0])
            } ?: throw ClassNotFoundException("Model.Shortcut constructor")
            val quickInfoClass = shortcutCtorCandidate.parameterTypes[0]
            val editStateClass = shortcutCtorCandidate.parameterTypes[2]
            shortcutQuickInfoField = shortcutClass.declaredFields.firstOrNull {
                it.type == quickInfoClass
            }?.also { it.isAccessible = true }
            adapterMethod = adapterClass.declaredMethods.firstOrNull { m ->
                m.returnType == Void.TYPE && m.parameterCount == 1 &&
                List::class.java.isAssignableFrom(m.parameterTypes[0])
            }
            adapterBindMethods = adapterClass.declaredMethods.filter { method ->
                !method.isSynthetic &&
                !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Void.TYPE && method.parameterCount >= 2 &&
                    !method.parameterTypes[0].isPrimitive &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            adapterModelsField = adapterClass.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
            }?.also { it.isAccessible = true }
            spanSizeMethods = findSpanSizeMethods(loader)

            // 不依赖 r8 优化后的字段/方法签名：只按公开语义寻找单参数 setValue，
            // 并在运行时以 List 参数/值做校验。不同版本可能有桥接重载，全部去重 hook。
            // StateFlow discovery is opportunistic. A foreign field type must
            // never abort the whole hook; adapter injection remains available.
            stateFlowSetMethods = runCatching {
                findStateFlowSetters(adapterClass, loader)
            }.getOrDefault(emptyList())

            val titleHolderClass = findTitleHolderClass(loader, titleClass)
                ?: throw ClassNotFoundException("title holder by signature")
            titleBindMethod = titleHolderClass.declaredMethods.firstOrNull { m ->
                !Modifier.isAbstract(m.modifiers) &&
                    m.returnType == Void.TYPE && m.parameterCount == 1 && m.parameterTypes[0] == titleClass
            }

            val shortcutHolderClass = findShortcutHolderClass(loader, shortcutClass)
                ?: throw ClassNotFoundException("shortcut holder by signature")
            // onClick/Model$c 逻辑在快捷 holder 的父类中；由实际继承关系取得，
            // 基础点击逻辑从快捷持有者的父类取得。
            val shortcutBaseHolderClass = shortcutHolderClass.superclass
                ?: throw ClassNotFoundException("shortcut holder base")
            modelItemType = findModelItemType(shortcutBaseHolderClass, titleClass, shortcutClass)

            quickInfoCtor = quickInfoClass.declaredConstructors
                .sortedBy { it.parameterCount }
                .firstOrNull()?.also { it.isAccessible = true }
                ?: throw NoSuchMethodException("QuickInfo constructor")
            shortcutCtor = shortcutCtorCandidate.also { it.isAccessible = true }
            titleCtor = titleClass.getDeclaredConstructor(
                Int::class.javaPrimitiveType, String::class.java,
            ).also { it.isAccessible = true }
            editStateNone = enumByName(editStateClass, "NONE")

            // QuickInfo 的 8 个 String 字段被混淆为 a~h，排序后即 id/icon/name/title/action/uri/pkg/cls。
            quickInfoStringFields = generateSequence(quickInfoClass as Class<*>?) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filter { it.type == String::class.java }
                .sortedBy { it.name }
                .toList()
                .onEach { it.isAccessible = true }
            quickInfoTypeField = generateSequence(quickInfoClass as Class<*>?) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { it.type.isEnum }
            quickInfoTypeField?.isAccessible = true
            quickInfoTypeClass = quickInfoTypeField?.type

            // Title 是 data class，仅含 int textRes 与 String resolvedText 两个实例字段。
            titleIntField = titleClass.declaredFields.firstOrNull { it.type == Int::class.javaPrimitiveType }
            titleIntField?.isAccessible = true
            titleStringField = titleClass.declaredFields.firstOrNull { it.type == String::class.java }
            titleStringField?.isAccessible = true

            // Title ViewHolder 仅持有一个 TextView。
            holderTextViewField = titleHolderClass.declaredFields
                .firstOrNull { TextView::class.java.isAssignableFrom(it.type) }
            holderTextViewField?.isAccessible = true

            shortcutBindMethod = shortcutHolderClass.declaredMethods.firstOrNull { method ->
                !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == Void.TYPE && method.parameterCount == 1 &&
                    method.parameterTypes[0] == shortcutClass
            }?.also { it.isAccessible = true }
            shortcutClickMethod = findConcreteViewMethod(shortcutHolderClass, preferOnClick = false)
            clickDispatchMethod = findConcreteViewMethod(shortcutBaseHolderClass, preferOnClick = true)
            genericBindMethod = shortcutBaseHolderClass.declaredMethods.firstOrNull { method ->
                !Modifier.isAbstract(method.modifiers) && method.parameterCount == 1 &&
                    modelItemType?.let { method.parameterTypes[0] == it } == true &&
                    method.returnType == Void.TYPE
            }?.also { it.isAccessible = true }
            var holderType: Class<*>? = shortcutHolderClass
            while (holderType != null && holderType != Any::class.java) {
                if (shortcutIconViewField == null) {
                    shortcutIconViewField = holderType.declaredFields.firstOrNull {
                        ImageView::class.java.isAssignableFrom(it.type)
                    }?.also { it.isAccessible = true }
                }
                if (shortcutModelField == null) {
                    shortcutModelField = holderType.declaredFields.firstOrNull {
                        it.type == shortcutClass
                    }?.also { it.isAccessible = true }
                }
                if (holderCurrentModelField == null) {
                    holderCurrentModelField = holderType.declaredFields.firstOrNull {
                        modelItemType?.let { type -> it.type == type } == true
                    }?.also { it.isAccessible = true }
                }
                holderType = holderType.superclass
            }

            if (stateFlowSetMethods.isEmpty() && adapterMethod == null) {
                logWarn(module, "StateFlow setValue and adapter o(List) not found")
            }
            if (titleBindMethod == null) logWarn(module, "title bind method not found")
            if (shortcutBindMethod == null) logWarn(module, "shortcut bind method not found")
            if (shortcutClickMethod == null) logWarn(module, "shortcut click method not found")
            if (clickDispatchMethod == null) logWarn(module, "click dispatch method not found")
            if (shortcutCtor == null || quickInfoCtor == null || editStateNone == null) {
                logWarn(module, "shortcut model wiring incomplete")
            }
            stateFlowSetMethods.isNotEmpty() || adapterMethod != null
        } catch (t: Throwable) {
            lastPrepareFailure = "${t.javaClass.simpleName}: ${t.message}"
            log(module, "prepare deferred: $lastPrepareFailure")
            false
        }
    }

    private fun findModelRootClass(loader: ClassLoader): Class<*>? = discoverClasses(loader)
        .sortedWith(compareBy<Class<*>> {
            // The package is part of the feature contract, while the class name is
            // R8-renamed between releases. Prefer this package without hardcoding
            // Model/Title/Shortcut names.
            if (it.packageName == "com.miui.dock.allapps") 0 else 1
        }.thenByDescending { Modifier.isAbstract(it.modifiers) })
        .firstOrNull { root ->
        runCatching {
            val hasViewType = root.declaredMethods.any { method ->
                method.parameterCount == 0 && method.returnType.isEnum
            }
            root.declaredClasses.any { type ->
                type.declaredConstructors.any { ctor ->
                    ctor.parameterCount == 2 && ctor.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        ctor.parameterTypes[1] == String::class.java
                }
            } && root.declaredClasses.any { type ->
                type.declaredConstructors.any { ctor ->
                    ctor.parameterCount == 3 &&
                        !ctor.parameterTypes[0].isPrimitive &&
                        ctor.parameterTypes[2].isEnum &&
                        looksLikeQuickInfo(ctor.parameterTypes[0])
                }
            } && hasViewType
        }.getOrDefault(false)
    }

    private fun findTitleModelClass(modelClass: Class<*>): Class<*>? =
        runCatching {
            modelClass.declaredClasses.firstOrNull { type ->
                type.superclass == modelClass &&
                type.declaredConstructors.any { ctor ->
                    ctor.parameterCount == 2 &&
                        ctor.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        ctor.parameterTypes[1] == String::class.java
                }
            }
        }.getOrNull()

    /** Model.C5707b is the official section separator (a singleton instance). */
    private fun findDividerModel(modelClass: Class<*>): Any? = runCatching {
        modelClass.declaredClasses.firstOrNull { type ->
            type != titleModelType && type != shortcutModelType &&
                modelClass.isAssignableFrom(type) &&
                type.declaredConstructors.none { it.parameterCount > 0 } &&
                type.declaredFields.any { field ->
                    Modifier.isStatic(field.modifiers) && field.type == type
                }
        }?.let { type ->
            val field = type.declaredFields.first { field ->
                Modifier.isStatic(field.modifiers) && field.type == type
            }.also { it.isAccessible = true }
            field.get(null)
        }
    }.getOrNull()

    private fun findShortcutModelClass(modelClass: Class<*>): Class<*>? =
        runCatching {
            modelClass.declaredClasses.firstOrNull { type ->
                type.superclass != null &&
                    modelClass.isAssignableFrom(type.superclass) &&
                type.declaredConstructors.any { ctor ->
                    ctor.parameterCount == 3 &&
                        !ctor.parameterTypes[0].isPrimitive &&
                        ctor.parameterTypes[2].isEnum &&
                        looksLikeQuickInfo(ctor.parameterTypes[0])
                }
            }
        }.getOrNull()

    /**
     * QuickInfo is not identified by its R8 name. In the current APK JADX shows
     * eight String payload fields (id/icon/name/title/action/uri/package/class)
     * and an enum type field. Requiring that shape prevents an unrelated nested
     * three-argument model from being selected as Model.Shortcut.
     */
    private fun looksLikeQuickInfo(type: Class<*>): Boolean {
        if (type.isPrimitive || type.isEnum || type.isInterface) return false
        val fields = generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { runCatching { it.declaredFields.asSequence() }.getOrDefault(emptySequence()) }
            .toList()
        val strings = fields.count { it.type == String::class.java }
        val enumFields = fields.count { it.type.isEnum }
        val hasJsonLoader = runCatching {
            type.declaredMethods.any { method ->
                method.parameterCount == 1 &&
                    method.parameterTypes[0].name == "org.json.JSONObject"
            }
        }.getOrDefault(false)
        return strings >= 8 && enumFields >= 1 && hasJsonLoader
    }

    private fun findModelItemType(
        baseHolderClass: Class<*>,
        titleClass: Class<*>,
        shortcutClass: Class<*>,
    ): Class<*>? = baseHolderClass.declaredMethods.firstOrNull { method ->
        method.parameterCount == 1 && method.returnType == Void.TYPE &&
            method.parameterTypes[0].declaringClass?.let { it == titleClass.declaringClass } == true &&
            method.parameterTypes[0] != titleClass && method.parameterTypes[0] != shortcutClass
    }?.parameterTypes?.firstOrNull()

    private fun findConcreteViewMethod(type: Class<*>, preferOnClick: Boolean): Method? {
        val methods = generateSequence(type as Class<*>?) { it.superclass }
            .flatMap { current ->
                runCatching { current.declaredMethods.asSequence() }.getOrDefault(emptySequence())
            }
            .filter { method ->
                !Modifier.isAbstract(method.modifiers) && method.returnType == Void.TYPE &&
                    method.parameterCount == 1 && View::class.java.isAssignableFrom(method.parameterTypes[0])
            }
            .toList()
        return (if (preferOnClick) {
            methods.firstOrNull { it.name == "onClick" } ?: methods.firstOrNull()
        } else {
            methods.firstOrNull { it.name == "onClick" } ?: methods.firstOrNull()
        })?.also { it.isAccessible = true }
    }

    /** Resolve adapter by its list-submit + RecyclerView bind contract. */
    private fun findAdapterClass(loader: ClassLoader): Class<*>? {
        return discoverClasses(loader).sortedBy {
            if (it.packageName == "com.miui.dock.allapps") 0 else 1
        }.firstOrNull { candidate ->
            candidate.declaredMethods.any {
                    it.parameterCount == 1 && it.returnType == Void.TYPE &&
                        List::class.java.isAssignableFrom(it.parameterTypes[0])
                } && candidate.declaredMethods.any {
                    !Modifier.isAbstract(it.modifiers) && it.returnType == Void.TYPE &&
                        it.parameterCount >= 2 && !it.parameterTypes[0].isPrimitive &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
                }
        }
    }

    /**
     * Find GridLayoutManager.SpanSizeLookup by inheritance and its int(int)
     * contract. The concrete nested class name is R8-dependent.
     */
    private fun findSpanSizeMethods(loader: ClassLoader): List<Method> = discoverClasses(loader)
        .asSequence()
        .filter { it.packageName == "com.miui.dock.allapps" }
        .filter { candidate ->
            generateSequence(candidate.superclass as Class<*>?) { it.superclass }
                .any { it.name.contains("GridLayoutManager") }
        }
        .flatMap { it.declaredMethods.asSequence() }
        .filter { method ->
            !Modifier.isAbstract(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterCount == 1 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        .onEach { it.isAccessible = true }
        .toList()

    /** Find the real holder in the current SecurityCenter dex by the model signature. */
    private fun findShortcutHolderClass(loader: ClassLoader, shortcutClass: Class<*>): Class<*>? {
        return discoverClasses(loader).firstOrNull { candidate ->
            val bindsShortcut = candidate.declaredMethods.any { method ->
                method.parameterCount == 1 && method.returnType == Void.TYPE &&
                    method.parameterTypes[0] == shortcutClass
            }
            val handlesView = candidate.declaredMethods.any { method ->
                method.parameterCount == 1 &&
                    View::class.java.isAssignableFrom(method.parameterTypes[0])
            } || candidate.superclass?.declaredMethods?.any { method ->
                method.parameterCount == 1 &&
                    View::class.java.isAssignableFrom(method.parameterTypes[0])
            } == true
            bindsShortcut && handlesView
        }
    }

    /** Title holder is similarly identified by its single Model.Title bind method. */
    private fun findTitleHolderClass(loader: ClassLoader, titleClass: Class<*>): Class<*>? {
        return runCatching {
            System.loadLibrary("dexkit")
            DexKitBridge.create(loader, false).use { bridge ->
                bridge.findMethod {
                    matcher {
                        returnType("void")
                        paramTypes(titleClass.name)
                        invokeMethods {
                            add {
                                declaredClass("android.widget.TextView")
                                name("setText")
                                paramTypes("int")
                            }
                        }
                    }
                }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                    .map { it.declaringClass }.distinct().singleOrNull()
            }
        }.getOrNull()
    }

    /**
     * 优先从 AllApps adapter 持有的状态对象反推出 setter，避免把某一版 R8 类名
     * 当成协议；只按 StateFlow 的行为契约匹配。
     */
    private fun findStateFlowSetters(adapterClass: Class<*>, loader: ClassLoader): List<Method> {
        val candidates = LinkedHashSet<Class<*>>()
        var type: Class<*>? = adapterClass
        while (type != null && type != Any::class.java) {
            runCatching { type.declaredFields.toList() }.getOrDefault(emptyList()).forEach { field ->
                val fieldType = field.type
                if (runCatching {
                        fieldType.methods.any { it.name == "setValue" && it.parameterCount == 1 }
                    }.getOrDefault(false)) {
                    candidates.add(fieldType)
                }
            }
            type = type.superclass
        }
        // 主路径：按 StateFlow 的行为契约扫描当前 APK，不依赖 vp.h0/kp.h0 等 R8 名称。
        discoverClasses(loader)
            .filter { type ->
                runCatching {
                    type.declaredMethods.any { m ->
                        m.name == "setValue" && m.parameterCount == 1 && m.returnType == Void.TYPE
                    } && type.declaredMethods.any { m ->
                        m.name == "getValue" && m.parameterCount == 0
                    }
                }.getOrDefault(false)
            }
            .forEach(candidates::add)
        return candidates.flatMap { stateClass ->
            val methods = runCatching {
                stateClass.methods.asSequence().toList() + stateClass.declaredMethods.asSequence().toList()
            }.getOrDefault(emptyList())
            methods.asSequence()
                .filter { m ->
                    m.name == "setValue" && m.parameterCount == 1 &&
                        m.returnType == Void.TYPE
                }
                .onEach { it.isAccessible = true }
                .toList()
        }.distinctBy { it.declaringClass.name + "#" + it.toGenericString() }
    }

    // ── 注入 ──────────────────────────────────────────────────────────────────

    private fun inject(module: XposedModule, original: List<Any>): List<Any> {
        if (!injectionLogged) {
            log(module, "all-apps list accepted size=${original.size} nativeTitles=" +
                original.count { titleModelType?.let { type -> it.javaClass == type } == true })
            injectionLogged = true
        }
        // The adapter emits an empty initial snapshot before All Apps data is
        // loaded. Do not create a transient shortcut section from that snapshot;
        // the next non-empty emission will be processed normally.
        if (original.isEmpty()) {
            return if (ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)) {
                cachedNativeModels ?: original
            } else original
        }
        // 定位用：整段注入临时放行，判断“点击快捷功能无效”是否由注入引起。
        if (DIAGNOSTIC_BYPASS_INJECT) {
            logWarn(module, "DIAG inject bypassed size=${original.size}")
            cachedNativeModels = original.toList()
            lastInjectResult = emptyList()
            return original
        }
        // 每次 StateFlow 发射都代表面板重新展开/刷新，重新读取 SystemUI 的当前状态。
        queriedStates.clear()
        // StateFlow may replay the already-injected list after configuration changes.
        // Remove our previous models first so deleting a quick launch entry also
        // removes its stale icon/title from the sidebar on the next refresh.
        val source = original.filterNot { isInjectedTitle(it) || isInjectedShortcut(it) }
        val editing = isNativeEditing(source)
        SidebarEditGuard.active = editing
        if (editing) {
            logWarn(module, "native edit mode detected (size=${source.size}); pass through")
            cachedNativeModels = source.toList()
            lastInjectResult = emptyList()
            return source
        }
        fun finish(result: List<Any>): List<Any> {
            lastInjectSource = source.toList()
            lastInjectResult = result
            lastInjectGeneration = configGeneration
            activeAdapterModels = result
            return result
        }
        if (source.isNotEmpty() && lastInjectResult.isNotEmpty() &&
            configGeneration == lastInjectGeneration && source == lastInjectSource
        ) {
            return lastInjectResult
        }
        // 用户勾选的最近来源按自定义顺序依次置顶，且绕过黑白名单；
        // 原生列表与它的包装状态都走同一条注入路径，避免两份列表不一致。
        val openEnabled = ConfigManager.getBoolean(PrefKeys.ALL_APPS_RECENT_OPEN_ENABLED, false)
        val taskEnabled = ConfigManager.getBoolean(PrefKeys.ALL_APPS_RECENT_TASK_ENABLED, false)
        val sourceOrder = ConfigManager.getString(
            PrefKeys.ALL_APPS_RECENT_ORDER,
            "recent_open,recent_task",
        ).split(',').map(String::trim)
        val context = appContext()
        val ranked = ArrayList<String>()
        sourceOrder.forEach { source ->
            when {
                source == SidebarRecentApps.SORT_RECENT_OPEN && openEnabled ->
                    ranked.addAll(SidebarRecentApps.rankedPackages(context, source))
                source == SidebarRecentApps.SORT_RECENT_TASK && taskEnabled ->
                    ranked.addAll(SidebarRecentApps.rankedPackages(context, source))
            }
        }
        val rankedPackages = ranked.distinct()
        // 名单/系统应用过滤只作用于“全部应用”段。原生“快捷功能”段里的系统项
        // 不属于应用列表，关掉“显示系统应用”时也必须原样保留，否则点击添加
        // 后条目被过滤掉，表现为闪一下又没加上。
        val sourceDivider = source.indexOfFirst { isDividerModel(it) }
        // 宿主有时不给分割线模型：这时按模型类型把原生「快捷功能」项切出来，
        // 否则它们会混在应用段最前面，展开后首屏仍是那批图标。
        val appsSource = if (sourceDivider >= 0) {
            source.take(sourceDivider)
        } else {
            source.filterNot { isNativeQuickFunctionModel(it) }
        }
        val quickSource = if (sourceDivider >= 0) {
            source.drop(sourceDivider + 1)
        } else {
            source.filter { isNativeQuickFunctionModel(it) }
        }
        val filteredApps = filterCustomApps(appsSource, rankedPackages.toHashSet())
        val filtered = if (sourceDivider >= 0) {
            filteredApps + source[sourceDivider] + quickSource
        } else {
            filteredApps
        }
        cachedNativeModels = source.toList()
        // 注入的条目也过一次黑名单：快速启动/快捷方式指向某个应用时，那个应用被
        // 拉黑后条目一并收起（否则面板里仍有一个图标点进去就是被隐藏的应用）。
        fun hideByBlacklist(ids: List<String>): List<String> {
            val visible = ids.filterNot { SidebarAppFilter.blacklisted(SidebarAppFilter.packageOfId(it)) }
            if (visible.size != ids.size) {
                log(module, "blacklist hidden injected=${ids.size - visible.size}/${ids.size}")
            }
            return visible
        }
        val quickFunctions = if (SidebarSectionConfig.enabled(CUSTOM_QUICK_ACTIONS, PrefKeys.QUICK_FUNCTIONS_ENABLED)) {
            hideByBlacklist(SidebarQuickLaunchConfig.ids())
        } else emptyList()
        val added = if (SidebarSectionConfig.enabled(CUSTOM_SHORTCUTS, PrefKeys.SHORTCUTS_ENABLED)) {
            ConfigManager.getStringSet(PrefKeys.SHORTCUTS_ADDED, emptySet())
        } else emptySet()
        val customOrder = ConfigManager.getString(PrefKeys.SHORTCUTS_ORDER, "")
            .split(',')
            .filter { it.isNotBlank() }
        val ordered = hideByBlacklist(SidebarShortcutCatalog.orderIds(added, customOrder))
        val dividerIndex = filtered.indexOfFirst { isDividerModel(it) }
        val nativeAllApps = sortByRecent(
            if (dividerIndex >= 0) filtered.take(dividerIndex) else filtered,
            rankedPackages,
        )
        // Divider is a layout separator, not part of either native section.
        // Keep it out of the section payload so reordering cannot move it with
        // one particular section; it is inserted between rendered sections below.
        val nativeQuickFunctions = if (dividerIndex >= 0) filtered.drop(dividerIndex + 1) else quickSource
        val hasSectionConfig = ConfigManager.contains(PrefKeys.SIDEBAR_SECTION_CONFIGURED)
        if (!hasSectionConfig && quickFunctions.isEmpty() && ordered.isEmpty()) {
            injectedPrefixSize = 0
            officialItemCount = filtered.size
            injectedTail = emptyList()
            // 这条分支以前直接返回 filtered，绕过了 sortByRecent 的结果，
            // 导致未配置栏目/快捷方式时最近应用排序完全不生效。
            return finish(if (dividerIndex >= 0) {
                nativeAllApps + filtered[dividerIndex] + nativeQuickFunctions
            } else {
                nativeAllApps
            })
        }
        injectedPrefixSize = 0

        val result = ArrayList<Any>(filtered.size + quickFunctions.size + ordered.size + 2)
        var created = 0
        var appsStart = -1
        fun beginSection() {
            if (result.isNotEmpty()) dividerModel?.let { result.add(it) }
        }
        SidebarSectionConfig.order().forEach { section ->
            when (section) {
                SECTION_ALL_APPS -> if (SidebarSectionConfig.enabled(SECTION_ALL_APPS, null) && nativeAllApps.isNotEmpty()) {
                    beginSection()
                    if (appsStart < 0) appsStart = result.size
                    result.addAll(nativeAllApps)
                }
                SECTION_NATIVE_QUICK_FUNCTIONS -> if (SidebarSectionConfig.enabled(SECTION_NATIVE_QUICK_FUNCTIONS, null) && nativeQuickFunctions.isNotEmpty()) {
                    beginSection()
                    result.addAll(nativeQuickFunctions)
                }
                CUSTOM_SHORTCUTS -> if (ordered.isNotEmpty()) {
                    beginSection()
                    buildTitle(SHORTCUTS_TITLE_ID, SidebarSectionConfig.shortcutsTitle())?.let { result.add(it) }
                    ordered.forEach { id -> buildShortcut(id)?.let { result.add(it); created++ } }
                }
                CUSTOM_QUICK_ACTIONS -> if (quickFunctions.isNotEmpty()) {
                    beginSection()
                    buildTitle(QUICK_ACTIONS_TITLE_ID, SidebarSectionConfig.quickActionsTitle())?.let { result.add(it) }
                    quickFunctions.forEach { id -> buildShortcut(id)?.let { result.add(it) } }
                }
            }
        }
        officialItemCount = nativeAllApps.size + nativeQuickFunctions.size
        injectedTail = result.filter { it !in filtered }
        activeAdapterModels = result
        appsSectionStart = appsStart
        if (scrollToAppsPending) {
            // 不延迟：紧跟着宿主的列表提交设置落位，避免先画一帧顶部。
            scheduleScrollToApps()
        }
        if (ordered.isNotEmpty() && created == 0) {
            log(module, "shortcut models unavailable: requested=${ordered.size} quickInfoFields=${quickInfoStringFields.size}")
        }
        return finish(result)
    }

    private fun injectWrappedState(module: XposedModule, value: Any?): Any? {
        if (value == null) return null
        val type = value.javaClass
        val list = runCatching {
            type.methods.firstOrNull { it.parameterCount == 0 &&
                List::class.java.isAssignableFrom(it.returnType) }
                ?.also { it.isAccessible = true }
                ?.invoke(value) as? List<Any>
        }.getOrNull() ?: runCatching {
            generateSequence(type as Class<*>?) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .firstOrNull { List::class.java.isAssignableFrom(it.type) }
                ?.also { it.isAccessible = true }
                ?.get(value) as? List<Any>
        }.getOrNull() ?: return null
        val source = if (list.isEmpty() &&
            ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)
        ) cachedNativeModels else list
        if (source == null || (source.isNotEmpty() && !isLikelyAllAppsList(source))) return null
        val injected = inject(module, source)
        if (injected === list) return value
        val ctor = type.declaredConstructors.firstOrNull {
            it.parameterCount == 1 && List::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: return null
        return runCatching {
            ctor.isAccessible = true
            ctor.newInstance(injected)
        }.getOrNull()
    }

    /** 安全中心内 StateFlow 是通用容器；必须排除小窗/其它列表。 */
    private fun isLikelyAllAppsList(value: List<*>): Boolean {
        if (value.isEmpty()) return false
        val model = modelRootType
        val title = titleModelType
        val shortcut = shortcutModelType
        var hasModelItem = false
        var hasNativeTitle = false
        value.forEach { item ->
            val type = item?.javaClass ?: return@forEach
            if (model != null && model.isAssignableFrom(type)) {
                hasModelItem = true
            }
            if (title != null && type == title && !isInjectedTitle(item)) {
                hasNativeTitle = true
            }
        }
        // SpanSizeLookup reads the dedicated main-content StateFlow by position.
        // Depending on load timing, its first emission can be the raw app list
        // before native section titles are inserted. The main list is still the
        // large Model list; pinned/search/edit lists are bounded and much smaller.
        // Accept either a native-title list or a sufficiently large Model list so
        // the state used by SpanSizeLookup is updated before the adapter binds.
        return hasModelItem && (hasNativeTitle || value.size >= 32)
    }

    /** 宿主进入原生编辑态时原样放行，避免我们的重建列表把编辑会话取消。 */
    /**
     * 原生编辑态判断。
     *
     * 侧边栏进入编辑（添加/删除/排序）时，宿主会往列表里插入不属于「应用 / 标题 /
     * 快捷功能 / 分割线」的临时条目。此时我们若重建列表，宿主会认为列表被外部替换，
     * 直接退出编辑 —— 表现为点“添加”闪一下就回到普通状态。
     *
     * 因此用「存在无法归类的条目」作为判据：命中就完全不介入。
     */
    private fun isNativeEditing(source: List<Any>): Boolean {
        if (source.isEmpty()) return false
        return source.any { item ->
            if (item === SidebarDockState.slotItem) return@any false
            if (isInjectedTitle(item) || isInjectedShortcut(item)) return@any false
            if (isDividerModel(item)) return@any false
            if (titleModelType?.isInstance(item) == true) return@any false
            if (looksLikeQuickFunction(item)) return@any false
            packageNameOf(item, emptySet()).isNullOrEmpty()
        }
    }

    /**
     * 原生「快捷功能」条目（非应用、非标题、非分割线、非注入项）。
     *
     * 宿主提交的列表并不总是带分割线模型；没有分割线时只能按类型把这一段切出来。
     */
    private fun isNativeQuickFunctionModel(item: Any): Boolean {
        if (isInjectedTitle(item) || isInjectedShortcut(item)) return false
        if (isDividerModel(item)) return false
        if (titleModelType?.isInstance(item) == true) return false
        if (item.javaClass.simpleName.contains("App", ignoreCase = true)) return false
        return looksLikeQuickFunction(item)
    }

    /** 宿主的“快捷功能”模型：没有包名，但带 QuickInfo 或类名含 Shortcut/Title。 */
    private fun looksLikeQuickFunction(item: Any): Boolean {
        val hierarchy = generateSequence(item.javaClass as Class<*>?) { it.superclass }.toList()
        if (hierarchy.any { it.name.contains("Shortcut") || it.name.contains("Title") }) return true
        return hierarchy.asSequence().flatMap { it.declaredMethods.asSequence() }
            .any { it.name == "getQuickInfo" && it.parameterCount == 0 }
    }

    /** 最近应用按数据源顺序置顶，其余应用保持原生相对顺序（稳定排序）。 */
    private fun sortByRecent(items: List<Any>, ranked: List<String>): List<Any> {
        if (ranked.isEmpty()) return items
        val rank = HashMap<String, Int>()
        ranked.forEachIndexed { index, pkg -> if (pkg !in rank) rank[pkg] = index }
        return items.sortedWith(compareBy<Any> { item ->
            val pkg = packageNameOf(item, emptySet())
            if (pkg != null && pkg in rank) rank[pkg]!! else Int.MAX_VALUE
        })
    }

    /**
     * 黑名单模式下可额外隐藏系统应用；白名单模式忽略该开关。
     * [bypassPackages] 是排序模式选出的最近应用，它们不受**白名单/系统应用**过滤影响。
     * 黑名单是例外：明确点名不要的应用，最近用得多也不重新塞回来 ——
     * 那是「隐藏不掉」最典型的来源。其它标题、快捷方式保持不变。系统应用标记同时认
     * FLAG_SYSTEM 与 FLAG_UPDATED_SYSTEM_APP（预装应用升级后仍算系统应用）。
     */
    private fun filterCustomApps(
        original: List<Any>,
        bypassPackages: Set<String> = emptySet(),
    ): List<Any> {
        if (!SidebarAppFilter.enabled()) return original
        val selected = SidebarAppFilter.selected()
        val whitelist = SidebarAppFilter.whitelist()
        val blockedNames = if (whitelist) emptySet() else SidebarAppFilter.blockedNames()
        val hideSystem = !whitelist && !ConfigManager.getBoolean(PrefKeys.ALL_APPS_SHOW_SYSTEM, true)
        val systemFlags = android.content.pm.ApplicationInfo.FLAG_SYSTEM or
            android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        val systemCache = HashMap<String, Boolean>()
        fun isSystemPackage(pkg: String): Boolean = systemCache.getOrPut(pkg) {
            val flags = runCatching {
                appContext()?.packageManager?.getApplicationInfo(pkg, 0)?.flags ?: 0
            }.getOrDefault(0)
            flags and systemFlags != 0
        }
        return original.filter { item ->
            val pkg = packageNameOf(item, selected)
            // 黑名单先判：包名命中或显示名命中都算；最近应用置顶不再豁免，
            // 否则「刚用过的应用」永远藏不住。
            val blacklisted = !pkg.isNullOrEmpty() && !whitelist &&
                (pkg in selected || SidebarAppFilter.nameBlacklisted(pkg, blockedNames))
            when {
                pkg.isNullOrEmpty() -> true
                blacklisted -> false
                pkg in bypassPackages -> true
                hideSystem && isSystemPackage(pkg) -> false
                whitelist -> pkg in selected
                else -> true
            }
        }
    }

    /**
     * 把列表里的黑名单应用剔掉，其余原样保留；没有命中时返回原实例。
     *
     * 用于「不是全部应用主列表、但同样会渲染应用」的旁路列表（搜索结果、
     * 置顶/最近列表、编辑候选）。只做删除，不注入、不改顺序，命中之外零影响。
     */
    private fun dropBlacklistedApps(list: List<Any>): List<Any> {
        if (list.isEmpty()) return list
        val blacklist = if (SidebarAppFilter.enabled() && !SidebarAppFilter.whitelist()) {
            SidebarAppFilter.selected()
        } else emptySet()
        val names = if (SidebarAppFilter.enabled() && !SidebarAppFilter.whitelist()) {
            SidebarAppFilter.blockedNames()
        } else emptySet()
        if (blacklist.isEmpty() && names.isEmpty()) return list
        var out: ArrayList<Any>? = null
        for (index in list.indices) {
            val item = list[index]
            val pkg = SidebarAppFilter.packageOf(item, blacklist)
            val drop = pkg != null &&
                (pkg in blacklist || SidebarAppFilter.nameBlacklisted(pkg, names))
            if (!drop) {
                out?.add(item)
                continue
            }
            if (out == null) {
                out = ArrayList(list.size - 1)
                for (keep in 0 until index) out.add(list[keep])
            }
        }
        return out ?: list
    }

    /** 模型上的包名，交 [SidebarAppFilter] 统一反射（dock 侧走同一份实现）。 */
    private fun packageNameOf(item: Any, selected: Set<String>): String? =
        SidebarAppFilter.packageOf(item, selected)

    private fun isDividerModel(item: Any): Boolean = dividerModel?.javaClass == item.javaClass

    private fun buildTitle(styleRes: Int, title: String): Any? {
        val ctor = titleCtor ?: return null
        return runCatching {
            ctor.newInstance(styleRes, title).also { injectedTitles.add(it) }
        }.getOrNull()
    }

    private fun newQuickInfo(ctor: Constructor<*>): Any? {
        val args = Array<Any?>(ctor.parameterTypes.size) { index ->
            val type = ctor.parameterTypes[index]
            when {
                type == String::class.java -> ""
                type == Boolean::class.javaPrimitiveType -> false
                type == Byte::class.javaPrimitiveType -> 0.toByte()
                type == Short::class.javaPrimitiveType -> 0.toShort()
                type == Int::class.javaPrimitiveType -> 0
                type == Long::class.javaPrimitiveType -> 0L
                type == Float::class.javaPrimitiveType -> 0f
                type == Double::class.javaPrimitiveType -> 0.0
                type == Char::class.javaPrimitiveType -> '\u0000'
                type.isEnum -> type.enumConstants?.firstOrNull()
                else -> null
            }
        }
        return runCatching { ctor.newInstance(*args) }.getOrNull()
    }

    private fun buildShortcut(id: String): Any? {
        val qiCtor = quickInfoCtor ?: return null
        val shortcutCtor = shortcutCtor ?: return null
        val qi = newQuickInfo(qiCtor) ?: return null
        val target = resolveShortcut(id) ?: return null
        if (!writeQuickInfo(qi, id, target)) return null
        return runCatching { shortcutCtor.newInstance(qi, false, editStateNone) }.getOrNull()
    }

    private fun resolveShortcut(id: String): ShortcutTarget? {
        val customLabel = ConfigManager.getStringSet(PrefKeys.SHORTCUTS_CUSTOM_LABELS, emptySet())
            .firstOrNull { it.startsWith("$id=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
        // 自定义图标绝不写入 QuickInfo 的 icon 字段：原生绑定器 w0.e() 会用
        // 宿主 UIL 异步加载该 URI 并在完成后替换展示 drawable，任何着色都会
        // 被覆盖（V1 的 content:// 与默认图标的 android.resource:// 均如此）。
        // 所有注入条目 icon 保持为空——空 URI 在绑定器内部同步走
        // “取消任务+清空”路径，不会产生异步覆盖；图标完全由 bindInjectedIcon
        // 从模块配置绑定，快速启动的解码和归一化在后台完成。
        SYSTEM_LABELS[id]?.let { (zh, en) ->
            // HyperIsland 条目与其他系统磁贴保持完全相同的 QuickInfo 形态
            // （NATIVE + 空组件）：点击由注入的监听器消费，绝不依赖原生分发，
            // 否则不同 MIUI 构建会因 type 差异走未 hook 的路径导致点击无响应。
            return ShortcutTarget(
                "",
                "",
                customLabel ?: if (SidebarSectionConfig.isChinese()) zh else en,
                null,
            )
        }
        if (QuickLaunchFormat.isQuickLaunch(id)) {
            val entryId = QuickLaunchFormat.shortcutEntryId(id) ?: return null
            val payload = QuickLaunchFormat.shortcutPayload(id) ?: return null
            val context = appContext() ?: return null
            val customIcon = ConfigManager.getStringSet(PrefKeys.QUICK_FUNCTIONS_ICON_URIS, emptySet())
                .firstOrNull { it.startsWith("$entryId=") }
                ?.substringAfter('=')
            val customLabel = ConfigManager.getStringSet(PrefKeys.QUICK_FUNCTIONS_LABELS, emptySet())
                .firstOrNull { it.startsWith("$entryId=") }
                ?.substringAfter('=')
            // URL 条目没有组件可查，也不该因查不到而消失；标签退回主机名，
            // 与模块侧 QuickLaunchFormat.defaultLabel 同源，两侧显示一致。
            if (QuickLaunchFormat.isUrl(payload)) {
                val url = QuickLaunchFormat.urlOf(payload)
                if (url.isBlank()) return null
                return ShortcutTarget("", "", customLabel ?: QuickLaunchFormat.defaultLabel(url), customIcon)
            }
            val component = ComponentName.unflattenFromString(normalizeComponentId(payload)) ?: return null
            val activityInfo = runCatching {
                context.packageManager.getActivityInfo(component, 0)
            }.getOrNull() ?: return null
            return ShortcutTarget(
                component.packageName,
                component.className,
                customLabel ?: runCatching { activityInfo.loadLabel(context.packageManager).toString() }
                    .getOrDefault(component.className.substringAfterLast('.')),
                customIcon ?: activityInfo.applicationInfo?.let { rawApplicationIconUri(context, it) },
            )
        }
        return if ('/' in id) {
            // 第三方磁贴：icon 留空（见上方注释），默认图标走 loadInjectedDrawable。
            val pkg = id.substringBeforeLast('/')
            val component = ComponentName.unflattenFromString(normalizeComponentId(id)) ?: return null
            // 磁贴所属应用被卸载、或换了版本后服务改名，配置里只剩一个 id。
            // 继续注入只会得到「包名 + 占位图标」的死条目：点不动，设置页里又
            // 因为解析不出目录项而看不见 —— 用户根本删不掉。直接跳过。
            if (!isTileAvailable(component)) {
                Log.w(TAG, "skip unavailable tile: $id")
                return null
            }
            ShortcutTarget(
                pkg,
                "",
                customLabel ?: thirdPartyLabel(id),
                null,
            )
        } else {
            null
        }
    }

    /** 磁贴是否仍然可用：服务还在就注入（应用在、服务改名/删掉都不再注入）。 */
    private fun isTileAvailable(component: ComponentName): Boolean {
        val pm = appContext()?.packageManager ?: return true
        return runCatching { pm.getServiceInfo(component, 0) }.isSuccess
    }

    private data class ShortcutTarget(
        val packageName: String,
        val className: String,
        val label: String,
        val iconUri: String?,
    )

    /**
     * 取快速启动 id 的 payload：活动是组件名，URL 是 `url:...`。
     *
     * 拼装/解析规则统一在 [QuickLaunchFormat]，这里只做"解析失败时退回裸 id"的兜底。
     */
    private fun quickLaunchPayload(id: String): String =
        QuickLaunchFormat.shortcutPayload(id) ?: id.removePrefix(QuickLaunchFormat.SHORTCUT_ID_PREFIX)

    /** QuickInfo.icon 使用 Android 标准资源 URI，避免依赖 MIUI 私有 res:/ 方言。 */
    private fun rawApplicationIconUri(
        context: android.content.Context,
        info: android.content.pm.ApplicationInfo,
    ): String? {
        if (info.icon == 0) return null
        return "android.resource://${info.packageName}/${info.icon}"
    }

    private fun isInjectedShortcut(model: Any): Boolean = runCatching {
        val quickInfo = quickInfoFromModel(model) ?: return@runCatching false
        // The field order is stable on current builds, but use every String
        // field for stale-model cleanup so a future obfuscation reorder cannot
        // leave deleted quick launches in the replayed StateFlow list.
        quickInfoStringFields.any { field ->
            (field.get(quickInfo) as? String)?.startsWith(ID_PREFIX) == true
        }
    }.getOrDefault(false)

    private fun findShortcutModel(holder: Any): Any? {
        runCatching { holderCurrentModelField?.get(holder) }.getOrNull()?.let { model ->
            if (model.javaClass == shortcutCtor?.declaringClass) return model
        }
        runCatching { shortcutModelField?.get(holder) }.getOrNull()?.let { return it }
        var type: Class<*>? = holder.javaClass
        while (type != null && type != Any::class.java) {
            type.declaredFields.firstOrNull { field ->
                field.type == shortcutCtor?.declaringClass
            }?.let { field ->
                return runCatching {
                    field.isAccessible = true
                    field.get(holder)
                }.getOrNull()
            }
            var semanticShortcut: Any? = null
            type.declaredFields.forEach { field ->
                if (field.type.isPrimitive || field.type == String::class.java) return@forEach
                runCatching {
                    field.isAccessible = true
                    val value = field.get(holder)
                    if (value != null && value.javaClass == shortcutCtor?.declaringClass) {
                        semanticShortcut = value
                    }
                }
            }
            semanticShortcut?.let { return it }
            type = type.superclass
        }
        return null
    }

    private fun quickInfoFromModel(model: Any): Any? = runCatching {
        model.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.returnType == quickInfoClassType()
        }?.invoke(model)
            ?: shortcutQuickInfoField?.takeIf { it.declaringClass.isAssignableFrom(model.javaClass) }
                ?.get(model)
    }.getOrNull()

    private fun quickInfoClassType(): Class<*>? = quickInfoCtor?.declaringClass

    private fun quickInfoId(quickInfo: Any): String =
        runCatching { quickInfoStringFields.firstOrNull()?.get(quickInfo) as? String }.getOrNull().orEmpty()

    private fun quickInfoValue(quickInfo: Any, index: Int): String =
        runCatching { quickInfoStringFields.getOrNull(index)?.get(quickInfo) as? String }.getOrNull().orEmpty()

    /** 原生 w0.e 会再次走 IconCustomizer；注入条目直接绑定原始资源，避免空白图标。 */
    private fun bindInjectedIcon(holder: Any, model: Any) {
        installStateReceiver()
        val imageView = runCatching { shortcutIconViewField?.get(findFieldOwner(holder)) as? ImageView }.getOrNull()
            ?: findImageView(holder)
            ?: run { logNow("icon bind skipped: no image view on ${holder.javaClass.name}"); return }
        val quickInfo = quickInfoFromModel(model)
            ?: run { logNow("icon bind skipped: no quick info on ${model.javaClass.name}"); return }
        val componentId = quickInfoId(quickInfo).removePrefix(ID_PREFIX)
        val isQuickLaunch = QuickLaunchFormat.isQuickLaunch(componentId)
        tileViews.entries.removeAll { it.value === imageView }
        if (isQuickLaunch) {
            bindQuickLaunchIcon(imageView, componentId)
            return
        }
        quickIconBindings.remove(imageView)
        tileViews[componentId] = imageView
        bindCachedTileIcon(imageView, componentId)
        if (queriedStates.add(componentId)) {
            requestTileState(imageView.context, componentId)
        }
    }

    private fun installDirectShortcutClick(holder: Any, model: Any) {
        val itemView = runCatching {
            holder.javaClass.methods.firstOrNull {
                it.name == "getItemView" && it.parameterCount == 0
            }?.invoke(holder) as? View
        }.getOrNull() ?: findItemView(holder) ?: return
        val context = itemView.context
        logNow("install click listener holder=${holder.javaClass.name} id=${quickInfoFromModel(model)?.let(::quickInfoId)}")
        bindInjectedIcon(holder, model)
        val click = View.OnClickListener {
            Log.i(TAG, "direct shortcut view clicked")
            handleInjectedModelClick(model, context)
            bindInjectedIcon(holder, model)
        }
        // MIUI builds differ on whether the holder, its card, or the icon owns
        // the click listener. Bind all views in this injected card so custom
        // HyperIsland entries cannot be swallowed by a child view.
        fun bind(view: View) {
            view.setOnClickListener(click)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) bind(view.getChildAt(index))
            }
        }
        bind(itemView)
    }

    private fun findItemView(holder: Any): View? {
        var type: Class<*>? = holder.javaClass
        while (type != null && type != Any::class.java) {
            type.declaredFields.firstOrNull { View::class.java.isAssignableFrom(it.type) }?.let { field ->
                return runCatching {
                    field.isAccessible = true
                    field.get(holder) as? View
                }.getOrNull()
            }
            type = type.superclass
        }
        return null
    }

    private fun findImageView(holder: Any): ImageView? {
        var type: Class<*>? = holder.javaClass
        while (type != null && type != Any::class.java) {
            type.declaredFields.firstOrNull { ImageView::class.java.isAssignableFrom(it.type) }?.let { field ->
                return runCatching {
                    field.isAccessible = true
                    field.get(holder) as? ImageView
                }.getOrNull()
            }
            type = type.superclass
        }
        return null
    }

    private fun findFieldOwner(instance: Any): Any = instance

    /**
     * 取目标包的上下文，并把它**自己的主题**套上去。
     *
     * `createPackageContext` 出来的 Context 带的是「按 targetSdk 选的默认主题」，
     * 直接用它解析图标会把图标 XML 里的 `?attr/...` 按默认主题求值 —— 图标本体
     * 若是矢量图或带主题色，画出来就是一坨灰。套上 `applicationInfo.theme`
     * （目标包自己声明的主题）后才是它本来的颜色。
     *
     * 拿不到主题（绝大多数普通应用）时行为与之前完全一致。
     */
    private fun packageContextOf(context: android.content.Context, pkg: String): android.content.Context? =
        runCatching {
            val packageContext = context.createPackageContext(pkg, android.content.Context.CONTEXT_IGNORE_SECURITY)
            val theme = runCatching { packageContext.applicationInfo?.theme }.getOrNull() ?: 0
            if (theme != 0) runCatching { packageContext.setTheme(theme) }
            packageContext
        }.getOrNull()

    /**
     * 从模块 APK 里按资源名取 drawable。
     *
     * 安全中心的 AssetManager 没有加载模块的资源表，`getIdentifier(name, type, pkg)`
     * 必须建立在 [Context.createPackageContext] 出来的上下文上，否则永远返回 0。
     */
    private fun moduleDrawable(context: Context, name: String): Drawable? = runCatching {
        val packageContext = packageContextOf(context, SystemTileCatalogProtocol.MODULE_PKG) ?: return null
        val resId = packageContext.resources.getIdentifier(name, "drawable", packageContext.packageName)
        if (resId == 0) null else packageContext.getDrawable(resId)
    }.getOrNull()

    private fun loadInjectedDrawable(context: android.content.Context, id: String): Drawable? {
        if (id.startsWith("hyperisland_")) return moduleDrawable(context, HYPER_ISLAND_ICON_RES)
        val component = ComponentName.unflattenFromString(normalizeComponentId(id)) ?: return null
        return runCatching {
            val info = context.packageManager.getServiceInfo(component, 0)
            val iconRes = if (info.icon != 0) info.icon else info.applicationInfo?.icon ?: 0
            if (iconRes == 0) return@runCatching null
            val packageContext = packageContextOf(context, info.packageName) ?: return@runCatching null
            packageContext.resources.getDrawable(iconRes, packageContext.theme)
        }.getOrNull()
    }

    private fun loadActivityDrawable(context: android.content.Context, id: String): Drawable? {
        val component = ComponentName.unflattenFromString(normalizeComponentId(id)) ?: return null
        return runCatching {
            val info = context.packageManager.getActivityInfo(component, 0)
            val iconRes = info.applicationInfo?.icon ?: 0
            if (iconRes == 0) return@runCatching null
            val packageContext = packageContextOf(context, info.packageName) ?: return@runCatching null
            packageContext.resources.getDrawable(iconRes, packageContext.theme)
        }.getOrNull()
    }

    /** Decode the icon URI written into QuickInfo before falling back to package resources. */
    private fun loadIconUri(context: android.content.Context, uri: String?): Drawable? {
        if (uri.isNullOrBlank()) return null
        return runCatching {
            when {
                uri.startsWith("android.resource://") -> {
                    val parsed = android.net.Uri.parse(uri)
                    val resourcePackage = parsed.authority ?: return@runCatching null
                    val resourceId = parsed.pathSegments.lastOrNull()?.toIntOrNull()
                        ?: return@runCatching null
                    val packageContext = packageContextOf(context, resourcePackage)
                        ?: return@runCatching null
                    packageContext.getDrawable(resourceId)
                }
                uri.startsWith("content://") || uri.startsWith("file://") -> {
                    context.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use { input ->
                        android.graphics.BitmapFactory.decodeStream(input)?.let {
                            android.graphics.drawable.BitmapDrawable(context.resources, it)
                        }
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    /**
     * 系统磁贴图标。
     *
     * 首选 [SystemTileCatalogStore]：图标由 SystemUI 从磁贴本体（`QSTile.State.icon`）
     * 取出后随目录推来，是**真的那个图标**，不需要猜名字。
     *
     * 后面的名字表只作最后的兜底，实际几乎不会命中，原因有两层：
     *   1. 名字本身就是猜的；
     *   2. 更根本的是 `context.resources` 是安全中心自己的 Resources，它的
     *      AssetManager **没有加载 SystemUI 的 APK**，`AssetManager2::GetResourceId`
     *      按包名查不到 PackageGroup 就直接返回 0 —— 所以这里连
     *      `getIdentifier(name, "drawable", "com.android.systemui")` 也拿不到东西，
     *      必须像 [loadInjectedDrawable] 那样走 `createPackageContext`。
     */
    private fun loadSystemDrawable(context: android.content.Context, id: String): Drawable? {
        SystemTileCatalogStore.iconFor(context, id)?.let { return it }
        val names = SystemTileSpecs.entry(id)?.iconNames.orEmpty()
        if (names.isEmpty()) return null
        for (pkg in DRAWABLE_PACKAGES) {
            for (name in names) {
                val drawable = runCatching {
                    // framework 永远在本地 AssetManager 里，可以直查；
                    // 其它包必须先 createPackageContext 把 APK 载进来。
                    val res = if (pkg == "android") {
                        context.resources
                    } else {
                        packageContextOf(context, pkg)?.resources ?: return@runCatching null
                    }
                    val resId = res.getIdentifier(name, "drawable", pkg)
                    if (resId == 0) null else res.getDrawable(resId, null)
                }.getOrNull()
                if (drawable != null) return drawable
            }
        }
        return null
    }

    private fun styleTileIcon(imageView: ImageView, source: Drawable?, enabled: Boolean, colorIcon: Boolean = false, normalized: Boolean = false) {
        val density = imageView.resources.displayMetrics.density
        if (!originalIconBounds.containsKey(imageView)) {
            val lp = imageView.layoutParams
            originalIconBounds[imageView] = intArrayOf(lp?.width ?: -2, lp?.height ?: -2)
        }
        val size = (46f * density).toInt()
        val padding = (8f * density).toInt()
        imageView.layoutParams?.let { params ->
            if (params.width != size || params.height != size) {
                params.width = size
                params.height = size
                imageView.layoutParams = params
            }
        }
        imageView.setPadding(padding, padding, padding, padding)
        imageView.translationX = 2f * density
        // 用 FIT_CENTER 而不是 CENTER_INSIDE：后者在 drawable 比控件小时**不放大**，
        // 归一化一旦退化（返回原图）就会原样偏小；FIT_CENTER 两个方向都兜住。
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        // 样式自定义：开关打开时整套配色换成用户在设置页选的那四个；关掉时原样走下面的
        // 硬编码分支，视觉与改造前完全一致。颜色都是 ARGB —— 默认底色本身带 alpha
        // （磁贴要透出侧边栏底衬），GradientDrawable.setColor 与 setTint 都吃 ARGB，
        // alpha 通道原样保留、不做任何裁剪。
        val customStyle = ShortcutStyleConfig.enabled
        imageView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12f * density
            // 彩色图标开启时，激活态改用强调色背景，图标本身保持原色。
            setColor(
                when {
                    customStyle -> ShortcutStyleConfig.background(enabled)
                    colorIcon && enabled -> Color.parseColor("#3982FA")
                    enabled -> Color.parseColor("#CCE7E7E9")
                    else -> Color.parseColor("#CC4A4A50")
                },
            )
        }
        val tintColor = if (customStyle) {
            ShortcutStyleConfig.iconColor(enabled)
        } else {
            Color.parseColor(if (enabled) "#3982FA" else "#F5F5F7")
        }
        val iconAlpha = if (enabled) 255 else 204
        if (colorIcon) {
            imageView.imageTintList = null
            imageView.imageTintMode = null
            imageView.clearColorFilter()
            imageView.imageAlpha = 255
        } else {
            imageView.imageTintList = ColorStateList.valueOf(tintColor)
            imageView.imageTintMode = PorterDuff.Mode.SRC_IN
        }
        // tint 必须烘焙到归一化之后的最终实例：归一化返回的是新的 BitmapDrawable，
        // 源实例上的 setTint 不会带过去；烘焙后即使视图级着色被原生清掉，
        // 展示实例也保持单色。
        //
        // 这里取代了旧的 cropQuickLaunchDrawable：后者以"非白且不透明"作内容判据，
        // 而 QS 磁贴图标大量是**白色单色字形**，会被整体判成留白直接原图返回 ——
        // 于是同一排里混着"归一化过"和"没归一化"两种视觉尺寸，就是"有的很小"。
        // [IconNormalizer] 改以 alpha 通道判形状，白字形一样能量准边界。
        val display = source
            ?.let { if (normalized) it else normalizedIcon(imageView.context, it, trimWhitePlate = true) }
            ?.let { it.constantState?.newDrawable(imageView.resources) ?: it }
            ?.mutate()?.apply {
            if (colorIcon) {
                clearColorFilter()
                setAlpha(255)
            } else {
                setTint(tintColor)
                setAlpha(iconAlpha)
            }
        }
        imageView.setImageDrawable(display)
    }

    /**
     * 归一化并缓存：把图标的可见内容居中放大到铺满 [ICON_CANVAS_SIZE] 画布。
     *
     * 之所以要有缓存：本方法会把 drawable 铺到 512×512 再逐像素量边界，
     * 而侧边栏条目会被反复绑定。按 drawable 实例缓存（key 弱引用），
     * [SystemTileCatalogStore] 的 iconCache 保证同一磁贴复用同一实例。
     *
     * @param trimWhitePlate 是否剔除"白底 + 图形"里的白底。磁贴图标要：白底会把
     *        中间的图形衬得偏小；应用图标不要：那里的白底是设计的一部分。
     * @param contentInset  内容四周留白比例，用来把图标从"顶满"收回来一点，
     *        对齐原生快捷功能的视觉尺寸。
     */
    private fun normalizedIcon(
        context: Context,
        source: Drawable,
        trimWhitePlate: Boolean,
        cornerPercent: Float = 0f,
        contentInset: Float = 0f,
    ): Drawable = synchronized(normalizedIconCache) {
        val slot = normalizedIconCache.getOrPut(source) { HashMap(2) }
        slot.getOrPut("$trimWhitePlate/$cornerPercent/$contentInset") {
            IconNormalizer.normalizeDrawable(
                context,
                source,
                ICON_CANVAS_SIZE,
                contentInset = contentInset,
                trimWhitePlate = trimWhitePlate,
                cornerPercent = cornerPercent,
            )
        }
    }

    /**
     * Quick launch uses the real application artwork rather than the monochrome
     * QS tile treatment. Keep the host's own geometry and let the drawable sit
     * inside it, matching the sidebar's cover-style icon presentation.
     *
     * **尺寸与圆角都跟原生条目走**：布局参数不覆写，只把磁贴样式先前改过的值
     * 回填成原生的（[originalIconBounds]）。原生的应用图标由宿主布局决定大小、
     * 由 IconCustomizer 套形状；我们唯一要做的就是别把它改掉 —— 之前写死
     * `MATCH_PARENT` 会让图标铺满整个单元格，就是"全尺寸、大小不对"。
     */
    private fun styleQuickLaunchIcon(imageView: ImageView, source: Drawable?, normalized: Boolean = false) {
        originalIconBounds[imageView]?.let { bounds ->
            imageView.layoutParams?.let { params ->
                if (params.width != bounds[0] || params.height != bounds[1]) {
                    params.width = bounds[0]
                    params.height = bounds[1]
                    imageView.layoutParams = params
                }
            }
        }
        imageView.setPadding(0, 0, 0, 0)
        imageView.translationX = 0f
        // 用 FIT_CENTER 而不是 CENTER_CROP：位图已归一化为正方形且内容铺满，
        // 两个方向缩放一致；CROP 在非正方单元格里反而会把圆角切掉。
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        imageView.background = null
        imageView.imageTintList = null
        imageView.imageTintMode = null
        imageView.clearColorFilter()
        imageView.imageAlpha = 255
        // 同样先归一化：activity 图标常带大量透明边距（圆形图标尤其明显），
        // 不处理就比同排的小一圈。trimWhitePlate 传 false（应用图标的白底是
        // 设计的一部分），cornerPercent 传正值（静态图标本身是满幅方图，需要切圆角），
        // contentInset 补回原生自适应图标那圈内边距（归一化是把内容顶满的）。
        val display = source
            ?.let {
                if (normalized) it else normalizedIcon(
                    imageView.context,
                    it,
                    trimWhitePlate = false,
                    cornerPercent = QUICK_LAUNCH_ICON_CORNER_PERCENT,
                    contentInset = QUICK_LAUNCH_ICON_INSET_PERCENT,
                )
            }
            ?.mutate()?.apply {
                clearColorFilter()
                alpha = 255
            }
        imageView.setImageDrawable(display)
    }

    /** 缓存处理后的图标，滚动重绑不再解码或逐像素归一化。 */
    private fun bindCachedTileIcon(view: ImageView, id: String) {
        val context = view.context.applicationContext
        val uri = customIconUri(id).orEmpty()
        val config = view.resources.configuration
        val generation = synchronized(quickIconLock) { quickIconGeneration }
        val key = "tile/$generation/$id/$uri/${config.densityDpi}/${config.uiMode}"
        val previous = quickIconBindings.put(view, key)
        val cached = synchronized(quickIconLock) { quickIconCache.get(key) }
        if (cached != null) {
            styleTileIcon(view, cached, tileState[id] == true, colorIconEnabled(id), normalized = true)
            return
        }
        if (previous != key) styleTileIcon(view, null, tileState[id] == true, colorIconEnabled(id))
        if (!synchronized(quickIconLock) { pendingQuickIcons.add(key) }) return
        quickIconExecutor.execute {
            val loaded = runCatching {
                val source = loadIconUri(context, uri)
                    ?: loadInjectedDrawable(context, id)
                    ?: loadSystemDrawable(context, id)
                    ?: context.getDrawable(android.R.drawable.ic_menu_info_details)
                source?.let {
                    IconNormalizer.normalizeDrawable(context, it, ICON_CANVAS_SIZE, trimWhitePlate = true)
                }
            }.getOrNull()
            val published = synchronized(quickIconLock) {
                pendingQuickIcons.remove(key)
                if (loaded != null && generation == quickIconGeneration) {
                    quickIconCache.put(key, loaded)
                    true
                } else false
            }
            if (published && loaded != null) iconHandler.post {
                if (synchronized(quickIconLock) { generation != quickIconGeneration }) return@post
                quickIconBindings.entries.toList().forEach { (target, boundKey) ->
                    if (boundKey == key) {
                        styleTileIcon(target, loaded, tileState[id] == true, colorIconEnabled(id), normalized = true)
                    }
                }
            }
        }
    }

    private fun bindQuickLaunchIcon(view: ImageView, id: String) {
        val context = view.context.applicationContext
        val payload = quickLaunchPayload(id)
        val entry = QuickLaunchFormat.shortcutEntryId(id) ?: return
        val uri = ConfigManager.getStringSet(PrefKeys.QUICK_FUNCTIONS_ICON_URIS, emptySet())
            .firstOrNull { it.startsWith("$entry=") }?.substringAfter('=').orEmpty()
        val configuration = view.resources.configuration
        val generation = synchronized(quickIconLock) { quickIconGeneration }
        val key = "$generation/$id/$uri/${configuration.densityDpi}/${configuration.uiMode}"
        val previous = quickIconBindings.put(view, key)
        val cached = synchronized(quickIconLock) { quickIconCache.get(key) }
        if (cached != null) {
            styleQuickLaunchIcon(view, cached.constantState?.newDrawable(view.resources) ?: cached, normalized = true)
            return
        }
        if (previous != key) styleQuickLaunchIcon(view, null, normalized = true)
        if (!synchronized(quickIconLock) { pendingQuickIcons.add(key) }) return
        quickIconExecutor.execute {
            val loaded = runCatching {
                val source = (loadIconUri(context, uri)
                    ?: if (QuickLaunchFormat.isUrl(payload)) moduleDrawable(context, URL_ICON_RES)
                    else loadActivityDrawable(context, payload))
                    ?: context.getDrawable(android.R.drawable.ic_menu_info_details)
                source?.let {
                    IconNormalizer.normalizeDrawable(
                        context, it, ICON_CANVAS_SIZE,
                        contentInset = QUICK_LAUNCH_ICON_INSET_PERCENT,
                        trimWhitePlate = false,
                        cornerPercent = QUICK_LAUNCH_ICON_CORNER_PERCENT,
                    )
                }
            }.getOrNull()
            val published = synchronized(quickIconLock) {
                pendingQuickIcons.remove(key)
                if (loaded != null && generation == quickIconGeneration) {
                    quickIconCache.put(key, loaded)
                    true
                } else false
            }
            if (published && loaded != null) iconHandler.post {
                if (synchronized(quickIconLock) { generation != quickIconGeneration }) return@post
                quickIconBindings.entries.toList().forEach { (target, boundKey) ->
                    if (boundKey == key) {
                        styleQuickLaunchIcon(target, loaded.constantState?.newDrawable(target.resources) ?: loaded, normalized = true)
                    }
                }
            }
        }
    }

    private fun resetNativeIcon(holder: Any) {
        val imageView = findImageView(holder) ?: return
        quickIconBindings.remove(imageView)
        // 视图已复用给原生条目：移除 tileViews 注册，防止状态广播按陈旧
        // componentId 找到该视图并重新套用注入磁贴的样式。
        tileViews.entries.removeAll { it.value === imageView }
        imageView.background = null
        imageView.setPadding(0, 0, 0, 0)
        imageView.translationX = 0f
        // 清理视图级着色，避免注入磁贴的样式串到复用的原生条目。
        imageView.imageTintList = null
        imageView.imageTintMode = null
        imageView.clearColorFilter()
        imageView.imageAlpha = 255
        originalIconBounds[imageView]?.let { bounds ->
            imageView.layoutParams = imageView.layoutParams?.apply {
                width = bounds[0]
                height = bounds[1]
            }
        }
    }

    private fun normalizeComponentId(id: String): String = id.replace("\\", "")

    /** 读取条目的自定义图标 URI；未设置或已恢复默认时返回 null。 */
    private fun customIconUri(id: String): String? =
        ConfigManager.getStringSet(PrefKeys.SHORTCUTS_CUSTOM_ICON_URIS, emptySet())
            .firstOrNull { it.startsWith("$id=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }

    /** 彩色图标开关：开启后图标保持原色，磁贴激活态以强调色背景提示。 */
    private fun colorIconEnabled(id: String): Boolean {
        val set = ConfigManager.getStringSet(PrefKeys.SHORTCUTS_COLOR_ICONS, emptySet())
        return id in set || normalizeComponentId(id) in set
    }

    /**
     * 配置变化（快捷方式增删/排序/自定义名称/图标/恢复默认）后，重新发射缓存的
     * 原生列表，让已 hook 的 StateFlow setter / adapter 提交路径重新执行 [inject]，
     * 面板无需重启作用域即可实时刷新。
     */
    private fun refreshInjectedShortcuts() {
        val native = cachedNativeModels
        if (native == null || native.isEmpty()) return
        if (!isLikelyAllAppsList(native)) return
        val method = stateFlowMethod
        val instance = stateFlowInstance
        if (method != null && instance != null) {
            if (runCatching { method.invoke(instance, native) }.isSuccess) return
        }
        val adapter = adapterMethod
        val adapterTarget = adapterInstance
        if (adapter != null && adapterTarget != null) {
            runCatching { adapter.invoke(adapterTarget, native) }
        }
    }

    /**
     * 清掉 SpanSizeLookup 的 span 索引缓存。
     *
     * 我们按“标题/分割线占满整行”改写了 getSpanSize 的返回值，但库内部缓存的
     * 行内索引仍按旧 span 记录；不清掉就会出现“一行只有 1 个图标还靠右”这种错行。
     */
    private fun invalidateSpanCache() {
        val lookup = activeSpanLookup ?: return
        val base = lookup.javaClass.superclass ?: return
        base.declaredMethods.asSequence()
            .filter { it.parameterCount == 0 && it.returnType == Void.TYPE }
            .forEach { method -> runCatching { method.isAccessible = true; method.invoke(lookup) } }
    }

    /**
     * 侧边栏刚打开（或面板刚展开）：标记下一次列表提交后定位到应用段。
     *
     * 宿主在打开后才提交列表（缓存命中时甚至直接复用），所以滚动要等数据到位；
     * 这里只置标记，真正的滚动在 [inject] 提交完列表后执行一次。
     */
    internal fun notifySidebarOpened() {
        scrollToAppsPending = true
        // 关键：在面板展开这一帧就请求落位。scrollToPositionWithOffset 只是登记位置，
        // 下一次 layout 才生效——只要赶在首帧之前调用，用户看不到「先顶部再跳」。
        // 之前的 600ms 兜底正是那种跳动的来源。
        val position = resolveAppsSectionStart()
        if (position > 0) SidebarColumnsHook.scrollPanelTo(position)
        // 数据可能还没提交（首次展开），补一次复查；已到位时内部会直接返回。
        iconHandler.postDelayed({
            if (scrollToAppsPending) scheduleScrollToApps()
        }, 260L)
    }

    /**
     * 把「全部应用」面板滚到应用段起点。
     *
     * 应用段第一项就是最近使用/多任务应用（[sortByRecent] 已置顶），所以展开侧边栏后
     * 首屏直接是最近应用，上方那段快捷方式需要自己上滑才看到。
     */
    private fun scheduleScrollToApps() {
        // 宿主先提交一版「还没分组」的列表，真正的分组列表是随后的第二次提交。
        // 没有注入标题说明还没分组：保留标记，等下一次提交再定位。
        val grouped = activeAdapterModels.any { isInjectedTitle(it) }
        val position = resolveAppsSectionStart()
        if (!grouped) return
        if (position <= 0) {
            scrollToAppsPending = false
            return
        }
        // 跨 ClassLoader 不能直接引用 RecyclerView，滚动由 ColumnsHook 反射执行。
        SidebarColumnsHook.scrollPanelTo(position)
        scrollToAppsPending = false
    }

    /**
     * 应用段起点：优先用注入时记下的下标，回落为「列表里第一个真正的应用条目」。
     *
     * 宿主先提交一版不含分组标题的列表时 [appsSectionStart] 会是 0；缓存命中时也可能
     * 停留在旧值。按模型类型重新扫一遍更稳：第一个带包名、且不是注入项的位置就是
     * 应用段首项（也就是最近使用/多任务应用）。
     */
    private fun resolveAppsSectionStart(): Int {
        if (appsSectionStart > 0) return appsSectionStart
        val models = activeAdapterModels
        if (models.isEmpty()) return appsSectionStart
        val injectedTitles = this.injectedTitles
        for (index in models.indices) {
            val item = models[index]
            if (item in injectedTitles) continue
            if (isInjectedShortcut(item) || isInjectedTitle(item)) continue
            if (isDividerModel(item)) continue
            if (titleModelType?.isInstance(item) == true) continue
            // 原生「快捷功能」条目同样带 packageName（录音机/钱包等），必须跳过，
            // 否则会把它当成应用段的第一个应用。
            if (looksLikeQuickFunction(item)) continue
            val pkg = packageNameOf(item, emptySet()).orEmpty()
            if (pkg.isNotBlank()) return index
        }
        return appsSectionStart
    }

    private fun logNow(message: String) {
        ConfigManager.module()?.let { log(it, message) }
    }

    private fun installConfigChangeListener() {
        if (configListenerRegistered) return
        ConfigManager.addChangeListener {
            configGeneration++
            SidebarRecentApps.invalidate()
            synchronized(quickIconLock) {
                quickIconGeneration++
                quickIconCache.evictAll()
            }
            refreshInjectedShortcuts()
        }
        configListenerRegistered = true
    }

    /**
     * 引导系统磁贴目录。
     *
     * 先加载磁盘缓存，让"本机支持哪些磁贴"这个判定在面板首次渲染前就生效；
     * 再主动向 SystemUI 拉取最新一份（补齐真图标与真实文案）。
     *
     * 之所以是"主动拉"而不是干等广播：两个进程的启动顺序不确定，SystemUI 广播那次
     * 安全中心可能还没起来。另外 SystemUI 的宿主本身也可能尚未就绪而丢弃请求，
     * 所以隔几秒补拉两次。
     */
    private fun bootstrapSystemCatalog() {
        val context = appContext() ?: return
        SystemTileCatalogStore.loadFromDisk(context)
        val handler = Handler(Looper.getMainLooper())
        listOf(0L, 6_000L, 20_000L).forEach { delay ->
            handler.postDelayed({
                if (!SystemTileCatalogStore.ready) SystemTileCatalogStore.requestCatalog(context)
            }, delay)
        }
    }

    private fun installStateReceiver() {
        if (stateReceiverInstalled) return
        val context = appContext() ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == SystemTileCatalogProtocol.ACTION_CATALOG) {
                    onSystemCatalog(context, intent)
                    return
                }
                if (intent.action != SidebarQsBridgeHook.ACTION_STATE) return
                val rawId = intent.getStringExtra(SidebarQsBridgeHook.EXTRA_COMPONENT)
                    ?: intent.getStringExtra(SidebarQsBridgeHook.EXTRA_SPEC)
                    ?: return
                val id = if (tileViews.containsKey(rawId)) rawId
                    else specToCatalogId[rawId] ?: rawId
                val enabled = intent.getBooleanExtra(SidebarQsBridgeHook.EXTRA_ENABLED, false)
                val toggleable = intent.getBooleanExtra(SidebarQsBridgeHook.EXTRA_TOGGLEABLE, false)
                tileState[id] = enabled
                if (toggleable) toggleableTiles.add(id) else toggleableTiles.remove(id)
                tileViews[id]?.let { view ->
                    bindCachedTileIcon(view, id)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(SidebarQsBridgeHook.ACTION_STATE)
            addAction(SystemTileCatalogProtocol.ACTION_CATALOG)
        }
        runCatching {
            val register = Context::class.java.getMethod(
                "registerReceiver", BroadcastReceiver::class.java, IntentFilter::class.java, Int::class.javaPrimitiveType,
            )
            // 必须 RECEIVER_EXPORTED(=2)。原先写 4 并注释为 EXPORTED，但 API 33+ 里
            // 4 == RECEIVER_NOT_EXPORTED，等于主动拒收外部广播 —— 这正是"点击正常、
            // 状态永远回不来"的根因：
            //   安全中心 uid 1000（核心 uid）→ SystemUI 的 NOT_EXPORTED 接收器 会被豁免，送达；
            //   SystemUI uid 10xxx          → 安全中心的 NOT_EXPORTED 接收器 被丢弃。
            // 再叠加发送端没 setPackage（隐式广播），状态通道必然静默死亡。
            register.invoke(context, receiver, filter, Context.RECEIVER_EXPORTED)
            stateReceiverInstalled = true
        }.recoverCatching { context.registerReceiver(receiver, filter) }
    }

    /**
     * 收到 SystemUI 推来的系统磁贴目录。
     *
     * 目录同时决定三件事：哪些系统磁贴可以注入（本机不支持的不在其中）、
     * 用哪个真图标、以及真实文案。
     *
     * 顺序很重要：先落 [SystemTileCatalogStore]，再重绑已有图标，最后重新注入一次。
     * 重新注入是必需的 —— 可用集变了意味着**条目增删**，只重绑图标无法移除
     * 那些本机并不支持的旧条目。
     */
    private fun onSystemCatalog(context: Context, intent: Intent) {
        val entries = SystemTileCatalogProtocol.readEntries(intent)
        if (entries.isEmpty()) return
        if (entries.map { it.spec }.toSet() == SystemTileCatalogStore.specsSnapshot()) return
        SystemTileCatalogStore.onCatalog(context, entries)
        synchronized(quickIconLock) {
            quickIconGeneration++
            quickIconCache.evictAll()
        }
        ConfigManager.module()?.let { log(it, "system catalog: ${entries.size} tiles") }
        tileViews.entries.toList().forEach { (id, view) ->
            bindCachedTileIcon(view, id)
        }
        refreshInjectedShortcuts()
    }

    private fun requestTileState(context: Context, id: String) {
        val component = id.takeIf { '/' in it }
        val spec = if (component == null) systemTileSpec(id) else null
        if (component == null && spec == null) return
        context.sendBroadcast(
            Intent(SidebarQsBridgeHook.ACTION_QUERY_STATE)
                .setPackage("com.android.systemui")
                .putExtra(SidebarQsBridgeHook.EXTRA_COMPONENT, component)
                .putExtra(SidebarQsBridgeHook.EXTRA_SPEC, spec),
        )
    }

    /** 原生 ViewHolder 会把 TileService 类名当 Activity 类名；这里改为可工作的通用动作。 */
    private fun handleInjectedClick(holder: Any): Boolean {
        val model = findShortcutModel(findFieldOwner(holder))
        if (model == null) {
            Log.e(TAG, "click dispatch holder has no model: ${holder.javaClass.name} current=${holderCurrentModelField?.name} shortcut=${shortcutModelField?.name}")
            return false
        }
        val quickInfo = quickInfoFromModel(model)
        if (quickInfo == null) {
            Log.e(TAG, "click dispatch model has no QuickInfo: ${model.javaClass.name}")
            return false
        }
        // 只有模块自己注入的条目才接管点击。
        //
        // 注入项与宿主原生「快捷功能」共用同一个 ShortcutHolder 类，而 launchById 对任何
        // id（含空串）都会走 QS bridge 并返回 true。以前这里不判前缀，结果：
        //   - 编辑态点「快捷功能」角上的 + → 被吞掉，原生不执行 → 加不进去；
        //   - 非编辑态点原生磁贴 → 走我们的桥而不是宿主实现。
        // 原生条目一律原样放行，交还宿主处理。
        if (!quickInfoId(quickInfo).startsWith(ID_PREFIX)) return false
        val context = runCatching {
            (shortcutIconViewField?.get(holder) as? ImageView)?.context
        }.getOrNull() ?: appContext() ?: return false
        return handleInjectedModelClick(model, context)
    }

    private fun handleInjectedModelClick(model: Any, context: android.content.Context): Boolean {
        val quickInfo = quickInfoFromModel(model) ?: return false
        val id = normalizeComponentId(quickInfoId(quickInfo).removePrefix(ID_PREFIX))
        val handled = launchById(context, id)
        if (handled && shouldAutoClose(id)) {
            if (!SidebarCloseHook.closeSidebar()) {
                Log.w(TAG, "auto close requested but failed")
            }
        }
        return handled
    }

    /**
     * 点击这一类条目后是否收起侧边栏。
     *
     * 两条常量规则，与模式取值无关：
     * - **打开应用一定收起** —— 原生侧边栏点应用就是这么做的，属于基础行为，
     *   不能被「仅快捷方式 / 仅快速启动」这两个模式排除掉。侧边栏自带的应用条目
     *   本来就由宿主自己收起（我们没接管它的点击），这里说的是模块注入的 `app:` 条目。
     * - **开关类磁贴一定不收起** —— WiFi/蓝牙这类点完原地切换，收掉很别扭；
     *   由 [toggleableTiles] 在运行期识别。
     *
     * 剩下的（内置快捷方式、快速启动）才按 [PrefKeys.SIDEBAR_AUTO_CLOSE_MODE] 分流。
     */
    internal fun shouldAutoClose(id: String): Boolean {
        if (id.isBlank()) return false
        val mode = ConfigManager.getString(PrefKeys.SIDEBAR_AUTO_CLOSE_MODE, PrefKeys.AUTO_CLOSE_ALL)
        if (mode == PrefKeys.AUTO_CLOSE_OFF) return false
        // 开关类磁贴保持展开（点一下 WiFi 就把侧边栏收掉会很别扭）。
        if (toggleableTiles.contains(id)) return false
        val category = entryCategory(id)
        // 应用：始终收起，不受模式限制。
        if (category == CATEGORY_APP) return true
        return when (mode) {
            PrefKeys.AUTO_CLOSE_ALL -> true
            PrefKeys.AUTO_CLOSE_SHORTCUTS -> category == CATEGORY_SHORTCUT
            PrefKeys.AUTO_CLOSE_QUICK_LAUNCH -> category == CATEGORY_QUICK_LAUNCH
            else -> false
        }
    }

    private fun entryCategory(id: String): String = when {
        SidebarQuickSlotConfig.isApp(id) -> CATEGORY_APP
        QuickLaunchFormat.isQuickLaunch(id) -> CATEGORY_QUICK_LAUNCH
        else -> CATEGORY_SHORTCUT
    }

    /**
     * 按条目 id 启动。既服务于注入到「全部应用」面板的快捷方式，也服务于两列模式下
     * 速记旁那一格（[SidebarDockSlotHook]），两者共用同一套分流规则。
     */
    internal fun launchById(context: android.content.Context, id: String): Boolean {
        if (SidebarQuickSlotConfig.isApp(id)) {
            val pkg = SidebarQuickSlotConfig.packageOf(id)
            val intent = runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent == null) {
                Log.w(TAG, "launch app unavailable: $pkg")
                return true
            }
            runCatching { context.startActivity(intent) }
                .onFailure { Log.w(TAG, "launch app failed: $pkg", it) }
            return true
        }
        if (id == "hyperisland_motion_photo" || id == "hyperisland_screen_record") {
            Log.i(TAG, "HyperIsland shortcut clicked: $id context=${context.packageName}")
            // 客户端内部已捕获常规失败；外层再兜底，避免异常击穿安全中心进程。
            runCatching { HyperIslandScreenRecorderClient.start(context, id == "hyperisland_motion_photo") }
                .onFailure { Log.e(TAG, "HyperIsland dispatch failed", it) }
            return true
        }
        if (toggleableTiles.contains(id)) {
            val enabled = !(tileState[id] ?: false)
            tileState[id] = enabled
            tileViews[id]?.let { view ->
                bindCachedTileIcon(view, id)
            }
        }
        if (QuickLaunchFormat.isQuickLaunch(id)) {
            val payload = quickLaunchPayload(id)
            // URL 条目交给系统分发：http(s) 落到浏览器，自定义 scheme 落到声明它的应用。
            // 与 activity 一样从安全中心进程 startActivity，必须带 NEW_TASK。
            if (QuickLaunchFormat.isUrl(payload)) {
                val url = QuickLaunchFormat.urlOf(payload)
                if (url.isNotBlank()) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                        .onFailure { Log.w(TAG, "launch url failed: $url", it) }
                }
                return true
            }
            val component = ComponentName.unflattenFromString(payload)
                ?: return true
            val intent = Intent().setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure { Log.w(TAG, "launch explicit activity failed: ${component.flattenToShortString()}", it) }
            return true
        }
        if ('/' in id) {
            val component = ComponentName.unflattenFromString(id)
            // 这是 TileService，不是 Activity；绝不再回退到小窗启动应用。
            // clickTile 失败时也消费点击，避免产生错误的“打开应用”行为。
            if (component != null) {
                sendQsBridgeClick(context, component.flattenToString(), null)
            }
            return true
        }
        sendQsBridgeClick(context, null, systemTileSpec(id))
        return true
    }

    /**
     * 两列模式下「速记旁那一格」的图标。规则与 [bindInjectedIcon] 保持一致：
     * 应用取应用图标，快速启动依次取自定义图标 / 活动图标 / 内置 URL 图标，
     * 内置快捷方式依次取自定义图标 / 磁贴图标 / 系统磁贴图标。
     */
    internal fun slotIcon(context: android.content.Context, id: String): Drawable? {
        if (id.isBlank()) return null
        if (SidebarQuickSlotConfig.isApp(id)) {
            return runCatching { context.packageManager.getApplicationIcon(SidebarQuickSlotConfig.packageOf(id)) }
                .getOrNull()
        }
        if (QuickLaunchFormat.isQuickLaunch(id)) {
            val payload = quickLaunchPayload(id)
            val entryId = QuickLaunchFormat.shortcutEntryId(id)
            val customUri = entryId?.let { eid ->
                ConfigManager.getStringSet(PrefKeys.QUICK_FUNCTIONS_ICON_URIS, emptySet())
                    .firstOrNull { it.startsWith("$eid=") }
                    ?.substringAfter('=')
            }
            if (QuickLaunchFormat.isUrl(payload)) {
                return loadIconUri(context, customUri) ?: moduleDrawable(context, URL_ICON_RES)
            }
            return loadIconUri(context, customUri) ?: loadActivityDrawable(context, payload)
        }
        return loadIconUri(context, customIconUri(id))
            ?: loadInjectedDrawable(context, id)
            ?: loadSystemDrawable(context, id)
    }

    private fun sendQsBridgeClick(context: android.content.Context, component: String?, spec: String?) {
        if (component == null && spec == null) return
        Log.i(TAG, "dispatch QS click component=$component spec=$spec")
        context.sendBroadcast(
            Intent(SidebarQsBridgeHook.ACTION_CLICK)
                .setPackage("com.android.systemui")
                .putExtra(SidebarQsBridgeHook.EXTRA_COMPONENT, component)
                .putExtra(SidebarQsBridgeHook.EXTRA_SPEC, spec),
        )
    }

    /**
     * 目录 id → SystemUI 真实 spec。
     *
     * 清单来自 [SystemTileSpecs]，与 Compose 端同源。此处**不再手工维护** ——
     * 之前手写的表里有 3 条是 AOSP 名字、在 MIUI 上无效（点了没反应）：
     *   `location` → 应为 `gps`
     *   `dnd`      → 应为 `quietmode`
     *   `mute`     → 应为 `mute`（原写 `sound`）
     * 无效 spec 不会崩，`MiuiQSFactory` 只打一行
     * `Log.w("MiuiQSFactory", "No stock tile spec: xxx")` 并返回 null。
     */
    private val catalogIdToSpec: Map<String, String> =
        SystemTileSpecs.ALL.associate { it.id to it.spec }

    // SystemUI 回传的是 tile spec（bt/cell），与目录 id（bluetooth/mobile_data）
    // 不同名，状态广播需要反查回目录 id 才能命中 tileViews/tileState。
    // specToCatalogId 只覆盖内置表；动态 spec（本机独有）的 id 就是 spec 本身，
    // 这种同一性由 SystemTileCatalogStore 保证，这里无需额外映射。
    private val specToCatalogId: Map<String, String> =
        catalogIdToSpec.entries.associate { (catalog, spec) -> spec to catalog }

    /** 目录 id → spec。内置表命中不了时，交给 [SystemTileCatalogStore] 查动态条目。 */
    private fun systemTileSpec(id: String): String? =
        catalogIdToSpec[id] ?: SystemTileCatalogStore.specOf(id)

    private fun thirdPartyLabel(componentId: String): String {
        tileLabelCache[componentId]?.let { return it }
        val pkg = componentId.substringBeforeLast('/')
        val component = ComponentName.unflattenFromString(componentId)
        val label = appContext()?.let { ctx ->
            component?.let { cn ->
                runCatching {
                    val pm = ctx.packageManager
                    pm.getServiceInfo(cn, 0).loadLabel(pm).toString()
                }.getOrNull()
            }
        } ?: pkg
        tileLabelCache[componentId] = label
        return label
    }

    /** 按 a~h 顺序写入 QuickInfo 的 8 个 String 字段：id, icon, name, title, action, uri, pkg, cls。 */
    private fun writeQuickInfo(qi: Any, id: String, target: ShortcutTarget): Boolean {
        val fields = quickInfoStringFields
        if (fields.size < 8) return false
        return runCatching {
            fields[0].set(qi, ID_PREFIX + id)   // id
            // 空 URI 让宿主取消旧任务，禁止异步图标覆盖模块的绑定结果。
            fields[1].set(qi, "") // icon URI
            fields[2].set(qi, target.label)       // name
            fields[3].set(qi, target.label)       // title（展示名）
            fields[4].set(qi, "android.intent.action.MAIN") // action
            fields[5].set(qi, "")               // uri
            fields[6].set(qi, target.packageName) // packageName
            fields[7].set(qi, target.className)   // className
            quickInfoTypeField?.set(qi, enumByName(quickInfoTypeClass, "NATIVE"))
        }.isSuccess
    }

    // ── 标题头渲染补丁 ────────────────────────────────────────────────────────

    private fun isInjectedTitle(title: Any?): Boolean =
        title != null && titleClassMatches(title) &&
            (injectedTitles.contains(title) || readTitleTextRes(title) == TITLE_SENTINEL ||
                readTitleTextRes(title) == SHORTCUTS_TITLE_ID || readTitleTextRes(title) == QUICK_ACTIONS_TITLE_ID)

    private fun titleClassMatches(title: Any): Boolean =
        title.javaClass == titleCtor?.declaringClass

    private fun readTitleTextRes(title: Any): Int =
        runCatching { titleIntField?.getInt(title) }.getOrNull() ?: -2

    private fun readTitleResolvedText(title: Any): String =
        runCatching { titleStringField?.get(title) as? String }.getOrNull().orEmpty()

    private fun applyTitleText(holder: Any?, text: String) {
        val field = holderTextViewField ?: return
        val view = runCatching { field.get(holder) as? TextView }.getOrNull() ?: return
        view.text = text
        val dark = (view.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        view.setTextColor(if (dark) Color.WHITE else Color.BLACK)
        view.alpha = 0.8f
    }

    private fun applyNativeTitleStyle(holder: Any?) {
        val field = holderTextViewField ?: return
        val view = runCatching { field.get(holder) as? TextView }.getOrNull() ?: return
        val dark = (view.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        view.setTextColor(if (dark) Color.WHITE else Color.BLACK)
        view.alpha = if (dark) 0.8f else 1f
    }

    // ── 工具 ──────────────────────────────────────────────────────────────────

    private fun isUiProcess(packageName: String, processName: String): Boolean {
        if (processName.isEmpty()) return true
        return processName == packageName || processName == "$packageName:ui"
    }

    private fun schedulePrepareRetry(
        module: XposedModule,
        param: PackageLoadedParam,
    ) {
        if (prepareRetryScheduled) return
        // Missing platform/compiler classes are permanent for this Android
        // process, not a late-loading SecurityCenter class. Do not keep
        // posting retries and flooding logcat in that case.
        if (lastPrepareFailure?.startsWith("NoClassDefFoundError") == true ||
            lastPrepareFailure?.startsWith("LinkageError") == true) {
            preparePermanentlyFailed = true
            logError(module, "prepare stopped: ${lastPrepareFailure ?: "linkage failure"}")
            return
        }
        if (prepareRetryCount >= 12) {
            logError(module, "prepare failed after retries; dynamic classes unavailable: ${lastPrepareFailure ?: "unknown"}")
            return
        }
        prepareRetryScheduled = true
        prepareRetryCount++
        Handler(Looper.getMainLooper()).postDelayed({
            prepareRetryScheduled = false
            onInit(module, param)
        }, 500L)
    }


    private fun enumByName(type: Class<*>?, name: String): Any? {
        if (type == null || !type.isEnum) return null
        return type.enumConstants?.firstOrNull { (it as Enum<*>).name == name }
    }

    /**
     * R8/JADX 名称都不稳定。不要把 dex 中的每个名字都 Class.forName：系统 APK
     * 里存在仅在 Java 编译器环境才有的引用（例如 javax.lang.model），强行加载会
     * 直接触发 NoClassDefFoundError。DexKit 先读取 dex 元数据，只把可能属于
     * All Apps 模型、适配器、ViewHolder 或 StateFlow 的候选类交给 ClassLoader。
     */
    private fun discoverClasses(loader: ClassLoader): List<Class<*>> {
        discoveredClasses?.let { return it }

        fun query(bridge: DexKitBridge): List<String> {
            // Restrict DexKit's metadata query to the small set of packages
            // used by All Apps and its obfuscated holders. An empty query
            // materializes unrelated classes which may reference javac-only
            // TypeMirror/TypeElement before our safety filter can run.
            val modelData = bridge.findClass {
                searchPackages("com.miui.dock.allapps")
            }
            val matched = modelData.asSequence()
                .map { it.name }
                .toMutableSet()
            // Holder/adapter packages are R8-obfuscated and vary by build.
            // Find their declaring classes from parameter types instead of
            // embedding names such as o7/u7/kp in the module.
            modelData.asSequence()
                .filter { it.name.contains('$') }
                .forEach { model ->
                    runCatching {
                        bridge.findMethod { matcher { paramTypes(model.name) } }
                            .forEach { method -> matched += method.className }
                    }
                }
            listOf("java.util.List", "android.view.View").forEach { parameterType ->
                runCatching {
                    bridge.findMethod { matcher { paramTypes(parameterType) } }
                        .forEach { method -> matched += method.className }
                }
            }
            // Nested Model classes are the useful metadata hit; load their
            // enclosing root as well so declaredClasses/constructors can be inspected.
            matched.toList().forEach { name ->
                var separator = name.lastIndexOf('$')
                while (separator > 0) {
                    matched += name.substring(0, separator)
                    separator = name.lastIndexOf('$', separator - 1)
                }
            }
            return matched.toList()
        }

        // DexKit 2.2.0 exports native code; load it once per process. If the host
        // loader cannot be parsed, use the installed APK as a safe fallback.
        runCatching { System.loadLibrary("dexkit") }
            .getOrElse { throw IllegalStateException("DexKit native library unavailable", it) }

        val names = runCatching {
            DexKitBridge.create(loader, false).use(::query)
        }.getOrElse {
            val source = appContext()?.applicationInfo?.sourceDir
                ?: throw IllegalStateException("DexKit could not access host APK", it)
            DexKitBridge.create(source).use(::query)
        }
        val result = names.mapNotNull { name ->
            runCatching {
                Class.forName(name, false, loader).also { type ->
                    // Some host classes mention javac-only types such as
                    // javax.lang.model.element.TypeElement. Loading the Class
                    // object can succeed, while resolving reflection metadata
                    // still throws NoClassDefFoundError; exclude those classes
                    // before the signature matchers inspect them.
                    type.declaredMethods
                    type.declaredConstructors
                    type.declaredFields
                    type.declaredClasses
                }
            }.getOrNull()
        }
        discoveredClasses = result
        return result
    }

    private fun appContext(): android.content.Context? =
        runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as android.content.Context
        }.getOrNull()
}
