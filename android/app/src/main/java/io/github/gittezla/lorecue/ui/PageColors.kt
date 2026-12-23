package io.github.gittezla.lorecue.ui

import android.content.Context
import io.github.gittezla.lorecue.R

/** The colours of a page in the reader. "app" follows the theme of the app. */
internal class PageColors(val name: String, val label: Int, val background: Int, val text: Int, val accent: Int, val mark: Int) {
    companion object {
        private val fixed = listOf(
            PageColors("white", R.string.page_white, 0xFFFFFFFF.toInt(), 0xFF1A1D1C.toInt(), 0xFF1F6660.toInt(), 0xFFD9E9E5.toInt()),
            PageColors("sepia", R.string.page_sepia, 0xFFF3EAD8.toInt(), 0xFF3A3024.toInt(), 0xFF7A4A1C.toInt(), 0xFFE3D2B2.toInt()),
            PageColors("grey", R.string.page_grey, 0xFF2B2E2E.toInt(), 0xFFD5D8D6.toInt(), 0xFF93C5BC.toInt(), 0xFF3D4B48.toInt()),
            PageColors("black", R.string.page_black, 0xFF000000.toInt(), 0xFFB4B9B7.toInt(), 0xFF86BDB4.toInt(), 0xFF1E302C.toInt()),
        )

        fun all(context: Context): List<PageColors> = listOf(
            PageColors(
                "app", R.string.page_app, context.getColor(R.color.ground), context.getColor(R.color.ink),
                context.getColor(R.color.accent), context.getColor(R.color.page_mark),
            ),
        ) + fixed

        fun of(context: Context, name: String): PageColors = all(context).let { list -> list.firstOrNull { it.name == name } ?: list[0] }
    }
}
