package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.z1812.hyperdock.xposed.hook.BaseHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.Collections
import java.util.WeakHashMap

/**
 * 返回键（含全面屏手势返回）收起侧边栏。
 *
 * 为什么不能直接 hook 侧边栏里的 View：侧边栏面板是安全中心 `:ui` 进程向
 * WindowManager 添加的 `TYPE_SYSTEM_ALERT` 浮层，原生 LayoutParams 带
 * `FLAG_NOT_FOCUSABLE`。窗口拿不到输入焦点，`BACK` 就只会在下层的焦点窗口
 * （桌面/前台应用）里派发 —— 实测：侧边栏展开时按返回，侧边栏纹丝不动、
 * 前台应用被退到桌面。所以本 Hook 做两件事：
 *
 * 1. 展开期间临时清掉窗口的 `FLAG_NOT_FOCUSABLE`，让面板自己成为焦点窗口；
 *    收起时（窗口尺寸回到侧边条）立刻把 flag 加回去，避免 65px 宽的侧边条
 *    长期抢焦点。flag 只在本条 update 里改，不写回宿主常驻配置。
 * 2. hook 面板根 View 的按键分发，命中 `KEYCODE_BACK` 时调用
 *    [SidebarCloseHook.closeSidebar]（走系统自身的动画收起路径），并把事件吞掉。
 *
 * 判定窗口的方式：`type == TYPE_SYSTEM_ALERT` 且视图子树里有 `TurboLayout`
 * （侧边栏内容根，名字稳定）；展开瞬间树还没建好时，退化为「全屏的
 * SYSTEM_ALERT 浮层也算」，避免首次展开拿不到窗口。
 */
object SidebarBackHook : BaseHook() {
    private const val TAG = "HyperDock[SidebarBack]"

    const val PREF_ENABLED = PrefKeys.SIDEBAR_BACK_TO_CLOSE

    /** 侧边栏面板的窗口类型：`WindowManager.LayoutParams.TYPE_SYSTEM_ALERT`。 */
    private const val DOCK_WINDOW_TYPE = 2003

    /** 侧边栏内容的布局根，被布局 XML 引用，名字稳定。 */
    private const val TURBO_LAYOUT_CLASS = "com.miui.gamebooster.windowmanager.newbox.TurboLayout"

    private const val MAX_VIEW_DEPTH = 10
    /** 会把自己窗口按"沉浸式"处理、连带收起系统栏的标志位。 */
    private const val SYSTEM_BAR_HIDE_FLAGS =
        View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    private const val MAX_CHILDREN = 64

    /** 已确认属于侧边栏的窗口实例；按键只在这一棵视图树上拦截。 */
    @Volatile private var dockView: View? = null

    /** 侧边栏当前是否处于展开态（窗口被撑成全屏）。 */
    @Volatile private var expanded = false

    /** 窗口判定缓存：命中的窗口记 true，未命中的下次 update 再判（树可能还没建完）。 */
    private val dockWindows = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    override fun getTag() = TAG

    private fun backToCloseEnabled(): Boolean =
        ConfigManager.getBoolean(PREF_ENABLED, true)

    override fun onInit(module: XposedModule, param: PackageLoadedParam) {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        if (!isUiProcess(param.packageName, processName)) {
            log(module, "skip non-UI process: $processName")
            return
        }
        hookWindowLayout(module)
        hookKeyDispatch(module)
    }

    // ── 窗口属性：展开可聚焦，收起还原 ─────────────────────────────────────────

    private fun hookWindowLayout(module: XposedModule) {
        val impl = runCatching { Class.forName("android.view.WindowManagerImpl") }.getOrNull()
        if (impl == null) {
            logWarn(module, "WindowManagerImpl unavailable; back-to-close disabled")
            return
        }
        val add = runCatching {
            impl.getDeclaredMethod("addView", View::class.java, ViewGroup.LayoutParams::class.java)
        }.getOrNull()
        val update = runCatching {
            impl.getDeclaredMethod(
                "updateViewLayout",
                View::class.java,
                ViewGroup.LayoutParams::class.java,
            )
        }.getOrNull()
        if (add == null || update == null) {
            logWarn(module, "WindowManagerImpl addView/updateViewLayout unavailable")
            return
        }
        add.isAccessible = true
        update.isAccessible = true
        module.hook(add).intercept { chain ->
            onWindowLayout(module, chain.args)
            chain.proceed()
        }
        module.hook(update).intercept { chain ->
            onWindowLayout(module, chain.args)
            chain.proceed()
        }
        log(module, "window layout hooks installed")
    }

