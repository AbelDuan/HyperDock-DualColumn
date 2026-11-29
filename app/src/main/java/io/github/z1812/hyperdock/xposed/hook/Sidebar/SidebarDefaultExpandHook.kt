package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.z1812.hyperdock.xposed.hook.BaseHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.HashSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.luckypray.dexkit.DexKitBridge

/**
 * 安全中心侧边栏（全局 Dock）默认展开全部应用。
 *
 * 原生行为：侧边栏滑出后，底部“全部应用”图标需要再点一次才会展开全部应用面板，
 * 并且该面板有独立入场动画，看起来和侧边栏不是一体的。
 *
 * 本 Hook 在侧边栏每次布局创建完成后，直接用原生展开流程把全部应用面板以
 * “终态”加入 TurboLayout，跳过它自身的入场动画。这样面板会作为侧边栏容器的
 * 子 View 一起参与侧边栏自身的位移/缩放/透明度动画 —— 展开时已经展开全部，
 * 收起时也随整体一起收起。
 */
object SidebarDefaultExpandHook : BaseHook() {
    private const val TAG = "HyperDock[SidebarExpand]"

    /** 功能开关配置键，必须在 Compose 端与 ConfigManager 的 core 组中同时登记。 */
    const val PREF_ENABLED = PrefKeys.SIDEBAR_EXPAND_ALL_APPS

    private fun autoExpandEnabled(): Boolean =
        ConfigManager.getBoolean(PREF_ENABLED, true) &&
            !SidebarColumnsHook.boxPanelVisible()

    /** 仅在“静默加入全部应用面板”期间为 true，用于跳过原生入场动画。 */
    private val silentAdd = AtomicBoolean(false)
    /** Native expansion itself calls the same release routine as close. */
    private val autoExpanding = AtomicBoolean(false)
    private val sidebarOpen = AtomicBoolean(false)
    private val silentHookInstalled = AtomicBoolean(false)
    private val retainedPanelFields = Collections.synchronizedMap(WeakHashMap<Class<*>, Field>())
    private val dockTypeAccessors = Collections.synchronizedMap(WeakHashMap<Class<*>, Pair<Field, Method>>())

    override fun getTag() = TAG

    override fun onInit(module: XposedModule, param: PackageLoadedParam) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        if (!isUiProcess(param.packageName, processName)) {
            log(module, "skip non-UI process: $processName")
            return
        }

