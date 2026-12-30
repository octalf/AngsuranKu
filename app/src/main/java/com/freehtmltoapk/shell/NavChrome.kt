package com.freehtmltoapk.shell

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native app chrome configured from config.json "nav": a toolbar, bottom tabs and a slide-in
 * drawer. Items are {label, icon (emoji/text), url}; url may be a page path, an absolute URL,
 * or "action:share|reload|home|back|exit|rate|settings".
 */
class NavChrome(private val activity: MainActivity, private val nav: JSONObject) {

    private val toolbarCfg = nav.optJSONObject("toolbar") ?: JSONObject()
    private val drawerCfg = nav.optJSONObject("drawer") ?: JSONObject()
    private val tabs: JSONArray = nav.optJSONArray("tabs") ?: JSONArray()

    val hasToolbar get() = toolbarCfg.optBoolean("enabled", false)
    val hasTabs get() = tabs.length() >= 2
    val hasDrawer get() = drawerCfg.optBoolean("enabled", false) && (drawerCfg.optJSONArray("items")?.length() ?: 0) > 0

    private var titleView: TextView? = null
    private var backButton: TextView? = null
    private val tabViews = ArrayList<Pair<String, LinearLayout>>()
    private var drawer: FrameLayout? = null
    private var drawerPanel: View? = null
    private var tabsRow: View? = null
    private val drawerLabels = ArrayList<TextView>()

    /**
     * Light tab bar / side menu colours (the default white) turn into a dark surface when the phone is in
     * dark mode, the same rule as the system bars, so a white bar no longer sits under a dark page.
     * Dark or brand colours the owner picked are kept.
     */
    private fun themed(c: Int): Int {
        if (!activity.isNight() || !isLight(c)) return c
        val base = activity.config.backgroundColorDark ?: Color.rgb(0x12, 0x12, 0x12)
        // A slightly raised surface so the bar stays visible over a black page.
        return Color.rgb(Color.red(base) + (255 - Color.red(base)) * 8 / 100, Color.green(base) + (255 - Color.green(base)) * 8 / 100, Color.blue(base) + (255 - Color.blue(base)) * 8 / 100)
    }
    private fun tabInactive(bg: Int) = color(nav.optString("tabsColor"), if (isLight(bg)) Color.parseColor("#6B7280") else Color.parseColor("#9CA3AF"))

    /** Re-applies the light/dark colours of the tab bar and the side menu (phone switched theme while open). */
    fun applyTheme() {
        tabsRow?.let { row ->
            val bg = themed(color(nav.optString("tabsBackground"), Color.WHITE))
            row.setBackgroundColor(bg)
            val inactive = tabInactive(bg)
            tabViews.forEach { (_, cell) -> cell.tag = inactive }
            activity.currentUrl.let { onPageChanged(it, null, activity.webView.canGoBack()) }
        }
        drawerPanel?.let { p ->
            val panelBg = themed(color(drawerCfg.optString("background"), Color.WHITE))
            p.setBackgroundColor(panelBg)
            val fg = if (isLight(panelBg)) Color.parseColor("#111827") else Color.WHITE
            drawerLabels.forEach { it.setTextColor(fg) }
        }
    }

    private val accent = color(nav.optString("accent"), Color.parseColor("#3B82F6"))