    /**
     * 只在「确认是侧边栏面板」的窗口上动 flags。
     *
     * params 是宿主本次传给 WindowManager 的实例，改完立刻随这次的 relayout 生效；
     * 宿主后续 update 时会带上它自己的常驻 flags，所以收起时必须把
     * `FLAG_NOT_FOCUSABLE` 加回去。
     */
    private fun onWindowLayout(module: XposedModule, args: List<Any?>) {
        val view = args.getOrNull(0) as? View ?: return
        val params = args.getOrNull(1) as? WindowManager.LayoutParams ?: return
        if (params.type != DOCK_WINDOW_TYPE) return

        val fullBleed = params.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            params.height == ViewGroup.LayoutParams.MATCH_PARENT
        if (!isDockWindow(view, fullBleed)) return

        dockView = view
        expanded = fullBleed

        if (!backToCloseEnabled()) return
        val focusable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        when {
            fullBleed && !focusable -> {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                // 可聚焦窗口会被 PhoneWindowManager 当成"前台应用窗口"参与系统栏判定：
                // 宿主原本带的全屏/沉浸标志此时才真正生效，状态栏会被收走。
                // 面板自己不需要那些标志（它在 NOT_FOCUSABLE 时本来就撑满全屏），
                // 这里把它们一起去掉，并主动声明系统栏可见。
                val hidden = params.systemUiVisibility and SYSTEM_BAR_HIDE_FLAGS
                if (hidden != 0) {
                    params.systemUiVisibility = params.systemUiVisibility and SYSTEM_BAR_HIDE_FLAGS.inv()
                    log(module, "sidebar expanded: cleared system-ui hide flags=0x${hidden.toString(16)}")
                }
                requestSystemBarsVisible(view)
                log(module, "sidebar expanded: focusable window for back key")
            }
            !fullBleed && focusable -> {
                // 收起态必须还原：可聚焦的侧边条会长期抢走输入焦点。
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                log(module, "sidebar collapsed: restores not-focusable")
            }
        }
    }

    /**
     * 面板拿到输入焦点后，状态栏有时会被系统按"前台全屏应用"收走。
     * 这里对面板自己的 WindowInsetsController 显式请求系统栏可见 ——
     * 只影响本窗口的 insets 请求，不动其他进程。
     */
    private fun requestSystemBarsVisible(view: View) {
        runCatching {
            view.post {
                val controller = view.windowInsetsController ?: return@post
                controller.show(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars(),
                )
            }
        }
    }

    /**
     * 判定窗口是不是侧边栏面板。
     *
     * 优先看子树里有没有 `TurboLayout`（侧边栏内容根）；展开那一瞬间宿主可能
     * 还没 inflate 完，此时用「全屏 SYSTEM_ALERT 浮层」这个退让条件兜一次 ——
     * 安全中心在 `:ui` 进程里没有第二个全屏 SYSTEM_ALERT 窗口。
     */
    private fun isDockWindow(view: View, fullBleed: Boolean): Boolean {
        dockWindows[view]?.let { return it }
        val byTree = containsTurboLayout(view, 0)
        if (byTree || fullBleed) {
            dockWindows[view] = true
            return true
        }
        return false
    }

    private fun containsTurboLayout(view: View, depth: Int): Boolean {
        if (depth > MAX_VIEW_DEPTH) return false
        if (view.javaClass.name == TURBO_LAYOUT_CLASS) return true
        val group = view as? ViewGroup ?: return false
        val count = group.childCount
        if (count <= 0) return false
        for (index in 0 until minOf(count, MAX_CHILDREN)) {
            val child = group.getChildAt(index) ?: continue
            if (containsTurboLayout(child, depth + 1)) return true
        }
        return false
    }

    // ── 按键：BACK 关闭侧边栏 ─────────────────────────────────────────────────

    private fun hookKeyDispatch(module: XposedModule) {
        val method = runCatching {
            ViewGroup::class.java.getDeclaredMethod("dispatchKeyEvent", KeyEvent::class.java)
        }.getOrNull()
        if (method == null) {
            logWarn(module, "ViewGroup.dispatchKeyEvent unavailable")
            return
        }
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            val event = chain.args.getOrNull(0) as? KeyEvent
            val target = dockView
            if (event == null || target == null ||
                chain.thisObject !== target ||
                event.keyCode != KeyEvent.KEYCODE_BACK ||
                !expanded ||
                !backToCloseEnabled()
            ) {
                return@intercept chain.proceed()
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val closed = SidebarCloseHook.closeSidebar()
                log(module, "back pressed: close sidebar=$closed")
                // 关闭失败就放行，别把返回键吞掉让用户以为卡住。
                if (!closed) return@intercept false
            }
            true
        }
        log(module, "key dispatch hook installed")
    }

    private fun isUiProcess(packageName: String, processName: String): Boolean {
        if (processName.isEmpty()) return true
        return processName == packageName || processName == "$packageName:ui"
    }
}
