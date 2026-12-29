package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.xposed.ConfigManager
import io.github.z1812.hyperdock.xposed.LogUtil as Log
import io.github.z1812.hyperdock.xposed.hook.BaseHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 侧边栏的「返回键收起」与「搜索框输入代理」。
 *
 * 侧边栏面板是安全中心 `:ui` 进程里的 `TYPE_SYSTEM_ALERT` 浮层，原生带
 * `FLAG_NOT_FOCUSABLE`：窗口拿不到输入焦点，`BACK` 只会派发给下层焦点窗口
 * （桌面/前台应用）—— 实测会把前台应用直接退掉，侧边栏纹丝不动。
 *
 * 但绝不能把面板窗口的 `FLAG_NOT_FOCUSABLE` 清掉：一旦它成为焦点应用窗口，
 * WMS/SystemUI 会把它按全屏应用处理，点搜索框时整条状态栏被收走（实测）。
 * 所以这里始终让面板保持 `NOT_FOCUSABLE`（宿主要清掉时压回去），改用两个
 * 互补的机制：
 *
 * 1. **返回键**：展开期间挂一个 1×1、不可触摸、可聚焦的辅助窗口接 `KEYCODE_BACK`，
 *    命中后调用 [SidebarCloseHook.closeSidebar]（系统自身的动画收起路径）。
 * 2. **搜索输入法**：同一个辅助窗口里放一个 1×1 的隐藏 `EditText`。用户点面板里的
 *    搜索框时，把焦点给这个隐藏输入框并 `showSoftInput`，键盘弹出的目标窗口是
 *    那个 1×1 辅助窗口（面板窗口全程不可聚焦，状态栏不受影响）；输入文字通过
 *    `TextWatcher` 与面板自己的搜索框双向同步，宿主照常按文本变化过滤列表。
 *
 * 侧边栏收起时移除辅助窗口、隐藏输入法，焦点交还前台应用。
 */
object SidebarBackHook : BaseHook() {
    private const val TAG = "HyperDock[SidebarBack]"

    const val PREF_ENABLED = PrefKeys.SIDEBAR_BACK_TO_CLOSE

    /** 侧边栏面板的窗口类型：`WindowManager.LayoutParams.TYPE_SYSTEM_ALERT`。 */
    private const val DOCK_WINDOW_TYPE = 2003

    /** 侧边栏内容的布局根，被布局 XML 引用，名字稳定。 */
    private const val TURBO_LAYOUT_CLASS = "com.miui.gamebooster.windowmanager.newbox.TurboLayout"

    /** 面板里搜索框的资源名（实测 `android.widget.EditText app:id/etSearch`）。 */
    private const val SEARCH_EDIT_ID_NAME = "etSearch"

    private const val MAX_VIEW_DEPTH = 12
    private const val MAX_CHILDREN = 64
    private const val IME_POLL_MS = 200L
    private const val IME_POLL_ZERO_LIMIT = 6

    /** 已确认属于侧边栏的窗口实例。 */
    @Volatile private var dockView: View? = null

    /** 侧边栏当前是否处于展开态（窗口被撑成全屏）。 */
    @Volatile private var expanded = false

    /** 接键 + 输入代理用的 1×1 辅助窗口；只在侧边栏展开期间存在。 */
    @Volatile private var keyWindow: KeyCatcherView? = null

    /**
     * 固定的全屏透明测量窗（不可触摸/不可聚焦），只用来读 IME insets 高度。
     *
     * 不能拿侧栏窗口自己的 insets 当高度：侧栏被整体上移后，它的窗口底边也
     * 跟着离开屏幕底部，与 IME 的重叠高度变小，探测到的高度会从 628 变成
     * 24；于是“复位 → 键盘又变 628 → 再上移”每 200ms 循环一次，表现为
     * 输入法/面板不停弹出收缩闪烁。测量窗不随侧栏移动，insets 才是真实
     * 键盘高度。
     */
    @Volatile private var imeMonitor: ImeMonitorView? = null