        val classLoader = param.defaultClassLoader
        val openMethod = SidebarExpandDexDiscovery.findOpenMethod(classLoader)
        if (openMethod == null) {
            logWarn(module, "normal sidebar open method unavailable")
            return
        }
        openMethod.isAccessible = true
        log(module, "hooking normal sidebar ${openMethod.declaringClass.name}.${openMethod.name}")
        hookWrapperPreload(module, openMethod.parameterTypes[0])
        hookPanelReleaseWithDexKit(module, classLoader, openMethod.parameterTypes[0])
        hookDockTypeDiscovery(module, classLoader, openMethod.parameterTypes[0])
        // 本机滑出侧边栏不会调用 d.D，TurboLayout 也没有可 hook 的可见性回调；
        // 实际可靠的信号是「dock 完成一次布局」（见 SidebarColumnsHook.notifyDockShown），
        // 由那边回调 [onDockShown]。
        module.hook(openMethod).intercept { chain ->
            val opening = chain.args.getOrNull(1) as? Boolean ?: false
            log(module, "open callback opening=$opening args=${chain.args.joinToString(",") { it?.javaClass?.simpleName ?: "null" }} autoExpand=${autoExpandEnabled()}")
            sidebarOpen.set(opening)
            if (opening && ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)) {
                chain.args.firstOrNull()?.let { findRootView(it)?.visibility = View.VISIBLE }
            }
            val result = chain.proceed()
            // 每次打开都标记「提交后定位到最近应用」，由列表注入方在数据到位时滚一次。
            if (opening) SidebarShortcutController.notifySidebarOpened()
            if (opening && autoExpandEnabled()) {
                val wrapper = chain.args.firstOrNull() ?: return@intercept result
                val panel = findPanelLayout(wrapper)
                if (panel != null) {
                    preparePanelHooks(module, panel)
                    expandAllApps(module, panel)
                } else {
                    findRootView(wrapper)?.post {
                        findPanelLayout(wrapper)?.let {
                            preparePanelHooks(module, it)
                            expandAllApps(module, it)
                        }
                    }
                }
            }
            result
        }
    }

    private fun hookWrapperPreload(module: XposedModule, wrapperClass: Class<*>) {
        wrapperClass.declaredConstructors.forEach { constructor ->
            constructor.isAccessible = true
            module.hook(constructor).intercept { chain ->
                val result = chain.proceed()
                findRootView(chain.thisObject)?.post {
                    if (autoExpandEnabled()) {
                        findPanelLayout(chain.thisObject)?.let { preparePanelHooks(module, it) }
                    }
                }
                result
            }
        }
    }

    private fun findRootView(wrapper: Any): View? =
        wrapper.javaClass.declaredFields.asSequence().mapNotNull { field ->
            runCatching { field.isAccessible = true; field.get(wrapper) as? View }.getOrNull()
        }.firstOrNull()

    private fun preparePanelHooks(module: XposedModule, panelLayout: Any) {
        // Install the add hook once; the native panel instance itself is kept
        // by the release hook when caching is enabled.
        installSilentAddHook(module, panelLayout)
    }

    private fun installSilentAddHook(module: XposedModule, panelLayout: Any) {
        if (silentHookInstalled.get()) return
        val helper = panelLayout.javaClass.declaredFields.asSequence().map { it.type }.firstOrNull { type ->
            type.declaredMethods.any { method ->
                method.parameterCount == 3 &&
                    ViewGroup::class.java.isAssignableFrom(method.parameterTypes[0]) &&
                    View::class.java.isAssignableFrom(method.parameterTypes[1]) &&
                    ViewGroup.LayoutParams::class.java.isAssignableFrom(method.parameterTypes[2])
            }
        } ?: return
        if (silentHookInstalled.compareAndSet(false, true)) hookSilentAdd(module, helper)
    }

    /** 配置关闭时不再执行，避免影响原生交互。 */
    override fun onConfigChanged() {
        if (!autoExpandEnabled()) {
            silentAdd.set(false)
        }
    }

    private fun isUiProcess(packageName: String, processName: String): Boolean {
        if (processName.isEmpty()) return true
        return processName == packageName || processName == "$packageName:ui"
    }

    /**
     * 拦截全部应用面板的加入动作。静默模式下直接以终态加入，
     * 保留原生 `W()` 计算出的布局参数与层级。
     */
    private fun hookSilentAdd(module: XposedModule, helper: Class<*>) {
        val method = helper.declaredMethods.firstOrNull { candidate ->
            candidate.parameterCount == 3 &&
                ViewGroup::class.java.isAssignableFrom(candidate.parameterTypes[0]) &&
                View::class.java.isAssignableFrom(candidate.parameterTypes[1]) &&
                ViewGroup.LayoutParams::class.java.isAssignableFrom(candidate.parameterTypes[2])
        } ?: run {
            logWarn(module, "all apps add method unavailable")
            return
        }
        log(module, "hooking ${helper.name}.${method.name}")
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            if (!silentAdd.get()) return@intercept chain.proceed()
            val view = chain.args.getOrNull(1) as? View ?: return@intercept chain.proceed()
            // Keep the native add path: it binds the adapter, click listener,
            // ViewModel and TurboLayout state. Only normalize its visual state
            // after the real hierarchy operation has completed.
            val result = chain.proceed()
            applySilentVisual(view)
            result
        }
    }

    /** 原生加入完成后清除入场动画，保留真实面板状态。 */
    private fun applySilentVisual(view: View) {
        fun normalize() {
            runCatching {
                Class.forName("miuix.animation.Folme")
                    .getMethod("clean", View::class.java)
                    .invoke(null, view)
            }
            view.animate().cancel()
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            view.translationX = 0f
            view.translationY = 0f
            view.visibility = View.VISIBLE
        }
        normalize()
        // TurboLayout installs its Folme pre-draw animation after the native
        // add returns. Normalize once more on the next frame; the native View
        // and adapter remain untouched.
        view.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                view.viewTreeObserver.removeOnPreDrawListener(this)
                normalize()
                return true
            }
        })
    }

    /**
     * 触发原生“展开全部应用”流程，但跳过其入场动画。
     * 仅在普通 Dock（type == 4）且尚未展开时执行。
     */
    private fun expandAllApps(module: XposedModule, turbo: Any?) {
        if (!autoExpandEnabled()) {
            logWarn(module, "expand skipped: auto expand disabled")
            return
        }
        val target = turbo ?: return
        log(module, "expand start dock=${target.javaClass.simpleName}")
        val dockLayout = findDockLayout(target)
        if (dockLayout == null) {
            logWarn(module, "expand skipped: dock layout not found")
            return
        }
        if (!isNormalDock(target)) {
            logWarn(module, "expand skipped: dock type is not DockAssistantView")
            return
        }
        if (hasVisibleToolbox(target)) {
            logWarn(module, "expand skipped: toolbox visible")
            return
        }
        val staggered = autoExpandEnabled() &&
            ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false) &&
            ConfigManager.getBoolean(PrefKeys.SIDEBAR_STAGGERED_EXPAND, false)
        // Native expansion may dispatch an internal close-shaped callback. Keep
        // the lifecycle marked open until the real sidebar open method receives
        // `opening=false`, so cache cannot swallow that callback.
        sidebarOpen.set(true)

        // With panel caching enabled the native All Apps View survives the
        // sidebar close. Do not run the public no-arg candidate loop against an
        // existing panel: on affected builds that loop includes the collapse
        // action, so automatic expand immediately collapses the cached panel.
        if (ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)) {
            val panelField = findPanelField(target)
            val cachedPanel = runCatching {
                panelField?.isAccessible = true
                panelField?.get(target) as? View
            }.getOrNull()
            if (cachedPanel != null) {
                if (cachedPanel.parent != null) {
                    restorePanelVisibility(cachedPanel)
                } else {
                    // The cached object survived, but its native container may
                    // have detached it during the close transition. Re-enter
                    // only the real expansion method once so it is reattached;
                    // never iterate all public no-arg methods (that includes
                    // the collapse action on some releases).
                    val expand = findNativePanelExpandMethod(target.javaClass)
                    if (expand != null) {
                        val previousSilent = silentAdd.get()
                        autoExpanding.set(true)
                        silentAdd.set(!staggered)
                        runCatching {
                            expand.isAccessible = true
                            expand.invoke(target)
                        }.also {
                            autoExpanding.set(false)
                            silentAdd.set(previousSilent)
                        }
                    }
                    if (!staggered && autoExpandEnabled()) {
                        restorePanelVisibility(cachedPanel)
                    }
                }
                setDockExpanded(dockLayout)
                return
            }
        }

        val previous = silentAdd.get()
        silentAdd.set(!staggered)
        autoExpanding.set(true)
        try {
            invokeExpansionCandidates(module, target)
            setDockExpanded(dockLayout)
        } finally {
            autoExpanding.set(false)
            silentAdd.set(previous)
        }
    }

    /** 防抖：dock 一次滑出会连续触发多次 apply。 */
    private val lastAutoExpandAt = AtomicLong(0L)

    /**
     * dock 完成一次布局 = 侧边栏已经滑出来。
     *
     * 本机实测打开路径不经过 d.D（原先挂 open 回调的地方），TurboLayout 也没有可
     * hook 的可见性回调，所以改用这个信号：先通知注入侧准备定位到最近应用，
     * 再按需触发默认展开。面板已经展开时只定位、不重复展开。
     */
    internal fun onDockShown(module: XposedModule, turbo: Any) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoExpandAt.get() < 600L) return
        lastAutoExpandAt.set(now)
        SidebarShortcutController.notifySidebarOpened()
        log(module, "dockShown autoExpand=${autoExpandEnabled()} panelOpen=${SidebarColumnsHook.isAllAppsPanelOpen()}")
        if (!autoExpandEnabled() || SidebarColumnsHook.isAllAppsPanelOpen()) return
        val view = turbo as? View ?: return
        view.postDelayed({
            // 优先走原生点击：它会完整跑一遍宿主自己的展开流程（含面板创建与挂载）。
            // 直接反射调用展开方法在本机只创建了面板对象、没有挂到视图树上（详见
            // expand candidates 日志：before=null after=w 但界面无变化），因此作为后备。
            if (!clickAllAppsEntry(module, view)) {
                expandAllApps(module, view)
            }
        }, 200L)
    }

    /**
     * 找到侧边栏底部的「全部应用」入口并点击它。
     *
     * 这是宿主的原生展开路径，等价于用户手动点一下该图标；比反射调展开方法稳。
     * 图标文案随系统语言变化，这里按可访问性描述匹配常见写法。
     */
    private fun clickAllAppsEntry(module: XposedModule, root: View): Boolean {
        val labels = listOf("全部应用", "所有应用", "应用列表", "All apps", "All Apps", "App drawer")
        val queue = ArrayDeque<View>()
        queue.add(root)
        var depth = 0
        while (queue.isNotEmpty() && depth++ < 400) {
            val view = queue.removeFirst()
            val description = view.contentDescription?.toString().orEmpty()
            if (description.isNotBlank() && labels.any { description.contains(it, ignoreCase = true) }) {
                val clicked = runCatching { view.performClick() }.getOrDefault(false)
                if (clicked) {
                    log(module, "all-apps entry clicked via '${description}'")
                    return true
                }
                if (view.isClickable) {
                    view.callOnClick()
                    log(module, "all-apps entry callOnClick via '${description}'")
                    return true
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        logWarn(module, "all-apps entry not found; falling back to native expand")
        return false
    }

    private fun findPanelField(target: Any): Field? {
        // Share the exact field identified by the cache hook. AllApps exposes
        // the sidebar wrapper, not TurboLayout, through its no-arg accessor.
        var type: Class<*>? = target.javaClass
        while (type != null) {
            retainedPanelFields[type]?.let { return it }
            type = type.superclass
        }
        return null
    }

    private fun allFields(type: Class<*>): Sequence<Field> = sequence {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            current.declaredFields.forEach { yield(it) }
            current = current.superclass
        }
    }

    private fun restorePanelVisibility(panel: View) {
        panel.animate().cancel()
        panel.alpha = 1f
        panel.scaleX = 1f
        panel.scaleY = 1f
        panel.translationX = 0f
        panel.translationY = 0f
        panel.visibility = View.VISIBLE
    }

    private fun invokeExpansionCandidates(module: XposedModule, target: Any) {
        val method = findNativePanelExpandMethod(target.javaClass)
        val panelField = findPanelField(target)
        log(module, "expand candidates: method=${method?.name} panelField=${panelField?.name} " +
            "panelCache=${ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)}")
        if (method == null || panelField == null) return
        panelField.isAccessible = true
        val before = runCatching { panelField.get(target) }.getOrNull()
        val thrown = runCatching { method.isAccessible = true; method.invoke(target) }.exceptionOrNull()
        val after = runCatching { panelField.get(target) }.getOrNull()
        log(module, "expand result before=${before?.javaClass?.simpleName} after=${after?.javaClass?.simpleName} " +
            "err=${thrown?.javaClass?.simpleName}:${thrown?.message}")
    }

    /** 根据面板构造调用定位原生全部应用展开入口。 */
    private fun findNativePanelExpandMethod(clazz: Class<*>): Method? {
        return SidebarExpandMethodDiscovery.expansion(clazz)
    }

    private fun setDockExpanded(dockLayout: Any) {
        runCatching {
            dockLayout.javaClass.getMethod("setBottomIconSelected", Boolean::class.javaPrimitiveType)
                .invoke(dockLayout, true)
        }
    }

    /** 侧边栏类型是否为普通 Dock（dockType == 4），避免影响游戏/视频模式。 */
    private fun isNormalDock(turbo: Any): Boolean {
        val accessor = generateSequence(turbo.javaClass as Class<*>?) { it.superclass }
            .firstNotNullOfOrNull { dockTypeAccessors[it] } ?: return false
        return runCatching {
            val state = accessor.first.get(turbo) ?: return@runCatching false
            accessor.second.invoke(state) == "DockAssistantView"
        }.getOrDefault(false)
    }

    /** 通过宿主场景名称常量定位类型状态，打开动画及面板挂载之前就已有效。 */
    private fun hookDockTypeDiscovery(module: XposedModule, loader: ClassLoader, wrapperClass: Class<*>) {
        runCatching {
            val turbo = wrapperClass.declaredFields.map { it.type }.singleOrNull { type ->
                ViewGroup::class.java.isAssignableFrom(type) && type.declaredMethods.any { method ->
                    method.returnType == Void.TYPE && method.parameterCount == 6 &&
                        method.parameterTypes.all { it == Int::class.javaPrimitiveType }
                }
            } ?: error("TurboLayout contract unavailable")
            System.loadLibrary("dexkit")
            val label = DexKitBridge.create(loader, false).use { bridge ->
                bridge.findMethod {
                    matcher {
                        returnType("java.lang.String")
                        paramTypes()
                        usingStrings("DockAssistantView", "FloatAssistantView", "VtbAssistantView")
                    }
                }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                    .singleOrNull { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            } ?: error("dock type label method unavailable")
            val field = allFields(turbo).filter { it.type == label.declaringClass }.singleOrNull()
                ?: error("dock type state field unavailable")
            field.isAccessible = true
            label.isAccessible = true
            dockTypeAccessors[turbo] = field to label
            log(module, "dock type resolved by DexKit: ${field.type.name}.${label.name}")
        }.onFailure {
            logWarn(module, "dock type discovery failed; automatic expansion disabled: ${it.message}")
        }
    }

    /** wrapper 也用于游戏场景，不能仅凭持有 wrapper 就认定为普通侧边栏。 */
    private fun hasVisibleToolbox(turbo: Any): Boolean {
        val root = turbo as? View ?: return false
        return listOf("getGameTurboLayout", "getBoxView").any { getter ->
            val panel = runCatching { turbo.javaClass.getMethod(getter).invoke(turbo) as? View }
                .getOrNull() ?: return@any false
            var current: View? = panel
            while (current != null && current !== root) {
                if (current.visibility != View.VISIBLE || current.alpha <= 0.01f) return@any false
                current = current.parent as? View
            }
            // 打开流程可能还未 attach，因此检查实际挂载及祖先可见性，不依赖 isShown。
            current === root && root.visibility == View.VISIBLE && root.alpha > 0.01f
        }
    }

    private fun findDockLayout(target: Any): Any? {
        runCatching {
            target.javaClass.getMethod("getDockLayout").invoke(target)
        }.getOrNull()?.let { return it }
        return target.javaClass.methods.asSequence()
            .filter { it.parameterCount == 0 && View::class.java.isAssignableFrom(it.returnType) }
            .mapNotNull { method -> runCatching { method.invoke(target) }.getOrNull() }
            .firstOrNull { value ->
                value.javaClass.methods.any {
                    it.returnType == Void.TYPE && it.parameterCount == 1 &&
                        it.parameterTypes[0] == Boolean::class.javaPrimitiveType
                }
            }
    }

    private fun findPanelLayout(wrapper: Any?): Any? {
        val owner = wrapper ?: return null
        return owner.javaClass.declaredFields.asSequence().mapNotNull { field ->
            runCatching {
                field.isAccessible = true
                field.get(owner)
            }.getOrNull()
        }.firstOrNull { value ->
            value is ViewGroup && value.javaClass.declaredMethods.any { method ->
                method.returnType == Void.TYPE && method.parameterCount == 6 &&
                    method.parameterTypes.all { it == Int::class.javaPrimitiveType }
            }
        }
    }

    /** Find the panel-release method by its invoke graph, never by its R8 name. */
    private fun hookPanelReleaseWithDexKit(module: XposedModule, loader: ClassLoader, wrapperClass: Class<*>) {
        runCatching {
            val turboClass = wrapperClass.declaredFields.map { it.type }.firstOrNull { type ->
                ViewGroup::class.java.isAssignableFrom(type) && type.declaredMethods.any { method ->
                    method.returnType == Void.TYPE && method.parameterCount == 6 &&
                        method.parameterTypes.all { it == Int::class.javaPrimitiveType }
                }
            } ?: run {
                logWarn(module, "DexKit panel release: Turbo layout class unavailable")
                return
            }
            val panelField = allFields(turboClass).firstOrNull { field ->
                ViewGroup::class.java.isAssignableFrom(field.type) &&
                    field.type.declaredMethods.any { it.parameterCount == 0 && it.returnType == wrapperClass }
            } ?: run {
                logWarn(module, "DexKit panel release: AllApps field unavailable")
                return
            }
            panelField.isAccessible = true
            retainedPanelFields[turboClass] = panelField
            val releases = System.loadLibrary("dexkit").let {
                DexKitBridge.create(loader, false).use { bridge ->
                    bridge.getClassData(turboClass)?.findMethod {
                        matcher {
                            returnType("void")
                            paramTypes()
                            invokeMethods {
                                add {
                                    declaredClass(panelField.type.name)
                                    returnType("void")
                                    paramTypes()
                                }
                            }
                        }
                    }?.mapNotNull { data ->
                        runCatching { data.getMethodInstance(loader) }.getOrNull()
                    }?.filter { method ->
                        // The private Turbo cleanup routine is the only safe point to
                        // preserve the panel. Lifecycle callbacks also call panel methods
                        // during normal transitions and must remain untouched.
                        Modifier.isPrivate(method.modifiers) && !method.isSynthetic
                    } ?: emptyList()
                }
            }
            if (releases.isEmpty()) {
                logWarn(module, "DexKit panel release: cleanup method unavailable")
                return
            }
            panelField.isAccessible = true
            releases.forEach { release ->
                release.isAccessible = true
                module.hook(release).intercept { chain ->
                    val cacheEnabled = ConfigManager.getBoolean(PrefKeys.SIDEBAR_PANEL_CACHE, false)
                    if (!cacheEnabled || autoExpanding.get() || sidebarOpen.get()) {
                        return@intercept chain.proceed()
                    }
                    val panel = panelField.get(chain.thisObject)
                    if (panel == null) return@intercept chain.proceed()
                    // On the next open, TurboLayout.R() can run before the
                    // sidebar open dispatcher. At that point the cached panel
                    // is already detached (parent=null). Let native R() run so
                    // the panel can be rebuilt and attached; intercepting it
                    // here leaves the field pointing at an orphaned View and
                    // the following automatic expand has nothing to mount.
                    if (panel is View && panel.parent == null) {
                        // R() would clear the cached field. Keep the native
                        // object for d0()/W() to reuse on the next manual or
                        // automatic expand; never fake its attachment with
                        // addView, because TurboLayout also tracks f18876q.
                        return@intercept null
                    }
                    // Keep the native panel and its ViewModel/adapter alive.
                    // Running the release body removes the View from the hierarchy,
                    // and restoring only the field leaves a dead panel on next open.
                    return@intercept null
                }
            }
            log(module, "hooking ${releases.size} panel release methods by DexKit invoke graph")
        }.onFailure { logWarn(module, "DexKit panel release match failed: ${it.message}") }
    }

}
