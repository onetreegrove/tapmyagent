package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.elements.MarkdownTableBasicText
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

private val CellHorizontalPadding = 7.dp

internal fun chatTableRows(table: ASTNode): List<List<ASTNode>> =
    table.children.map { row -> row.children.filter { it.type == GFMTokenTypes.CELL } }
        .filter { it.isNotEmpty() }

// Fit short columns first, then share the remaining viewport between longer columns.
// Only scroll if the columns cannot fit at a readable width with the current font scale.
internal fun chatColumnWidths(natural: IntArray, viewport: Int, minWidth: Int): IntArray {
    val widths = IntArray(natural.size) { minOf(natural[it], minWidth) }
    var spare = viewport - widths.sum()
    if (spare <= 0) return widths
    for ((index, column) in natural.indices.sortedBy { natural[it] }.withIndex()) {
        val room = spare / (natural.size - index)
        val extra = minOf(room, natural[column] - widths[column])
        widths[column] += extra
        spare -= extra
    }
    // When the entire table fits, distribute any unused space without losing pixels.
    for (i in widths.indices) {
        val extra = spare / (widths.size - i)
        widths[i] += extra
        spare -= extra
    }
    return widths
}

@Composable
internal fun ChatMarkdownTable(model: MarkdownComponentModel) {
    val rows = remember(model.node) { chatTableRows(model.node) }
    val columns = rows.maxOfOrNull { it.size } ?: return
    val shape = RoundedCornerShape(10.dp)
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
    val body = model.typography.table
    val header = body.copy(fontWeight = FontWeight.SemiBold)
    val scroll = rememberScrollState()
    val thumb = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    Layout(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, divider, shape)
            .drawWithContent {
                drawContent()
                // A column can fit exactly at the right edge, completely hiding the next one.
                if (scroll.maxValue > 0) {
                    val inset = 9.dp.toPx()
                    val scale = (size.width - 2 * inset).coerceAtLeast(0f) / (size.width + scroll.maxValue)
                    val offset = if (layoutDirection == LayoutDirection.Ltr) scroll.value else scroll.maxValue - scroll.value
                    val left = inset + offset * scale
                    val y = size.height - 3.dp.toPx()
                    drawLine(thumb, Offset(left, y), Offset(left + size.width * scale, y), 2.dp.toPx(), StrokeCap.Round)
                }
            }
            .horizontalScroll(scroll),
        content = {
            // The first layer holds the header fill and one thin rule above each data row.
            rows.indices.forEach { index ->
                Spacer(Modifier.background(if (index == 0) MaterialTheme.colorScheme.surfaceContainerLow else divider))
            }
            rows.forEachIndexed { index, cells ->
                cells.forEach { cell ->
                    Box(Modifier.padding(horizontal = CellHorizontalPadding, vertical = 7.dp)) {
                        MarkdownTableBasicText(
                            content = model.content,
                            cell = cell,
                            style = if (index == 0) header else body,
                            maxLines = Int.MAX_VALUE,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val natural = IntArray(columns)
        var offset = rows.size
        rows.forEach { cells ->
            cells.indices.forEach { column ->
                val width = measurables[offset++].maxIntrinsicWidth(Constraints.Infinity)
                natural[column] = maxOf(natural[column], width)
            }
        }
        // Leave room for six full-width characters when a long column has to wrap.
        val minWidth = (body.fontSize.toPx() * 6).toInt() + 2 * CellHorizontalPadding.roundToPx()
        val widths = chatColumnWidths(natural, constraints.minWidth, minWidth)
        val width = widths.sum()
        offset = rows.size
        val cells = rows.map { row ->
            row.indices.map { column -> measurables[offset++].measure(Constraints.fixedWidth(widths[column])) }
        }
        val heights = cells.map { row -> row.maxOf { it.height } }
        val rules = rows.indices.map { index ->
            measurables[index].measure(Constraints.fixed(width, if (index == 0) heights[0] else 1.dp.roundToPx()))
        }
        layout(width, heights.sum()) {
            var y = 0
            cells.forEachIndexed { index, row ->
                rules[index].placeRelative(0, y)
                var x = 0
                row.forEachIndexed { column, cell ->
                    cell.placeRelative(x, y)
                    x += widths[column]
                }
                y += heights[index]
            }
        }
    }
}
