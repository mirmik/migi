package dev.migi.app

import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.Prop
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Node
import org.commonmark.parser.Parser

/** Range markers move with the underlying text when the TeX placeholders are restored. */
internal class ReportTable(val rows: List<List<Cell>>) {
    class Cell(val alignment: TableCell.Alignment?)

    companion object {
        // Bound both the parser's expansion of ragged tables and the number of
        // selectable Android text views in a report.
        const val MAX_SEPARATORS = 1024
        const val MAX_CELLS = 384
    }
}

private fun Node.children() = generateSequence(firstChild) { it.next }

internal fun TableBlock.rows(): Sequence<List<TableCell>> =
    children().flatMap { section -> section.children() }.map { row ->
        row.children().filterIsInstance<TableCell>().toList()
    }

/** Let CommonMark handle fenced blocks, escaping, alignment and inline markup in cells. */
internal class ReportTablesPlugin : AbstractMarkwonPlugin() {
    private val cellsLeft = Prop.of<Int>("migi.report.cellsLeft")

    override fun configureParser(builder: Parser.Builder) {
        builder.extensions(listOf(TablesExtension.create()))
    }

    override fun configureVisitor(builder: MarkwonVisitor.Builder) {
        builder.on(TableBlock::class.java) { visitor, table ->
            visitor.blockStart(table)
            val start = visitor.length()
            val rows = table.rows().toList()
            val remaining = cellsLeft.get(visitor.renderProps(), ReportTable.MAX_CELLS)
            val count = rows.sumOf { it.size }
            // Oversized tables keep the row-by-row text without allocating a span
            // and a selectable TextView for every cell. Smaller tables still render.
            val grid = count in 1..remaining
            val markers = mutableListOf<List<ReportTable.Cell>>()
            rows.forEachIndexed { rowIndex, cells ->
                if (rowIndex > 0) visitor.builder().append('\n')
                val row = mutableListOf<ReportTable.Cell>()
                cells.forEachIndexed { column, cell ->
                    if (column > 0) visitor.builder().append("  ·  ")
                    val cellStart = visitor.length()
                    visitor.visitChildren(cell)
                    if (visitor.length() == cellStart) visitor.builder().append('\u00A0')
                    if (grid) {
                        val marker = ReportTable.Cell(cell.alignment)
                        visitor.setSpans(cellStart, marker)
                        row.add(marker)
                    }
                }
                if (grid) markers.add(row)
            }
            visitor.setSpans(start, ReportParagraph(true))
            if (grid) {
                visitor.setSpans(start, ReportTable(markers))
                cellsLeft.set(visitor.renderProps(), remaining - count)
            }
            visitor.blockEnd(table)
        }
    }
}

/** Short columns keep their natural size. Long columns share the remaining space.
 * If even the minimum widths don't fit, only the table will scroll horizontally. */
internal fun tableColumnWidths(available: Int, minimum: IntArray, preferred: IntArray): IntArray {
    val widths = minimum.copyOf()
    var extra = available - widths.sum()
    while (extra > 0) {
        val growing = widths.indices.filter { widths[it] < preferred[it] }
        if (growing.isEmpty()) {
            for (i in widths.indices) {
                val share = extra / (widths.size - i)
                widths[i] += share
                extra -= share
            }
            break
        }
        val share = maxOf(1, extra / growing.size)
        for (i in growing) {
            val growth = minOf(share, extra, preferred[i] - widths[i])
            widths[i] += growth
            extra -= growth
        }
    }
    return widths
}
