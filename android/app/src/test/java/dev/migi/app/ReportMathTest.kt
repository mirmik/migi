package dev.migi.app

import org.junit.Assert.*
import org.junit.Test

class ReportMathTest {
    private fun parse(text: String): List<Equation> {
        val report = ReportMath.protect(text)
        val restored = buildString {
            for (c in report.markdown) append(report.equations[c]?.source ?: c.toString())
        }
        assertEquals(text, restored)
        return report.equations.values.toList()
    }

    @Test fun protectsInlineAndMultilineTexBeforeMarkdownParsing() {
        val equations = parse(
            "**Значение** \$x_i + y_j\$ и \\(\\alpha_1\\). 🌊\n" +
                "$$\n  \\frac{a}{b}\n$$\n\\[ \\sqrt{2} \\]",
        )
        assertEquals(listOf("x_i + y_j", "\\alpha_1", "\\frac{a}{b}", "\\sqrt{2}"), equations.map { it.latex })
        assertEquals(listOf(false, false, true, true), equations.map { it.display })
        assertEquals("$$\n  \\frac{a}{b}\n$$", equations[2].source)
    }

    @Test fun skipsPricesEscapesAndIncompleteDelimiters() {
        assertTrue(parse("от $5 до $10, $20–$30 и $ 100, \\$5").isEmpty())
        assertTrue(parse("\\\$x\\\$ и \\\\(x\\\\)").isEmpty())
        assertTrue(parse("\$x\n+ y\$ и \\(незакрыто").isEmpty())
        assertTrue(parse("$$\nнезакрытый блок\n\nещё абзац").isEmpty())
        assertEquals(listOf("2+2", "z"), parse("от $5 до $10. \$2+2\$ и \\(z\\)").map { it.latex })
    }

    @Test fun retainsEscapedTexAndMatrixLineBreaks() {
        val matrix = "\\begin{pmatrix}a & b \\\\ c & d\\end{pmatrix}"
        assertEquals(matrix, parse("\\[$matrix\\]").single().latex)
        assertEquals("x+\\\$1", parse("\$x+\\\$1\$").single().latex)
    }

    @Test fun resumesAfterIncompleteOpenerAndDoesNotCrossInlineCode() {
        assertEquals("x", parse("\\(пропуск \\(x\\)").single().latex)
        assertEquals("x", parse("\$5 `код` \$x\$").single().latex)
        assertEquals("x", parse("$$ пропуск\n\n\\[x\\]").single().latex)
    }

    @Test fun preservesExistingMarkerCharactersAndRepeatedExpressions() {
        val equations = parse("\uE000 \$x\$ + \$x\$ \uE001")
        assertEquals(2, equations.size)
        assertEquals(equations[0], equations[1])
    }

    @Test fun workIsBoundedEvenIfEveryWordLooksLikeMath() {
        assertEquals(128, parse("\$x\$ ".repeat(512)).size)
        assertTrue(parse("\$x\$" + " ".repeat(ReportMath.MAX_REPORT_LENGTH)).isEmpty())
    }
}
