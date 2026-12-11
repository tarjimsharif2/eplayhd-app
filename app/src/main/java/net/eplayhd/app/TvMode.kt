package net.eplayhd.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.util.WeakHashMap

/**
 * Whole-app TV Mode: one persisted switch that re-scales the entire
 * app for TV distance and D-pad/remote use. Every helper is a no-op
 * (or an identity scale) while the mode is OFF, so the phone layout
 * stays pixel-identical; all TV-only branches read [isEnabled] at
 * bind/create time, and toggling the switch recreates MainActivity
 * so every screen rebinds under the new flag.
 *
 * Scale 1.45x: text that is 11sp on the phone renders ~16sp on TV,
 * 13sp becomes ~19sp, tiles grow from 56dp to ~81dp. The factor is
 * deliberately uniform — one number for every screen, so TV sizing
 * can never drift per-screen.
 */
object TvMode {

    const val PREF_TV_MODE = "tv_mode"

    /** Uniform TV scale applied to text sizes and scaled dimensions. */
    const val SCALE = 1.45f

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_TV_MODE, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_TV_MODE, enabled).apply()
    }

    /** 1.45 when TV Mode is on, 1.0 otherwise — multiplying by this is
        always safe, including on the phone path. */
    fun scale(context: Context): Float = if (isEnabled(context)) SCALE else 1f

    /**
     * Scale every TextView under [root] by [SCALE] when TV Mode is on,
     * restore the captured phone sizes when it is off. Idempotent:
     * each view's pre-scale size is captured once (in a WeakHashMap,
     * so recycled holders and dead views never leak), and repeat
     * applications re-derive from that captured size — never from an
     * already-scaled size. Views created after the first pass (new
     * chips, rebuilt detail rows) are captured on their first pass.
     */
    fun applyTextSizes(root: View, enabled: Boolean) {
        if (root is TextView) applyToTextView(root, enabled)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyTextSizes(root.getChildAt(i), enabled)
            }
        }
    }

    /** [applyTextSizes] for the enabled case only (detail container). */
    fun scaleTextSizes(root: View) {
        if (isEnabled(root.context)) applyTextSizes(root, true)
    }

    private val originalSizes = WeakHashMap<TextView, Float>()

    private fun applyToTextView(tv: TextView, enabled: Boolean) {
        val original = originalSizes.getOrPut(tv) { tv.textSize }
        val target = if (enabled) original * SCALE else original
        if (tv.textSize != target) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, target)
        }
    }

    /**
     * D-pad focus ring: wrap the view's current background in a
     * StateListDrawable that layers a 3dp orange rounded stroke over
     * it while focused, and shows the untouched background otherwise.
     * No-op while TV Mode is off. Applied once per view (tracked in
     * a WeakHashMap) so rebinds never nest rings. The view is also
     * made focusable, so a remote's D-pad can land on the row.
     */
    fun applyFocusRing(view: View, radiusDp: Int) {
        if (!isEnabled(view.context)) return
        if (focusWrapped[view] == true) return
        val context = view.context
        val density = context.resources.displayMetrics.density
        val base = view.background
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(Color.TRANSPARENT)
            setStroke((3 * density).toInt(), COLOR_PRIMARY_ORANGE)
        }
        val layers = if (base != null) {
            LayerDrawable(arrayOf(base, ring))
        } else {
            ring
        }
        val states = StateListDrawable()
        states.addState(intArrayOf(android.R.attr.state_focused), layers)
        states.addState(intArrayOf(), base ?: transparentBg(radiusDp, density))
        view.background = states
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        focusWrapped[view] = true
    }

    private val focusWrapped = WeakHashMap<View, Boolean>()

    private fun transparentBg(radiusDp: Int, density: Float): Drawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(Color.TRANSPARENT)
        }

    /** Make a clickable control (chip, pill, button) D-pad-focusable
        in TV Mode; restores the default (not focusable) when off. */
    fun makeFocusable(view: View, enabled: Boolean) {
        view.isFocusable = enabled
        view.isFocusableInTouchMode = enabled
    }

    /**
     * Resize a view to [widthDp] x [heightDp] phone dp, scaled by
     * [SCALE] in TV Mode. Deterministic in both directions (the same
     * phone dp always produces the same size), so bind code can call
     * it on every bind without a restore path.
     */
    fun resize(view: View, widthDp: Int, heightDp: Int) {
        val params = view.layoutParams ?: return
        params.width = view.tvDp(widthDp)
        params.height = view.tvDp(heightDp)
        view.layoutParams = params
    }

    /** Resize a square tile (logo wraps, channel tiles). */
    fun resizeSquare(view: View, sizeDp: Int) = resize(view, sizeDp, sizeDp)

    /** Resize only the height (TV grid tiles keep match_parent width). */
    fun resizeHeight(view: View, heightDp: Int) {
        val params = view.layoutParams ?: return
        params.height = view.tvDp(heightDp)
        view.layoutParams = params
    }
}

/** Density pixels scaled by the TV factor: identical to [dp] while
    TV Mode is off, 1.45x while it is on. */
internal fun View.tvDp(value: Int): Int =
    (value * resources.displayMetrics.density * TvMode.scale(context)).toInt()
