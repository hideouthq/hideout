package gg.hideouthq.window

import androidx.compose.ui.awt.ComposeWindow
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component
import java.awt.Container
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent

/**
 * Logs the graphics API and video card that draw the window when it opens, and again whenever Skiko gives up on one and
 * falls back to the next, which it otherwise reports only on a console an installed app does not have.
 */
internal fun ComposeWindow.logRenderer(log: (String) -> Unit) {
    val note = { log("Graphics: ${skiaLayer()?.renderInfo?.lines()?.filter(String::isNotBlank)?.joinToString(", ") ?: renderApi}") }
    addWindowListener(object : WindowAdapter() {
        override fun windowOpened(e: WindowEvent) = note()
    })
    onRenderApiChanged(note)
}

private fun Component.skiaLayer(): SkiaLayer? = when (this) {
    is SkiaLayer -> this
    is Container -> components.firstNotNullOfOrNull { it.skiaLayer() }
    else -> null
}