    fun buildToolbar(): View? {
        if (!hasToolbar) return null
        val bg = color(toolbarCfg.optString("color"), accent)
        val fg = color(toolbarCfg.optString("textColor"), if (isLight(bg)) Color.parseColor("#111827") else Color.WHITE)
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
            elevation = dp(3).toFloat()
            setPadding(dp(4), 0, dp(4), 0)
        }
        if (hasDrawer) bar.addView(iconButton("☰", fg) { openDrawer() })
        if (toolbarCfg.optBoolean("back", true)) {
            backButton = iconButton("←", fg) { activity.goBackOrNothing() }.also { bar.addView(it); it.visibility = View.GONE }
        }
        titleView = TextView(activity).apply {
            text = toolbarCfg.optString("title").ifBlank { activity.appLabel() }
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(8), 0)
        }
        bar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (toolbarCfg.optBoolean("home", false)) bar.addView(iconButton("⌂", fg) { activity.loadHome() })
        if (toolbarCfg.optBoolean("refresh", true)) bar.addView(iconButton("⟳", fg) { activity.reloadPage() })
        if (toolbarCfg.optBoolean("share", false)) bar.addView(iconButton("⤴", fg) { runAction("action:share") })
        bar.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        return bar
    }

    fun buildTabs(): View? {
        if (!hasTabs) return null
        val bg = themed(color(nav.optString("tabsBackground"), Color.WHITE))
        val inactive = tabInactive(bg)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(bg)
            elevation = dp(8).toFloat()
        }
        for (i in 0 until minOf(tabs.length(), 5)) {
            val t = tabs.optJSONObject(i) ?: continue
            val url = t.optString("url")
            val cell = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = ripple(Color.TRANSPARENT)
                isClickable = true
                setOnClickListener { activity.haptic(); navigate(url) }
            }
            val icon = TextView(activity).apply {
                text = glyph(t.optString("icon"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                setTextColor(inactive)
            }
            val label = TextView(activity).apply {
                text = t.optString("label")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(inactive)
            }
            cell.addView(icon); cell.addView(label)
            cell.tag = inactive
            row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            tabViews += url to cell
        }
        row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60))
        tabsRow = row
        return row
    }

    /** Adds the (hidden) drawer overlay to the window. */
    fun attachDrawer(host: ViewGroup) {
        if (!hasDrawer) return
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(Color.argb(110, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeDrawer() }
        }
        val panelBg = themed(color(drawerCfg.optString("background"), Color.WHITE))
        val fg = if (isLight(panelBg)) Color.parseColor("#111827") else Color.WHITE
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(panelBg)
            elevation = dp(16).toFloat()
            isClickable = true
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(drawerCfg.optString("headerColor"), accent))
            setPadding(dp(20), dp(48), dp(20), dp(20))
        }
        val headerFg = if (isLight(color(drawerCfg.optString("headerColor"), accent))) Color.parseColor("#111827") else Color.WHITE
        header.addView(TextView(activity).apply {
            text = drawerCfg.optString("title").ifBlank { activity.appLabel() }
            setTextColor(headerFg); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); typeface = Typeface.DEFAULT_BOLD
        })
        drawerCfg.optString("subtitle").takeIf { it.isNotBlank() }?.let { sub ->
            header.addView(TextView(activity).apply { text = sub; setTextColor(headerFg); alpha = 0.85f; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) })
        }
        panel.addView(header)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        val items = drawerCfg.optJSONArray("items") ?: JSONArray()
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(14))
                background = ripple(Color.TRANSPARENT)
                isClickable = true
                setOnClickListener { _ -> closeDrawer(); navigate(it.optString("url")) }
            }
            row.addView(TextView(activity).apply { text = glyph(it.optString("icon")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); minWidth = dp(36) })
            row.addView(TextView(activity).apply { text = it.optString("label"); setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) }.also { drawerLabels += it })
            list.addView(row)
        }
        panel.addView(ScrollView(activity).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(minOf(dp(300), (activity.resources.displayMetrics.widthPixels * 0.82).toInt()), -1, Gravity.START))
        host.addView(overlay, ViewGroup.LayoutParams(-1, -1))
        drawer = overlay
        drawerPanel = panel
    }

    fun isDrawerOpen() = drawer?.visibility == View.VISIBLE

    fun openDrawer() {
        val d = drawer ?: return
        val p = drawerPanel ?: return
        d.visibility = View.VISIBLE
        d.alpha = 0f
        d.animate().alpha(1f).setDuration(180).start()
        p.translationX = -p.width.toFloat().coerceAtLeast(dp(300).toFloat())
        p.animate().translationX(0f).setDuration(220).start()
    }

    fun closeDrawer() {
        val d = drawer ?: return
        val p = drawerPanel ?: return
        p.animate().translationX(-p.width.toFloat()).setDuration(200).start()
        d.animate().alpha(0f).setDuration(200).withEndAction { d.visibility = View.GONE }.start()
    }

    fun setTitle(t: String) { titleView?.text = t }

    /** Called on every page load to sync back arrow, title and the selected tab. */
    fun onPageChanged(url: String?, title: String?, canGoBack: Boolean) {
        backButton?.visibility = if (canGoBack) View.VISIBLE else View.GONE
        // A title typed in the builder is fixed ("empty = page title"); otherwise follow the page.
        val follow = toolbarCfg.optBoolean("pageTitle", toolbarCfg.optString("title").isBlank())
        if (follow && !title.isNullOrBlank() && !title.startsWith("http")) titleView?.text = title
        val current = url ?: return
        var selected = -1
        tabViews.forEachIndexed { i, (u, _) -> if (u.isNotBlank() && matches(current, u)) selected = i }
        tabViews.forEachIndexed { i, (_, cell) ->
            val c = if (i == selected) accent else cell.tag as Int
            for (k in 0 until cell.childCount) (cell.getChildAt(k) as TextView).setTextColor(c)
            (cell.getChildAt(0) as TextView).scaleX = if (i == selected) 1.12f else 1f
            (cell.getChildAt(0) as TextView).scaleY = if (i == selected) 1.12f else 1f
        }
    }

    private fun matches(current: String, target: String): Boolean {
        val resolved = activity.resolveNavUrl(target) ?: return false
        return current.substringBefore('#').trimEnd('/') == resolved.substringBefore('#').trimEnd('/')
    }

    private fun navigate(url: String) {
        if (url.startsWith("action:")) { runAction(url); return }
        activity.resolveNavUrl(url)?.let { activity.webView.loadUrl(it) }
    }

    private fun runAction(a: String) = when (a.removePrefix("action:")) {
        "share" -> activity.sharePage()
        "reload" -> activity.reloadPage()
        "home" -> activity.loadHome()
        "back" -> activity.goBackOrNothing()
        "exit" -> activity.finishAndRemoveTask()
        "rate" -> activity.openExternal("market://details?id=" + activity.packageName)
        "restore" -> activity.restorePurchases()
        "settings" -> activity.safeStart(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + activity.packageName)))
        else -> Unit
    }

    /**
     * Menu icons are emoji or short text. Icon *names* (as typed by users or used by other tools,
     * e.g. "home", "settings", "fa-star") become the matching emoji; other words show their initial.
     */
    private fun glyph(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return "•"
        if (v.any { it.code > 127 }) return v // already an emoji / symbol
        val key = v.lowercase().removePrefix("fa-").removePrefix("mdi-").removePrefix("ic_").replace('-', '_')
        ICONS[key]?.let { return it }
        return if (v.length <= 2) v else v.first().uppercase()
    }

    private fun iconButton(glyph: String, fg: Int, onClick: () -> Unit) = TextView(activity).apply {
        text = glyph
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        gravity = Gravity.CENTER
        background = ripple(Color.TRANSPARENT, circle = true)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    private fun ripple(base: Int, circle: Boolean = false): RippleDrawable {
        val mask = GradientDrawable().apply { if (circle) shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(40, 128, 128, 128)), GradientDrawable().apply { setColor(base) }, mask)
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
    private fun color(s: String, def: Int) = ShellConfig.parseColor(s, def)
    private fun isLight(c: Int) = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) > 160

    companion object {
        private val ICONS = mapOf(
            "home" to "🏠", "house" to "🏠", "star" to "⭐", "favorite" to "❤️", "heart" to "❤️", "settings" to "⚙️", "cog" to "⚙️", "gear" to "⚙️",
            "search" to "🔍", "user" to "👤", "person" to "👤", "account" to "👤", "profile" to "👤", "info" to "ℹ️", "help" to "❓",
            "mail" to "✉️", "email" to "✉️", "envelope" to "✉️", "phone" to "📞", "call" to "📞", "chat" to "💬", "message" to "💬", "comment" to "💬",
            "cart" to "🛒", "shopping_cart" to "🛒", "shop" to "🛍️", "store" to "🏪", "bag" to "🛍️", "share" to "📤", "bell" to "🔔", "notifications" to "🔔",
            "calendar" to "📅", "event" to "📅", "map" to "🗺️", "location" to "📍", "place" to "📍", "camera" to "📷", "photo" to "🖼️", "image" to "🖼️",
            "video" to "🎬", "music" to "🎵", "play" to "▶️", "list" to "📋", "menu" to "☰", "news" to "📰", "book" to "📖", "bookmark" to "🔖",
            "file" to "📄", "folder" to "📁", "download" to "⬇️", "upload" to "⬆️", "lock" to "🔒", "key" to "🔑", "gift" to "🎁", "trophy" to "🏆",
            "chart" to "📊", "stats" to "📊", "dashboard" to "📊", "wallet" to "👛", "money" to "💰", "payment" to "💳", "card" to "💳",
            "back" to "←", "arrow_back" to "←", "refresh" to "⟳", "reload" to "⟳", "close" to "✕", "add" to "➕", "plus" to "➕", "edit" to "✏️",
            "delete" to "🗑️", "trash" to "🗑️", "globe" to "🌐", "web" to "🌐", "link" to "🔗", "about" to "ℹ️", "contact" to "📇", "exit" to "🚪", "logout" to "🚪",
        )
    }
}
