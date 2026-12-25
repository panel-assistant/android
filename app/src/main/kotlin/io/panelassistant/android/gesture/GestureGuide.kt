package io.panelassistant.android.gesture

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.panelassistant.android.Config
import io.panelassistant.android.Notice
import io.panelassistant.android.NoticeForm
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.i18n.Strings

/**
 * What each gesture on this panel does, listed over the dashboard so nobody has to remember it. It names them
 * as the Configure page does, and leaves on the next tap or after [SHOWN_MS].
 */
internal object GestureGuide {
    private const val TAG = "gesture-guide"
    private const val SHOWN_MS = 30_000L
    private const val ROW_GAP = 10f

    /** The gestures that do something here, each by its name's catalogue key, with the action it runs. */
    fun rows(detectsWave: Boolean, locked: Boolean, navbarSwipe: Boolean, action: (String) -> String): List<Pair<String, String>> =
        PanelGestures.TRIGGERS.filter { it != PanelGestures.WAVE || detectsWave }
            .map { "configure.gestures.trigger.$it" to action(it) }
            .filter { (_, does) -> does != PanelGestures.NONE && does != PanelGestures.IGNORE } +
            // The two gestures no choice can change, while they apply.
            listOfNotNull(
                ("dashboard.gesture_guide.bottom_edge" to "navbar").takeIf { navbarSwipe },
                ("dashboard.gesture_guide.unlock" to "lock").takeIf { locked },
            )

    /**
     * An action in words. A dashboard, camera, script or automation is named by its id with spaces: its own name
     * is in Home Assistant, and asking for every entity to show a list would keep a slow panel waiting.
     */
    fun words(strings: Strings, action: String): String {
        val kind = action.substringBefore(':')
        val target = strings.takeIf { it.has("configure.gestures.target.$kind") }?.get("configure.gestures.target.$kind")
            ?: return strings.get("configure.gestures.action.${action.replace(':', '_')}")
        return target.replace("{name}", action.substringAfter(':').substringAfter('.').replace('_', ' ').replace('-', ' '))
    }

    fun show(activity: Activity, config: Config, rows: List<Pair<String, String>>) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        decor.findViewWithTag<View>(TAG)?.let(decor::removeView)
        val strings = CatalogueLoader.assets(activity).strings(CatalogueLoader.nativeLocale(config.uiLanguage))
        val notice = Notice(activity, config.dashboardThemeDark ?: true, NoticeForm.OVERLAY, brand = false, surfaceAlpha = 0xFF)
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        rows.forEach { (name, action) ->
            list.addView(
                LinearLayout(activity).apply {
                    addView(notice.footer(strings.get(name)).apply { setTextColor(notice.colours.text) }, half(end = notice.px(ROW_GAP)))
                    addView(notice.footer(words(strings, action)).apply { gravity = Gravity.END }, half(end = 0))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = if (list.childCount == 0) 0 else notice.px(ROW_GAP) },
            )
        }
        notice.setPill(strings.get("dashboard.gesture_guide.title"))
        notice.setBody(list)
        val margin = notice.px(Notice.MARGIN)
        val cover = FrameLayout(activity).apply {
            tag = TAG
            // A long list scrolls on a small panel; a tap on the card or beside it closes the guide.
            addView(
                ScrollView(activity).apply { addView(notice.view) },
                FrameLayout.LayoutParams(notice.widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                    .apply { setMargins(margin, margin, margin, margin) },
            )
        }
        val close = View.OnClickListener { decor.removeView(cover) }
        cover.setOnClickListener(close)
        notice.view.setOnClickListener(close)
        decor.addView(cover, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        cover.postDelayed({ decor.removeView(cover) }, SHOWN_MS)
        notice.view.announceForAccessibility(
            rows.joinToString(". ", "${strings.get("dashboard.gesture_guide.title")}. ") { (name, action) -> "${strings.get(name)}: ${words(strings, action)}" },
        )
    }

    private fun half(end: Int) =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = end }
}
