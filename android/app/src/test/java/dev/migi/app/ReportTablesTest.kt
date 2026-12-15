package dev.migi.app

import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell.Alignment
import org.commonmark.node.Code
import org.commonmark.node.Heading
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.junit.Assert.*
import org.junit.Test

class ReportTablesTest {
    private val parser = Parser.builder().also { ReportTablesPlugin().configureParser(it) }.build()

    private fun blocks(source: String) = generateSequence(parser.parse(source.trimIndent()).firstChild) {
        it.next
    }.toList()

    @Test fun keepsBothTablesAndNeighbouringBlocksInOrder() {
        val document = blocks("""
            Контракт `PipelineColorExport` содержит три поля:

            | Поле | Смысл |
            |---|---|
            | `resource` | Имя ресурса внутри графа |
            | `viewport_name` | Имя целевого viewport |
            | `content` | Семантика цветовых данных |

            Для `content` предусмотрены три варианта:

            | Значение | Смысл |
            |---|---|
            | `SceneLinear` | Линейный HDR |
            | `DisplayLinear` | Линейный цвет |
            | `DisplaySRGB` | sRGB |

            ## Как результат попадает на экран
        """)
        assertEquals(5, document.size)
        val rows = (document[1] as TableBlock).rows().toList()
        assertEquals(listOf(2, 2, 2, 2), rows.map { it.size })
        assertEquals("viewport_name", (rows[2][0].firstChild as Code).literal)
        assertEquals(4, (document[3] as TableBlock).rows().count())
        assertTrue(document.last() is Heading)
    }

    @Test fun honoursAlignmentEmptyCellsEscapedPipesAndInlineMarkup() {
        val table = blocks("""
            A | B | C
            :--- | :---: | ---:
            **text** | A \| B | `x\|y`
            12 | |
        """).single() as TableBlock
        val rows = table.rows().toList()
        assertEquals(listOf(Alignment.LEFT, Alignment.CENTER, Alignment.RIGHT), rows[0].map { it.alignment })
        assertTrue(rows[1][0].firstChild is StrongEmphasis)
        assertEquals("A | B", (rows[1][1].firstChild as Text).literal)
        assertEquals("x|y", (rows[1][2].firstChild as Code).literal)
        assertEquals(3, rows[2].size)
        assertNull(rows[2][1].firstChild)
        assertNull(rows[2][2].firstChild)
    }

    @Test fun mathDelimitersDoNotSplitCells() {
        val masked = ReportMath.protect("| X | Y |\n|---|---|\n| \$|x|\$ | \\(\\frac{1}{x}\\) |")
        val row = (blocks(masked.markdown).single() as TableBlock).rows().last()
        assertEquals(listOf("|x|", "\\frac{1}{x}"), row.map {
            val marker = (it.firstChild as Text).literal.single()
            masked.equations.getValue(marker).latex
        })
    }

    @Test fun pipesInProseAndFencedExamplesAreNotTables() {
        val document = blocks("""
            text | ordinary paragraph

            ~~~md
            | X | Y |
            |---|---|
            | a | b |
            ~~~

            `a | b`
        """)
        assertTrue(document.none { it is TableBlock })
    }

    @Test fun columnSizingFitsShortNamesAndWrapsDescriptions() {
        assertArrayEquals(intArrayOf(136, 214), tableColumnWidths(350, intArrayOf(108, 108), intArrayOf(136, 320)))
        assertArrayEquals(intArrayOf(70, 90, 50), tableColumnWidths(210, intArrayOf(60, 80, 40), intArrayOf(60, 80, 40)))
    }

    @Test fun narrowScreensKeepMinimumWidthsForHorizontalScrolling() {
        val minimum = intArrayOf(90, 270, 105, 80)
        assertArrayEquals(minimum, tableColumnWidths(340, minimum, intArrayOf(115, 270, 190, 140)))
    }
}
