package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.z1812.hyperdock.xposed.LogUtil as Log
import io.github.z1812.hyperdock.xposed.hook.BaseHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.Collections
import java.util.WeakHashMap

/**
 * 返回键（含全面屏手势返回）收起侧边栏。
 *
 * 侧边栏面板是安全中心 `:ui` 进程里的 `TYPE_SYSTEM_ALERT` 浮层，原生带
 * `FLAG_NOT_FOCUSABLE`：窗口拿不到输入焦点，`BACK` 只会派发给下层焦点窗口
 * （桌面/前台应用）—— 实测会把前台应用直接退掉，侧边栏纹丝不动。
 *
 * **不能**直接给侧边栏窗口清掉 `FLAG_NOT_FOCUSABLE` 来收键：它一旦成为焦点
 * 应用窗口，WMS/SystemUI 会把它按全屏应用处理，状态栏被压到它下面（实测
 * 展开期间状态栏整条看不见），这会顺带改掉用户已经习惯的显示效果。
 *
 * 所以这里用一个 **1×1、不可触摸、可聚焦** 的辅助窗口接键：
 * - 侧边栏展开时把它加进来，窗口管理器自动把输入焦点给它（它不挡触摸）；
 * - 它的 `dispatchKeyEvent` 命中 `KEYCODE_BACK` 时调用
 *   [SidebarCloseHook.closeSidebar]（系统自身的动画收起路径），并吞掉事件；
 * - 侧边栏收起时立刻移除，焦点交还前台应用。
 *
 * 侧边栏窗口本身全程保持原样（flags、z 序、insets 都不动），状态栏不受影响。
 */
object SidebarBackHook : BaseHook() {
    private const val TAG = "HyperDock[SidebarBack]"

    const val PREF_ENABLED = PrefKeys.SIDEBAR_BACK_TO_CLOSE

    /** 侧边栏面板的窗口类型：`WindowManager.LayoutParams.TYPE_SYSTEM_ALERT`。 */
    private const val DOCK_WINDOW_TYPE = 2003

    /** 侧边栏内容的布局根，被布局 XML 引用，名字稳定。 */
    private const val TURBO_LAYOUT_CLASS = "com.miui.gamebooster.windowmanager.newbox.TurboLayout"

    private const val MAX_VIEW_DEPTH = 10
    private const val MAX_CHILDREN = 64

    /** 已确认属于侧边栏的窗口实例。 */
    @Volatile private var dockView: View? = null

    /** 侧边栏当前是否处于展开态（窗口被撑成全屏）。 */
    @Volatile private var expanded = false

    /** 接键用的 1×1 辅助窗口；只在侧边栏展开期间存在。 */
    @Volatile private var keyWindow: View? = null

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
        hookDockKeyDispatch(module)
    }

    /**
     * 面板窗口自己拿到焦点时（宿主让面板可聚焦），`BACK` 会直接派发到它的根
     * View。这里按实例过滤，只在根 View 上拦 `KEYCODE_BACK`，其余按键照原样走。
     */
    private fun hookDockKeyDispatch(module: XposedModule) {
        val method = runCatching {
            ViewGroup::class.java.getDeclaredMethod("dispatchKeyEvent", KeyEvent::class.java)
        }.getOrNull()
        if (method == null) {
            logWarn(module, "ViewGroup.dispatchKeyEvent unavailable")
            return
        }
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            val target = dockView
            if (target != null && chain.thisObject === target && expanded && backToCloseEnabled()) {
                val event = chain.args.getOrNull(0) as? KeyEvent
                if (event != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) {
                        val closed = SidebarCloseHook.closeSidebar()
                        log(module, "panel back pressed: close sidebar=$closed")
                        if (!closed) return@intercept false
                    }
                    return@intercept true
                }
            }
            chain.proceed()
        }
        log(module, "panel key dispatch hook installed")
    }

    // ── 窗口监听：跟随侧边栏展开/收起增减接键窗口 ─────────────────────────────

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

    private fun onWindowLayout(module: XposedModule, args: List<Any?>) {
        val view = args.getOrNull(0) as? View ?: return
        val params = args.getOrNull(1) as? WindowManager.LayoutParams ?: return
        if (params.type != DOCK_WINDOW_TYPE) return
        // 我们自己的接键窗口也是 SYSTEM_ALERT，别把自己当成侧边栏。
        if (view === keyWindow) return

        val fullBleed = params.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            params.height == ViewGroup.LayoutParams.MATCH_PARENT
        if (!isDockWindow(view, fullBleed)) return

        dockView = view
        expanded = fullBleed
        if (!fullBleed) {
            removeKeyWindow(module)
            return
        }
        // 宿主自己让面板窗口可聚焦时（点搜索框输入，宿主走它原生的输入法流程），
        // 必须把焦点让回去：否则 1×1 接键窗一直占着焦点，输入法会连到它而不是
        // 侧边栏里的输入框，搜索框点了不弹键盘。此时返回键由面板根 View 直接
        // 拦截（见 hookDockKeyDispatch）。
        val windowFocusable =
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        if (backToCloseEnabled() && !windowFocusable) {
            ensureKeyWindow(module, view)
        } else {
            removeKeyWindow(module)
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

    // ── 接键窗口 ──────────────────────────────────────────────────────────────

    private fun ensureKeyWindow(module: XposedModule, dockRoot: View) {
        if (!backToCloseEnabled()) return
        if (keyWindow != null) return
        val context = dockRoot.context?.applicationContext ?: return
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        val view = KeyCatcherView(context, module)
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "HyperDockBackKey"
        }
        runCatching { wm.addView(view, params) }
            .onSuccess {
                keyWindow = view
                log(module, "back-key window added")
            }
            .onFailure { logWarn(module, "add back-key window failed: ${it.message}") }
    }

    private fun removeKeyWindow(module: XposedModule) {
        val view = keyWindow ?: return
        keyWindow = null
        runCatching {
            view.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }.onSuccess {
            log(module, "back-key window removed")
        }.onFailure { logWarn(module, "remove back-key window failed: ${it.message}") }
    }

    /**
     * 1×1 的接键窗口：可聚焦（这样 `BACK` 会派发到这里），不可触摸（不挡任何点击，
     * 也不参与视觉）。除了 `BACK` 以外的按键原样交给基类。
     */
    private class KeyCatcherView(context: Context, private val module: XposedModule) : View(context) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    val closed = SidebarCloseHook.closeSidebar()
                    Log.log(module, Log.DEBUG, TAG, "back pressed: close sidebar=$closed")
                    if (!closed) return false
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private fun isUiProcess(packageName: String, processName: String): Boolean {
        if (processName.isEmpty()) return true
        return processName == packageName || processName == "$packageName:ui"
    }
}
