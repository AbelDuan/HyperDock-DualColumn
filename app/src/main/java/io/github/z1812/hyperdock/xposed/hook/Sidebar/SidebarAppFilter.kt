package io.github.z1812.hyperdock.xposed.hook.Sidebar

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.z1812.hyperdock.PrefKeys
import io.github.z1812.hyperdock.quicklaunch.QuickLaunchFormat
import io.github.z1812.hyperdock.xposed.ConfigManager

/**
 * 应用名单（黑名单 / 白名单）在侧边栏各处的统一判定。
 *
 * 名单页给出的语义只有一句「哪些应用不要显示」，但侧边栏里应用会从四条路进来：
 *
 * 1. 「全部应用」面板的原生列表（[SidebarShortcutController.filterCustomApps]）；
 * 2. 侧边栏本体（dock）那一串图标（[SidebarDockSlotHook] 提交拦截里过滤）；
 * 3. 注入的快捷方式 / 快速启动条目（条目 id 指向某个应用）；
 * 4. 「速记旁边那一格」（`app:<包名>`）。
 *
 * 以前只有第 1 条路做了过滤，另外三条会各自漏出黑名单里的应用；最近应用置顶
 * 那段还会把黑名单应用当成「豁免包名」重新塞回列表。这里把判定收成一份，
 * 四条路共用，避免再出现「某个地方就是不生效」。
 *
 * 白名单（`whitelist`）语义保持不变：它只决定「全部应用面板里显示哪些」，
 * 不会去删侧边栏本体里用户自己放上去的图标 —— 那是两件事。
 */
internal object SidebarAppFilter {

    private const val MODE_WHITELIST = "whitelist"

    fun enabled(): Boolean = ConfigManager.getBoolean(PrefKeys.ALL_APPS_CUSTOM_ENABLED, false)

    fun whitelist(): Boolean =
        ConfigManager.getString(PrefKeys.ALL_APPS_CUSTOM_MODE, "blacklist") == MODE_WHITELIST

    /** 名单里勾选的应用（黑名单模式下就是「要隐藏」的那批）。 */
    fun selected(): Set<String> =
        ConfigManager.getStringSet(PrefKeys.ALL_APPS_CUSTOM_PACKAGES, emptySet())

    /**
     * 按应用显示名屏蔽的名称集合（只在黑名单模式生效）。
     *
     * 一些应用每次更新都会换包名（马甲包/随机包名），但显示名不变；包名黑名单对
     * 它们永远要重配一次。这里按用户在设置页看到的显示名保存，匹配时用同一个
     * 名称来源（launcher activity 的 label，退回 application label）。
     */
    fun blockedNames(): Set<String> =
        ConfigManager.getStringSet(PrefKeys.ALL_APPS_CUSTOM_NAMES, emptySet())
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .toSet()

    /** 黑名单规则（包名或名称）是否非空。 */
    fun hasBlacklistRules(): Boolean = selected().isNotEmpty() || blockedNames().isNotEmpty()

    /** 应用显示名缓存：同一进程内按包名复用，避免过滤整张列表时反复查 PackageManager。 */
    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 应用在侧栏/列表里显示的名字。
     *
     * 与设置页 [loadLaunchableApps] 用同一条路径：先取 launcher activity 的 label，
     * 没有 launcher activity 时退回 application label。这样页面上勾选「抖音」时
     * 保存的名字就是侧栏里那个「抖音」。
     */
    fun labelOf(packageName: String): String? {
        if (packageName.isEmpty()) return null
        labelCache[packageName]?.let { return it }
        val context = appContext() ?: return null
        val pm = context.packageManager
        val label = runCatching {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
            val launchLabel = pm.queryIntentActivities(intent, 0)
                .firstNotNullOfOrNull { it.activityInfo?.loadLabel(pm)?.toString()?.trim() }
            if (!launchLabel.isNullOrEmpty()) {
                launchLabel
            } else {
                val info = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(info).toString().trim()
            }
        }.getOrNull()
        if (label.isNullOrEmpty()) return null
        labelCache[packageName] = label
        return label
    }

