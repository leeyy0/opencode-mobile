package ai.opencode.feature.transcript

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenReplyTests {
    @Test
    fun convertsProseAndSkipsCodeAndTables() {
        val markdown = """
            # Title

            Some **bold** text with `code`.

            - First item
            - Second item

            ```kotlin
            val hidden = 1
            ```

            | A | B |
            | - | - |
            | 1 | 2 |

            > A quote
        """.trimIndent()
        assertEquals(
            "Title\n\nSome bold text with code.\n\nFirst item\n\nSecond item\n\nA quote",
            spokenReplyText(listOf(markdown)),
        )
    }

    @Test
    fun joinsMultipleMarkdownParts() {
        assertEquals("First part\n\nSecond part", spokenReplyText(listOf("First part", "", "Second part")))
    }
}
