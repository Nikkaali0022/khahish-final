package com.khahish.app

import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily

object KhahishFontOptions {
    val names = listOf(
        "Default", "Sans Serif", "Sans Light", "Sans Condensed",
        "Sans Medium", "Sans Black", "Serif", "Serif Mono",
        "Monospace", "Casual", "Cursive", "Small Caps"
    )

    private val families = listOf(
        "sans-serif", "sans-serif", "sans-serif-light", "sans-serif-condensed",
        "sans-serif-medium", "sans-serif-black", "serif", "serif-monospace",
        "monospace", "casual", "cursive", "sans-serif-smallcaps"
    )

    fun family(name: String): FontFamily {
        val index = names.indexOf(name).let { if (it < 0) 0 else it }
        return FontFamily(Typeface.create(families[index], Typeface.NORMAL))
    }
}
