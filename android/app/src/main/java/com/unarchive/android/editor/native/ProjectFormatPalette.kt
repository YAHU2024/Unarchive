package com.unarchive.android.editor.native

import androidx.core.graphics.ColorUtils
import com.unarchive.android.editor.session.ProjectForeground
import com.unarchive.android.editor.session.ProjectHighlight
import com.unarchive.android.editor.session.ProjectInlineStyle

/** Semantic colors: the same saved token has a legible variant on light and dark paper. */
internal object ProjectFormatPalette {
    data class PaintColors(val foreground: Int?, val background: Int?)

    fun color(token: ProjectForeground, darkPaper: Boolean): Int = when (token) {
        ProjectForeground.GRAY -> if (darkPaper) 0xFFD1D5DB else 0xFF535963
        ProjectForeground.RED -> if (darkPaper) 0xFFFFACA8 else 0xFFA8202C
        ProjectForeground.AMBER -> if (darkPaper) 0xFFFFD17B else 0xFF815000
        ProjectForeground.GREEN -> if (darkPaper) 0xFFB6E182 else 0xFF436B0B
        ProjectForeground.BLUE -> if (darkPaper) 0xFF9BCAFF else 0xFF1759A3
        ProjectForeground.WHITE -> 0xFFFFFFFF
    }.toInt()

    fun highlight(token: ProjectHighlight, darkPaper: Boolean): Int = when (token) {
        ProjectHighlight.PINK -> if (darkPaper) 0xFF582E3D else 0xFFFBE1E6
        ProjectHighlight.ORANGE -> if (darkPaper) 0xFF513725 else 0xFFFCE7D4
        ProjectHighlight.YELLOW -> if (darkPaper) 0xFF514316 else 0xFFF9F0C9
        ProjectHighlight.GREEN -> if (darkPaper) 0xFF324820 else 0xFFE7F4D1
        ProjectHighlight.BLUE -> if (darkPaper) 0xFF293F59 else 0xFFDCECFB
        ProjectHighlight.PURPLE -> if (darkPaper) 0xFF443454 else 0xFFEAE2FA
    }.toInt()

    fun strikeColor(surface: Int): Int = legibleOn(color(ProjectForeground.GRAY,
        darkPaper = ColorUtils.calculateLuminance(surface) <= 0.179), surface)

    fun resolve(style: ProjectInlineStyle, ink: NativeDocumentSpans.Ink, inherited: Int, struck: Boolean = false): PaintColors {
        val darkPaper = ColorUtils.calculateLuminance(ink.paper) < 0.5
        // White ink needs backing even on light paper. If a highlight is selected, use its dark variant.
        val darkBacking = darkPaper || style.foreground == ProjectForeground.WHITE
        val backing = style.highlight?.let { highlight(it, darkBacking) }
            ?: if (darkBacking && !darkPaper) 0xFF50545A.toInt() else null
        val surface = backing ?: ink.paper
        // Gray is a rendering override only. The original foreground still owns any
        // contrast backing (notably white ink on light paper) and returns on unstrike.
        if (struck) return PaintColors(strikeColor(surface), backing)
        val explicit = style.foreground?.let { color(it, darkBacking) }
        val candidate = explicit ?: inherited
        if (ColorUtils.calculateContrast(candidate, surface) >= 4.5 || (explicit == null && backing == null)) {
            return PaintColors(explicit, backing)
        }
        return PaintColors(legibleOn(candidate, surface), backing)
    }

    private fun legibleOn(candidate: Int, surface: Int): Int {
        if (ColorUtils.calculateContrast(candidate, surface) >= 4.5) return candidate
        // Improve contrast while retaining the selected hue (or inherited quote/link tint).
        val endpoint = if (ColorUtils.calculateLuminance(surface) > 0.179) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        var low = 0f
        var high = 1f
        repeat(8) {
            val mid = (low + high) * 0.5f
            if (ColorUtils.calculateContrast(ColorUtils.blendARGB(candidate, endpoint, mid), surface) >= 4.5) high = mid
            else low = mid
        }
        return ColorUtils.blendARGB(candidate, endpoint, high)
    }
}
