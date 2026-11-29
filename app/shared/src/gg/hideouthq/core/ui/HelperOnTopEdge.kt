package gg.hideouthq.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Dp
import gg.hideouthq.core.designsystem.theme.HideoutDimens
import gg.hideouthq.resources.Res
import gg.hideouthq.resources.helper_peek
import org.jetbrains.compose.resources.painterResource

/** Draws [helper] above the top edge, outside the bounds. The picture's bottom row is the edge it lies on. */
fun Modifier.helperOnTopEdge(helper: Painter?): Modifier = if (helper == null) this else drawWithContent {
    drawContent()
    val dimens = HideoutDimens.AppUpdate
    val drawn = Size(dimens.HelperWidth.toPx(), dimens.HelperHeight.toPx())
    translate(size.width - dimens.HelperInset.toPx() - drawn.width, -drawn.height) { with(helper) { draw(drawn) } }
}

/** The helper peeking over a dialog about [dialogHeight] tall, when the window has room above it for the picture. */
@Composable
fun helperPeek(dialogHeight: Dp): Painter? =
    if (windowHeight() >= dialogHeight + HideoutDimens.AppUpdate.HelperHeight * 2) painterResource(Res.drawable.helper_peek) else null