    /** 面板自己的搜索框（宿主视图），输入文字要同步回它。 */
    @Volatile private var dockEdit: EditText? = null
    private var watchedDockEdit: EditText? = null

    /** 侧边栏浮层根 View；输入法弹出时整体上移，避免盖住搜索界面。 */
    @Volatile private var dockWindowRoot: View? = null
    /**
     * 侧边栏窗口在未被输入法抬起时的 y（WindowManager.LayoutParams.y）。
     *
     * 抬升必须移动真正的窗口而不是给根 View 设 translationY：translationY 只改绘制
     * 变换，系统的输入窗口 frame / 触摸坐标仍停在原处，抬升多少像素，点击就整体
     * 偏下多少像素（点搜索结果会点到别的条目或直接落到侧栏容器背景，把侧栏关掉）。
     * 移动窗口后表面和输入区域一起走，触摸坐标不需要任何补偿。
     */
    @Volatile private var dockBaseY = 0
    /** 守卫：当前这次 updateViewLayout 是本模块自己发起的（不要重新记基准/反改）。 */
    private var selfWindowUpdate = false
    /** 输入法上报的可见高度（px），0 表示未弹出。 */
    @Volatile private var imeHeight = 0
    /** 当前施加在浮层根上的上移量（px）。 */
    @Volatile private var appliedImeShift = 0

    /** IME 显示期间轮询一次高度；键盘收起后 insets 不一定再回调，必须主动发现并复位。 */
    private val imeHandler = Handler(Looper.getMainLooper())
    private var imePolling = false
    private var imePollModule: XposedModule? = null
    private var imeZeroTicks = 0
    private val imePollRunnable = object : Runnable {
        override fun run() {
            if (!imePolling) return
            val module = imePollModule ?: return
            if (!expanded) {
                imePolling = false
                return
            }
            val height = probeImeHeight(module, verbose = false)
            if (height > 0) {
                imeZeroTicks = 0
                if (height != imeHeight) {
                    log(module, "ime poll height=$height")
                    imeHeight = height
                }
                applyImeShift(module, height)
                imeHandler.postDelayed(this, IME_POLL_MS)
            } else if (imeHeight > 0) {
                log(module, "ime poll hidden")
                imeHeight = 0
                applyImeShift(module, 0)
                imePolling = false
            } else {
                // 刚点搜索框时键盘可能还没出现；给 IME 一点启动时间再放弃。
                imeZeroTicks++
                if (imeZeroTicks >= IME_POLL_ZERO_LIMIT) {
                    if (appliedImeShift > 0) {
                        log(module, "ime poll no keyboard, clear pre-lift")
                        applyImeShift(module, 0)
                    }
                    imePolling = false
                } else {
                    imeHandler.postDelayed(this, IME_POLL_MS)
                }
            }
        }
    }

    /** 两侧文本互相回写期间置位，避免递归。 */
    private val syncing = AtomicBoolean(false)

