package ai.opencode.feature.transcript

import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock

private val horizontalSpace = Regex("[ \\t]+")
private val lineBreak = Regex("\\s*\\n\\s*")

/**
 * Converts one assistant reply's Markdown parts into prose for speech. Code, tables and media
 * are left out; lists and quotes keep their text.
 */
fun spokenReplyText(texts: List<String>): String {
    val blocks = ArrayList<String>()
    for (text in texts) {
        if (text.isBlank()) continue
        for (block in OpenCodeMarkdownBlock.blocks(text, inlineCache = null)) {
            val spoken = when (val kind = block.kind) {
                is OpenCodeMarkdownBlock.Kind.Paragraph -> kind.text.text
                is OpenCodeMarkdownBlock.Kind.Heading -> kind.text.text
                is OpenCodeMarkdownBlock.Kind.Blockquote -> kind.text.text
                is OpenCodeMarkdownBlock.Kind.ListItem -> kind.text.text
                is OpenCodeMarkdownBlock.Kind.NumberedItem -> kind.text.text
                is OpenCodeMarkdownBlock.Kind.Code,
                is OpenCodeMarkdownBlock.Kind.Table,
                is OpenCodeMarkdownBlock.Kind.Image,
                is OpenCodeMarkdownBlock.Kind.PullRequest,
                is OpenCodeMarkdownBlock.Kind.Files,
                is OpenCodeMarkdownBlock.Kind.Math,
                is OpenCodeMarkdownBlock.Kind.Mermaid,
                OpenCodeMarkdownBlock.Kind.Divider,
                -> null
            }
            if (spoken == null) continue
            val cleaned = spoken.replace(horizontalSpace, " ").replace(lineBreak, " ").trim()
            if (cleaned.isNotEmpty()) blocks += cleaned
        }
    }
    return blocks.joinToString("\n\n")
}