    /** 显示名是否命中「按应用名屏蔽」。 */
    fun nameBlacklisted(packageName: String, names: Set<String> = blockedNames()): Boolean {
        if (names.isEmpty()) return false
        val label = labelOf(packageName) ?: return false
        return label in names
    }

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    /**
     * 是否被明确加入黑名单（包名命中，或显示名命中「按应用名屏蔽」）。
     *
     * 黑名单优先于其它所有规则：最近应用置顶、速记旁那一格、注入的快捷方式
     * 都不再豁免 —— 用户点名不要的应用，侧边栏任何位置都不该出现。
     */
    fun blacklisted(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (!enabled() || whitelist()) return false
        if (packageName in selected()) return true
        return nameBlacklisted(packageName)
    }

    /**
     * 条目 id 指向的包名。
     *
     * 支持三种形态：`app:<包名>`（速记旁那一格）、快速启动 id
     * （`activity:<payload>|<entryId>`，payload 是组件名或 `url:...`）、
     * 内置/第三方快捷方式 id（`包名/类名`）。URL 条目没有应用归属，返回 null。
     */
    fun packageOfId(id: String?): String? {
        if (id.isNullOrBlank()) return null
        if (SidebarQuickSlotConfig.isApp(id)) {
            return SidebarQuickSlotConfig.packageOf(id).takeIf { it.isNotEmpty() }
        }
        if (QuickLaunchFormat.isQuickLaunch(id)) {
            val payload = QuickLaunchFormat.shortcutPayload(id) ?: return null
            if (QuickLaunchFormat.isUrl(payload)) return null
            return componentPackage(payload)
        }
        return if ('/' in id) id.substringBeforeLast('/').takeIf { it.isNotEmpty() } else null
    }

    private fun componentPackage(component: String): String? =
        runCatching { ComponentName.unflattenFromString(component.replace("\\", "")) }
            .getOrNull()
            ?.packageName

    /**
     * 从宿主（混淆过的）模型上反射读出包名。
     *
     * 宿主没有稳定的字段名可依赖，因此只能「把模型上的 String 值都取出来」再判断：
     * 命中 [known]（当前名单）的优先，其次取第一个形如包名的值。两种都取不到才返回
     * null（标题、分割线、速记这类本来就没有包名）。
     *
     * 白名单模式也依赖这条：未勾选的应用必须能读出包名才会被剔除，只按
     * [known] 成员判断会把它们当成「没有包名」全部留下来。
     */
    fun packageOf(item: Any?, known: Set<String> = emptySet()): String? {
        if (item == null) return null
        val hierarchy = generateSequence(item.javaClass as Class<*>?) { it.superclass }.toList()
        // 快捷功能/标题模型没有包名，先按结构排除，避免把 action / uri 当成包名。
        if (hierarchy.any { it.name.contains("Shortcut") || it.name.contains("Title") } ||
            hierarchy.flatMap { it.declaredMethods.asSequence() }
                .any { it.name == "getQuickInfo" && it.parameterCount == 0 }
        ) return null
        var fallback: String? = null
        fun inspect(value: Any?): String? {
            when (value) {
                is String -> {
                    if (value in known) return value
                    if (fallback == null && looksLikePackage(value)) fallback = value
                    // 组件名形态（`com.foo/.Bar`）也拆出包名：宿主有的模型直接存组件。
                    if ('/' in value) {
                        val pkg = value.substringBefore('/')
                        if (pkg in known) return pkg
                        if (fallback == null && looksLikePackage(pkg)) fallback = pkg
                    }
                }
                is ComponentName -> {
                    if (value.packageName in known) return value.packageName
                    if (fallback == null) fallback = value.packageName
                }
            }
            return null
        }
        hierarchy.forEach { type ->
            for (method in type.declaredMethods) {
                if (method.parameterCount != 0) continue
                val returnType = method.returnType
                if (returnType != String::class.java && returnType != ComponentName::class.java) continue
                val hit = runCatching {
                    method.isAccessible = true
                    inspect(method.invoke(item))
                }.getOrNull()
                if (hit != null) return hit
            }
            for (field in type.declaredFields) {
                val fieldType = field.type
                if (fieldType != String::class.java && fieldType != ComponentName::class.java) continue
                val hit = runCatching {
                    field.isAccessible = true
                    inspect(field.get(item))
                }.getOrNull()
                if (hit != null) return hit
            }
        }
        return fallback
    }

    /** 形如 `com.foo.bar` 的字符串：有点号、至少两段、每段都非空。 */
    private fun looksLikePackage(value: String): Boolean {
        if (value.length < 6 || '.' !in value) return false
        if (value.contains('/') || value.contains(':') || value.contains(' ')) return false
        return value.split('.').let { parts -> parts.size >= 2 && parts.all { it.isNotEmpty() } }
    }
}