    /** 宿主试图让面板窗口可聚焦时打过日志（避免每次 update 刷屏）。 */
    @Volatile private var lastPanelFocusable = false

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
        hookSearchFieldTouch(module)
    }

    /**
     * 面板窗口万一拿到焦点（宿主让面板可聚焦），`BACK` 会直接派发到它的根
     * View，这里按实例过滤再拦一次；正常路径下它始终保持 NOT_FOCUSABLE。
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

    /**
     * 用户点面板里的搜索框时启动输入代理。
     *
     * 用 `TextView.onTouchEvent`（EditText 自身不覆写这个方法）按实例过滤；只在
     * 抬手那一刻 post 一次，宿主自己的触摸处理照常执行。
     */
    private fun hookSearchFieldTouch(module: XposedModule) {
        val method = runCatching {
            TextView::class.java.getDeclaredMethod("onTouchEvent", MotionEvent::class.java)
        }.getOrNull()
        if (method == null) {
            logWarn(module, "TextView.onTouchEvent unavailable")
            return
        }
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            val view = chain.thisObject as? EditText
            if (view != null && expanded && backToCloseEnabled() &&
                (view === dockEdit || (isSearchEdit(view) && isInsideDock(view)))
            ) {
                val event = chain.args.getOrNull(0) as? MotionEvent
                if (event != null && event.actionMasked == MotionEvent.ACTION_UP) {
                    // 宿主切到搜索态时会重建搜索框；点新实例时重新绑定，避免
                    // dockEdit 仍指向旧实例，点搜索框不触发输入法代理。
                    if (view !== dockEdit) resolveSearchField(module, view)
                    view.post { beginImeProxy(module) }
                }
            }
            chain.proceed()
        }
        log(module, "search field touch hook installed")
    }

    private fun isSearchEdit(view: EditText): Boolean =
        view.id != View.NO_ID && runCatching {
            view.resources.getResourceEntryName(view.id)
        }.getOrNull() == SEARCH_EDIT_ID_NAME

    private fun isInsideDock(view: View): Boolean {
        val root = dockView ?: return false
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < MAX_VIEW_DEPTH * 2) {
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

    // ── 窗口监听：跟随侧边栏展开/收起增减辅助窗口 ─────────────────────────────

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
        // 我们自己的辅助窗口也是 SYSTEM_ALERT，别把自己当成侧边栏（尤其全屏
        // 透明的 IME 测量窗，尺寸和侧栏一样是全屏，仅靠尺寸识别会误判）。
        if (view is KeyCatcherView || view is ImeMonitorView) return

        val fullBleed = params.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            params.height == ViewGroup.LayoutParams.MATCH_PARENT
        if (!isDockWindow(view, fullBleed)) return
        // 本模块自己 updateViewLayout 触发的回调：不再重复登记/调度探测。
        if (selfWindowUpdate) return

        if (dockWindowRoot !== view) {
            resetImeShift()
            dockWindowRoot = view
            dockBaseY = params.y
            log(module, "dock window root=${view.javaClass.name} baseY=$dockBaseY")
        } else if (!selfWindowUpdate) {
            if (appliedImeShift == 0) {
                // 宿主自己在窗口未被抬起时调整了 y，以它为准，避免之后复位到旧基准。
                if (params.y != dockBaseY) dockBaseY = params.y
            } else {
                // 抬起期间宿主重新提交布局：保持我们算好的 y，否则触摸又和画面对不上。
                val targetY = dockBaseY - appliedImeShift
                if (params.y != targetY) params.y = targetY
            }
        }
        dockView = view
        expanded = fullBleed
        if (!fullBleed) {
            resetImeShift()
            dockWindowRoot = null
            removeKeyWindow(module)
            return
        }
        if (!backToCloseEnabled()) {
            removeKeyWindow(module)
            return
        }
        // 宿主点搜索框时会试图把面板窗口置为可聚焦（走它原生的输入法流程），
        // 但面板一旦可聚焦，状态栏就会被系统收走。压回 NOT_FOCUSABLE，输入
        // 改由 1×1 辅助窗口里的隐藏 EditText 代理（beginImeProxy）。
        val windowFocusable =
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        if (lastPanelFocusable != windowFocusable) {
            lastPanelFocusable = windowFocusable
            if (windowFocusable) {
                log(module, "panel tried to become focusable: keeping NOT_FOCUSABLE")
            }
        }
        if (windowFocusable) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        ensureKeyWindow(module, view)
        // 解析面板里的搜索框（找到一次后不再遍历；重建窗口时会清空重找）。
        if (dockEdit == null) resolveSearchField(module, view)
        // 侧栏打开时输入法已经弹着（例如前台 App 正在打字），补一次上移。
        if (imeHeight > 0) {
            view.post { applyImeShift(module, imeHeight) }
            view.postDelayed({ applyImeShift(module, imeHeight) }, 300L)
        }
        // 侧栏重新展开时输入法可能已经弹着（新辅助窗口尚未成为 IME 目标），
        // 主动探测几次当前 IME 高度。
        scheduleImeCheck(module, view, 120L)
        scheduleImeCheck(module, view, 420L)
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

    // ── 搜索框定位与文本同步 ───────────────────────────────────────────────────

    private fun resolveSearchField(module: XposedModule, root: View): EditText? {
        val edit = findSearchField(root) ?: return dockEdit
        if (dockEdit === edit) return edit
        // 宿主换了搜索框实例：把旧的监听摘掉，重新挂到新实例上。
        detachDockWatcher()
        dockEdit = edit
        attachDockWatcher(edit)
        log(module, "search field resolved: ${edit.id != View.NO_ID}")
        return edit
    }

    private fun findSearchField(root: View): EditText? {
        val found = ArrayList<EditText>(2)
        fun walk(view: View, depth: Int) {
            if (depth > MAX_VIEW_DEPTH) return
            if (found.size >= 8) return
            if (view is EditText) found.add(view)
            val group = view as? ViewGroup ?: return
            val count = group.childCount
            for (index in 0 until minOf(count, MAX_CHILDREN)) {
                val child = group.getChildAt(index) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        if (found.isEmpty()) return null
        return found.firstOrNull { view ->
            view.id != View.NO_ID &&
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() ==
                SEARCH_EDIT_ID_NAME
        } ?: found.first()
    }

    private fun detachDockWatcher() {
        watchedDockEdit?.let { edit ->
            runCatching { edit.removeTextChangedListener(dockWatcher) }
        }
        watchedDockEdit = null
    }

    private fun attachDockWatcher(edit: EditText) {
        runCatching { edit.addTextChangedListener(dockWatcher) }
        watchedDockEdit = edit
    }

    /** 面板搜索框的文本变化（含宿主清空按钮）→ 同步到代理输入框。 */
    private val dockWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            val view = keyWindow ?: return
            if (syncing.get()) return
            val text = s?.toString().orEmpty()
            if (view.edit.text.toString() == text) return
            syncing.set(true)
            try {
                view.edit.setText(text)
                view.edit.setSelection(view.edit.text.length)
            } finally {
                syncing.set(false)
            }
        }
    }

    /** 代理输入框的文本变化 → 写回面板搜索框，宿主照常按文本过滤列表。 */
    private val proxyWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            val target = dockEdit ?: return
            if (syncing.get()) return
            val text = s?.toString().orEmpty()
            if (target.text.toString() == text) return
            syncing.set(true)
            try {
                target.setText(text)
                target.setSelection(target.text.length)
            } finally {
                syncing.set(false)
            }
        }
    }

    /**
     * 开始一次搜索输入：把焦点放到 1×1 辅助窗口里的隐藏 EditText 上并弹出输入法。
     * 面板窗口本身保持 NOT_FOCUSABLE，状态栏不受影响。
     */
    private fun beginImeProxy(module: XposedModule) {
        val view = keyWindow ?: return
        val target = dockEdit ?: resolveSearchField(module, dockView ?: return) ?: return
        // 把面板搜索框现有的文本带过来（可能是上一次搜索留下的）。
        val current = target.text?.toString().orEmpty()
        if (view.edit.text.toString() != current) {
            syncing.set(true)
            try {
                view.edit.setText(current)
                view.edit.setSelection(view.edit.text.length)
            } finally {
                syncing.set(false)
            }
        }
        view.edit.requestFocus()
        // 键盘可能稍后才上报 insets；先按屏幕安全区把面板抬到键盘上方，
        // 避免低锚点呼出的侧栏在键盘弹出瞬间整块被盖住。
        ensureSearchPanelVisible(module)
        val imm = view.context.getSystemService(InputMethodManager::class.java)
        if (imm == null) {
            logWarn(module, "InputMethodManager unavailable")
            return
        }
        val shown = runCatching {
            imm.showSoftInput(view.edit, InputMethodManager.SHOW_IMPLICIT)
        }.getOrDefault(false)
        log(module, "search input proxy: showSoftInput=$shown")
        scheduleImeCheck(module, view, 150L)
        scheduleImeCheck(module, view, 450L)
    }

    private fun hideProxyIme(module: XposedModule) {
        val view = keyWindow ?: return
        runCatching {
            val imm = view.context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }.onFailure { logWarn(module, "hide ime failed: ${it.message}") }
    }

    // ── 辅助窗口 ──────────────────────────────────────────────────────────────

    private fun ensureKeyWindow(module: XposedModule, dockRoot: View) {
        if (!backToCloseEnabled()) return
        if (keyWindow != null) return
        val context = dockRoot.context?.applicationContext ?: return
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        ensureImeMonitor(module, context, wm)
        val view = KeyCatcherView(context, module)
        view.edit.addTextChangedListener(proxyWatcher)
        view.edit.setOnEditorActionListener { _, actionId, _ ->
            dockEdit?.let { target -> runCatching { target.onEditorAction(actionId) } }
            false
        }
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
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
        runCatching { wm.addView(view, params) }
            .onSuccess {
                keyWindow = view
                dockEdit = null
                // IME 高度改由固定的全屏测量窗提供；1×1 窗口的 insets 只能看到
                // 它与键盘 1px 的重叠，不能当真实高度用。
                view.onImeHeight = null
                log(module, "back-key window added")
                dockRoot.post { resolveSearchField(module, dockRoot) }
                view.requestApplyInsets()
                view.post {
                    view.rootWindowInsets?.let { view.dispatchApplyWindowInsets(it) }
                }
            }
            .onFailure { logWarn(module, "add back-key window failed: ${it.message}") }
    }

    private fun removeKeyWindow(module: XposedModule) {
        resetImeShift()
        imeHeight = 0
        val view = keyWindow
        if (view != null) {
            hideProxyIme(module)
            keyWindow = null
            lastPanelFocusable = false
            runCatching {
                view.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
            }.onSuccess {
                log(module, "back-key window removed")
            }.onFailure { logWarn(module, "remove back-key window failed: ${it.message}") }
        }
        removeImeMonitor(module)
    }

    /** 固定的全屏透明测量窗：只读 IME insets，不接触摸/焦点。 */
    private fun ensureImeMonitor(module: XposedModule, context: Context, wm: WindowManager) {
        if (imeMonitor != null) return
        val view = ImeMonitorView(context)
        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "HyperDockImeMonitor"
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
        runCatching { wm.addView(view, params) }
            .onSuccess {
                imeMonitor = view
                view.onImeHeight = { height -> onImeHeightChanged(module, height) }
                view.requestApplyInsets()
                view.post {
                    view.rootWindowInsets?.let { view.dispatchApplyWindowInsets(it) }
                }
            }
            .onFailure { logWarn(module, "add ime monitor failed: ${it.message}") }
    }

    private fun removeImeMonitor(module: XposedModule) {
        val view = imeMonitor ?: return
        imeMonitor = null
        view.onImeHeight = null
        runCatching {
            view.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }.onFailure { logWarn(module, "remove ime monitor failed: ${it.message}") }
    }

    /** 输入法可见性/高度变化：把整个侧栏抬到 IME 上方或恢复原位。 */
    private fun onImeHeightChanged(module: XposedModule, height: Int) {
        imeHeight = height
        log(module, "ime insets height=$height")
        if (height > 0) startImePolling(module) else stopImePolling()
        val root = dockWindowRoot ?: return
        root.post { applyImeShift(module, height) }
        // 面板刚展开时可能还没量到边界，稍后再补一次。
        root.postDelayed({ applyImeShift(module, height) }, 250L)
    }

    private fun scheduleImeCheck(module: XposedModule, anchor: View, delayMs: Long) {
        anchor.postDelayed({ checkImeNow(module) }, delayMs)
    }

    /** 开始搜索时若 IME 高度尚未上报，先把面板顶到状态栏下方的安全位置。 */
    private fun ensureSearchPanelVisible(module: XposedModule) {
        val root = dockWindowRoot ?: return
        startImePolling(module)
        if (imeHeight > 0) {
            applyImeShift(module, imeHeight)
            return
        }
        val bounds = SidebarColumnsHook.allAppsPanelBoundsInWindow() ?: return
        val panelTop = dockBaseY + bounds.top
        val panelBottom = dockBaseY + bounds.bottom
        val screenHeight = root.resources?.displayMetrics?.heightPixels ?: return
        if (panelBottom <= (screenHeight * 0.75f).toInt()) {
            applyWindowShift(module, 0)
            return
        }
        val density = root.resources.displayMetrics.density
        val topInset = runCatching {
            root.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
        }.getOrDefault(0)
        val targetTop = topInset + (12f * density).roundToInt()
        val shift = (panelTop - targetTop).coerceAtLeast(0)
        if (shift > 0) {
            applyWindowShift(module, shift)
            log(module, "search lift=$shift panel=$panelTop..$panelBottom screenH=$screenHeight")
        }
    }

    /**
     * 主动探测 IME 高度。
     *
     * 侧栏重新展开时键盘可能已经弹着，但新加的辅助窗口还没拿到 IME 目标，
     * 此时收不到 ime insets；依次尝试辅助窗口 / 侧栏窗口的 insets 和可见区域。
     */
    private fun checkImeNow(module: XposedModule) {
        if (!expanded) return
        val height = probeImeHeight(module, verbose = true)
        // 搜索时已做预抬升、IME 还没上报高度：不要把预抬升误当成键盘已收起；
        // 真正一直没等到键盘的情况由轮询计时后复位。
        if (height <= 0 && imeHeight <= 0 && appliedImeShift > 0) return
        imeHeight = height
        if (height > 0) startImePolling(module)
        applyImeShift(module, height)
    }

    private fun startImePolling(module: XposedModule) {
        imePollModule = module
        if (imePolling) return
        imePolling = true
        imeZeroTicks = 0
        imeHandler.removeCallbacks(imePollRunnable)
        imeHandler.postDelayed(imePollRunnable, IME_POLL_MS)
    }

    private fun stopImePolling() {
        imePolling = false
        imeHandler.removeCallbacks(imePollRunnable)
    }

    private fun probeImeHeight(module: XposedModule, verbose: Boolean): Int {
        var height = 0
        var source = "none"
        var frameIme = 0
        var keyVis = false
        val monitor = imeMonitor
        val monitorInsets = monitor?.rootWindowInsets
        if (monitor != null && monitorInsets != null) {
            // 固定全屏测量窗：不随侧栏移动，insets 就是真实键盘高度。
            keyVis = monitorInsets.isVisible(WindowInsets.Type.ime())
            if (keyVis) {
                height = monitorInsets.getInsets(WindowInsets.Type.ime()).bottom
                source = "monitor"
            }
        } else {
            // 测量窗尚未就绪时的过渡兜底，只用于窗口刚创建的那几毫秒。
            val keyInsets = keyWindow?.rootWindowInsets
            keyVis = keyInsets?.isVisible(WindowInsets.Type.ime()) ?: false
            if (keyVis) {
                height = keyInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
                source = "key"
            }
            if (height <= 0) {
                val rootInsets = dockWindowRoot?.rootWindowInsets
                if (rootInsets != null && rootInsets.isVisible(WindowInsets.Type.ime())) {
                    height = rootInsets.getInsets(WindowInsets.Type.ime()).bottom
                    source = "dock"
                }
            }
        }
        if (verbose) {
            log(
                module,
                "ime probe source=$source height=$height frameIme=$frameIme keyVis=$keyVis",
            )
        }
        return height
    }

    private fun applyImeShift(module: XposedModule, height: Int) {
        val root = dockWindowRoot ?: return
        if (!expanded) {
            resetImeShift()
            return
        }
        val previous = appliedImeShift
        if (height <= 0) {
            applyWindowShift(module, 0)
            log(module, "ime shift probe height=$height prev=$previous")
            if (previous != 0) log(module, "ime shift cleared")
            return
        }
        val bounds = SidebarColumnsHook.allAppsPanelBoundsInWindow()
        if (bounds == null) {
            log(module, "ime shift probe height=$height bounds=null prev=$previous")
            return
        }
        val panelTop = dockBaseY + bounds.top
        val panelBottom = dockBaseY + bounds.bottom
        val screenHeight = root.resources?.displayMetrics?.heightPixels ?: return
        val imeTop = screenHeight - height
        val need = panelBottom - imeTop
        if (need <= 0) {
            applyWindowShift(module, 0)
            log(module, "ime shift probe height=$height bounds=$panelTop..$panelBottom need=$need")
            if (previous != 0) log(module, "ime shift cleared")
            return
        }
        val topInset = runCatching {
            root.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
        }.getOrDefault(0)
        val maxShift = (panelTop - topInset).coerceAtLeast(0)
        val shift = minOf(need, maxShift)
        applyWindowShift(module, shift)
        if (shift != previous) {
            log(
                module,
                "ime shift=$shift imeH=$height panel=$panelTop..$panelBottom screenH=$screenHeight",
            )
        }
    }

    /**
     * 通过 WindowManager.LayoutParams.y 平移整个侧边栏窗口。
     *
     * 不能用 View.translationY：那只改绘制，输入窗口 frame 不动，触摸命中会和画面
     * 错开（键盘把面板抬高多少，点击就偏下多少）。改 LayoutParams 后窗口的触摸区域
     * 和 IME insets 一起移动，横竖屏/折叠屏下坐标都由系统按实际窗口 frame 分发。
     */
    private fun applyWindowShift(module: XposedModule, shift: Int) {
        val root = dockWindowRoot ?: return
        val lp = root.layoutParams as? WindowManager.LayoutParams
        if (lp == null) {
            logWarn(module, "window shift skipped: layoutParams=${root.layoutParams?.javaClass?.name}")
            return
        }
        val targetY = dockBaseY - shift
        if (lp.y != targetY) {
            val wm = root.context?.getSystemService(WindowManager::class.java)
            if (wm == null) {
                logWarn(module, "window shift skipped: WindowManager unavailable")
                return
            }
            lp.y = targetY
            selfWindowUpdate = true
            try {
                runCatching { wm.updateViewLayout(root, lp) }
                    .onFailure { logWarn(module, "window shift failed: ${it.message}") }
            } finally {
                selfWindowUpdate = false
            }
        }
        appliedImeShift = shift
    }

    private fun resetImeShift() {
        stopImePolling()
        val root = dockWindowRoot
        if (root != null && appliedImeShift != 0) {
            val lp = root.layoutParams as? WindowManager.LayoutParams
            if (lp != null && lp.y != dockBaseY) {
                val wm = root.context?.getSystemService(WindowManager::class.java)
                lp.y = dockBaseY
                selfWindowUpdate = true
                try {
                    runCatching { wm?.updateViewLayout(root, lp) }
                } finally {
                    selfWindowUpdate = false
                }
            }
        }
        appliedImeShift = 0
    }

    /** 全屏、不可触摸/不可聚焦的透明窗：只为读取稳定不变的 IME insets。 */
    private class ImeMonitorView(context: Context) : FrameLayout(context) {
        var onImeHeight: ((Int) -> Unit)? = null
        private var lastImeHeight = -1

        init {
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            val visible = insets.isVisible(WindowInsets.Type.ime())
            val height = if (visible) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            if (height != lastImeHeight) {
                lastImeHeight = height
                onImeHeight?.invoke(height)
            }
            return super.onApplyWindowInsets(insets)
        }
    }

    /**
     * 1×1 的辅助窗口：可聚焦（接 BACK 与输入法）、不可触摸（不挡任何点击）。
     * 里面嵌一个同尺寸的隐藏 EditText，专门当输入法的连接目标。
     */
    private class KeyCatcherView(context: Context, private val module: XposedModule) : FrameLayout(context) {
        var onImeHeight: ((Int) -> Unit)? = null
        private var lastImeHeight = -1

        val edit: EditText = EditText(context).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setTextColor(Color.TRANSPARENT)
            setHint("")
            isFocusable = true
            isFocusableInTouchMode = true
        }

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(edit, LayoutParams(1, 1))
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            val visible = insets.isVisible(WindowInsets.Type.ime())
            val height = if (visible) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            if (height != lastImeHeight) {
                lastImeHeight = height
                onImeHeight?.invoke(height)
            }
            return super.onApplyWindowInsets(insets)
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
