package ai.opencode.feature.transcript.markdown

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.AppTheme
import ai.opencode.core.ui.OpenCodeColors
import ai.opencode.feature.media.ImageLinkPolicy
import ai.opencode.feature.media.LinkMenuAction
import ai.opencode.feature.media.LinkPreviewExtractor
import ai.opencode.feature.transcript.TranscriptLayoutTuning
import ai.opencode.feature.transcript.links.linkTextBlocks
import ai.opencode.feature.transcript.markdown.OpenCodeMarkdownBlock.Kind
import ai.opencode.feature.transcript.markdown.ui.InlineLinkStyle
import ai.opencode.feature.transcript.markdown.ui.MarkdownPresentation
import ai.opencode.feature.transcript.markdown.ui.MarkdownStyle
import ai.opencode.feature.transcript.markdown.ui.PresentationOptions
import ai.opencode.feature.transcript.selection.TranscriptSelectionLeaf
import ai.opencode.feature.transcript.selection.TranscriptSelectionLeafKey
import ai.opencode.feature.transcript.selection.TranscriptSelectionText
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CodeUrlAutolinkTests {
    @get:Rule val isolation = TestIsolationRule()

    private val style = MarkdownStyle(TranscriptLayoutTuning(), OpenCodeColors.resolve(AppTheme.System, isDark = false))

    private fun paraLinks(src: String): List<Pair<String, String>> {
        val blocks = OpenCodeMarkdownBlock.blocks(src, inlineCache = null)
        return blocks.flatMap { block ->
            val inline = when (val kind = block.kind) {
                is Kind.Paragraph -> kind.text
                is Kind.NumberedItem -> kind.text
                is Kind.ListItem -> kind.text
                is Kind.Blockquote -> kind.text
                is Kind.Heading -> kind.text
                else -> return@flatMap emptyList()
            }
            inline.runs.mapNotNull { run -> run.link?.let { run.text to it } }
        }
    }

    @Test fun matchesWholeSpanEmbeddedIpv4Ipv6BalancedDelimitersAndNormalizesScheme() {
        val cases = listOf(
            "`https://192.168.1.202:8101/`" to listOf("https://192.168.1.202:8101/" to "https://192.168.1.202:8101/"),
            "`https://github.com/anomalyco/rune/pull/6513`" to listOf("https://github.com/anomalyco/rune/pull/6513" to "https://github.com/anomalyco/rune/pull/6513"),
            "`http://localhost:3000/api`" to listOf("http://localhost:3000/api" to "http://localhost:3000/api"),
            // Uppercase scheme keeps verbatim display text while normalizing scheme lowercase for Android Intent matching.
            "`HTTP://EXAMPLE.COM/Path`" to listOf("HTTP://EXAMPLE.COM/Path" to "http://EXAMPLE.COM/Path"),
            "`HTTPS://192.168.1.202:8101/`" to listOf("HTTPS://192.168.1.202:8101/" to "https://192.168.1.202:8101/"),
            "`https://example.com/café`" to listOf("https://example.com/café" to "https://example.com/caf%C3%A9"),
            "`curl -fsSL https://opencode.ai/install | bash`" to listOf("https://opencode.ai/install" to "https://opencode.ai/install"),
            "`curl -fsSL https://opencode.ai/install|bash`" to listOf("https://opencode.ai/install" to "https://opencode.ai/install"),
            "`https://a.example|https://b.example`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`fetch('https://api.example.com/v1?x=1#top')`" to listOf("https://api.example.com/v1?x=1#top" to "https://api.example.com/v1?x=1#top"),
            "`fetch(\"https://api.example.com/v2\")`" to listOf("https://api.example.com/v2" to "https://api.example.com/v2"),
            "`{'url':'https://example.com/a','m':'GET'}`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`{'a':'https://a.example','b':'https://b.example'}`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`A='url https://a.example';B='https://b.example'`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`['see https://a.example/x','https://b.example/y']`" to listOf("https://a.example/x" to "https://a.example/x", "https://b.example/y" to "https://b.example/y"),
            "`(https://a.example)(https://b.example)`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`[https://a.example][https://b.example]`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`{https://a.example}{https://b.example}`" to listOf("https://a.example" to "https://a.example", "https://b.example" to "https://b.example"),
            "`fn({https://example.com},true)`" to listOf("https://example.com" to "https://example.com"),
            "`https://en.wikipedia.org/wiki/Murphy's_law`" to listOf("https://en.wikipedia.org/wiki/Murphy's_law" to "https://en.wikipedia.org/wiki/Murphy's_law"),
            "`(https://en.wikipedia.org/wiki/Rust_(programming_language))`" to listOf("https://en.wikipedia.org/wiki/Rust_(programming_language)" to "https://en.wikipedia.org/wiki/Rust_(programming_language)"),
            "`http://[::1]`" to listOf("http://[::1]" to "http://[::1]"),
            "`http://[::1]:3000/api`" to listOf("http://[::1]:3000/api" to "http://[::1]:3000/api"),
            "`http://[2001:db8::1]:8080/health`" to listOf("http://[2001:db8::1]:8080/health" to "http://[2001:db8::1]:8080/health"),
            "`http://[::ffff:192.0.2.1]:8080/ok`" to listOf("http://[::ffff:192.0.2.1]:8080/ok" to "http://[::ffff:192.0.2.1]:8080/ok"),
            "`Check http://localhost:8080: ok`" to listOf("http://localhost:8080" to "http://localhost:8080"),
            "`http://[::1]:3000:`" to listOf("http://[::1]:3000" to "http://[::1]:3000"),
            "`https://example.com/a.`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`https://example.com/a,`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`https://example.com/a;`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`https://example.com/a:`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`https://example.com/a!`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`https://example.com/a?`" to listOf("https://example.com/a" to "https://example.com/a"),
            "`{https://example.com}`" to listOf("https://example.com" to "https://example.com"),
            "`<https://example.com/wrapped>`" to listOf("https://example.com/wrapped" to "https://example.com/wrapped"),
            "`<span>https://example.com/tag</span>`" to listOf("https://example.com/tag" to "https://example.com/tag"),
            "`https://github.com/anomalyco/rune/compare/dev...main`" to listOf("https://github.com/anomalyco/rune/compare/dev...main" to "https://github.com/anomalyco/rune/compare/dev...main"),
            "`curl https://a.example/x, https://b.example/y;`" to listOf("https://a.example/x" to "https://a.example/x", "https://b.example/y" to "https://b.example/y"),
            "`参照https://example.com/cjk`" to listOf("https://example.com/cjk" to "https://example.com/cjk"),
        )
        for ((src, want) in cases) {
            assertEquals("input: $src", want, paraLinks(src))
        }
    }

    @Test fun splitCodeRunsPreserveSurroundingCodeAttributes() {
        val para = OpenCodeMarkdownBlock.blocks("`curl -fsSL https://opencode.ai/install | bash`", null).single().kind as Kind.Paragraph
        assertEquals(3, para.text.runs.size)
        val (before, urlRun, after) = para.text.runs
        assertEquals("curl -fsSL ", before.text)
        assertTrue(before.code && before.secondary && before.link == null && !before.codeAutolink)
        assertEquals("https://opencode.ai/install", urlRun.text)
        assertTrue(urlRun.code && !urlRun.secondary && urlRun.link == "https://opencode.ai/install" && urlRun.codeAutolink)
        assertEquals(" | bash", after.text)
        assertTrue(after.code && after.secondary && after.link == null && !after.codeAutolink)
        assertEquals("curl -fsSL https://opencode.ai/install | bash", para.text.text)
    }

    @Test fun rejectsPlaceholdersEllipsesInvalidAuthoritiesUnsafeSchemesAndCodeBlocks() {
        val rejected = listOf(
            "`www.example.com`",
            "`javascript:alert(1)`",
            "`data:text/html,<script>alert(1)</script>`",
            "`file:///etc/hosts`",
            "`mailto:user@example.com`",
            "`vbscript:msgbox(1)`",
            "`ftp://files.example.com/a`",
            "`https://example.com/<id>`",
            "`https://example.com/<my id>/profile`",
            "`https://example.com/<id`",
            "`http://host:<port>`",
            "`http://<host>:8080/api`",
            "`https://example.com/{id}`",
            "`https://example.com/\${id}`",
            "`https://example.com/\$id`",
            "`https://example.com/\\\${id}`",
            "`https://example.com/\\\$id`",
            "`https://\$HOST/api`",
            "`https://example.com/users/[id]`",
            "``https://example.com/`cmd` ``",
            "`https://example.com/...`",
            "`https://example.com/...,`",
            "`https://example.com/...;`",
            "`https://example.com/.../`",
            "`https://example.com/.../bar`",
            "`(https://example.com/...),`",
            "`https://example.com/…`",
            "`https://example.com/…,`",
            "`(https://example.com/...)`",
            "`http://...`",
            "`https://*.example.com`",
            "`http://user:pass@example.com`",
            "`http://[placeholder]/api`",
            "`http://[1.2.3.4::]`",
            "`http://[2001:db8:1.2.3.4::]`",
            "`http://[::1]:<port>`",
            "`http://[::1]:`",
            "`http://[::1]:,`",
            "`(http://[::1]:)`",
            "`http://[::1]:0`",
            "`http://[::1]:65536`",
            "`http://[::1]:99999`",
            "`http://localhost:`",
            "`http://localhost:0`",
            "`http://localhost:65536`",
            "`http://localhost:999999999999`",
            "`https://example.com:`",
            "`http://999.999.999.999`",
            "`http://256.0.0.1:8080/`",
            "`http://1.2.3.4.5`",
            "`http://01.02.03.04`",
            "`http://12345`",
            "`http://my_host:8080`",
            "`https://your_domain/api`",
            "`https://a-.example.com`",
            "`https://a.-example.com`",
            "`https://foo.-.bar`",
            "`http://[:::]`",
            "`http://[1:2:3:4:5:6:7:8:9]`",
            "`http://[2001:db8::1::2]`",
            "`foohttps://example.com`",
            "`my_http://example.com`",
            "`caféhttps://example.com`",
            "`https://`",
            "```\nhttps://in.fence.example\n```",
        )
        for (src in rejected) {
            assertEquals("must not autolink: $src", emptyList<Pair<String, String>>(), paraLinks(src))
        }
    }

    @Test fun preservesOuterLinksFilePathsPairingLinksAndWorksInContainers() {
        assertEquals(
            listOf("https://foo.com" to "https://bar.com"),
            paraLinks("[`https://foo.com`](https://bar.com)"),
        )
        val outerRun = (OpenCodeMarkdownBlock.blocks("[`https://foo.com`](https://bar.com)", null).single().kind as Kind.Paragraph).text.runs.single()
        assertFalse(outerRun.codeAutolink)

        val fileBlocks = OpenCodeMarkdownBlock.blocks("Check `Sources/App.swift` and `https://192.168.1.202:8101/`.", null)
        val fileRuns = (fileBlocks.single().kind as Kind.Paragraph).text.runs.filter { it.link != null }
        assertEquals(2, fileRuns.size)
        assertTrue(fileRuns[0].link!!.startsWith("opencode-file://"))
        assertFalse(fileRuns[0].codeAutolink)
        assertEquals("https://192.168.1.202:8101/", fileRuns[1].link)
        assertTrue(fileRuns[1].codeAutolink)

        // Pairing link inside inline code still respects LinkMenuAction.offers (valid vs malformed).
        val validPair = "https://192.168.1.10:4096/auth/connect/Ab3_x-9Q"
        val badPair = "https://opencode.ai/pair"
        assertTrue(LinkMenuAction.offers(validPair))
        assertFalse(LinkMenuAction.offers(badPair))
        assertEquals(listOf(validPair to validPair), paraLinks("`$validPair`"))

        val doc = """
            # See `https://head.example`

            1. **01 — Split View:** `https://192.168.1.202:8101/`

            - Run `curl https://list.example/sh`

            > Check `https://quote.example/q`

            | Link |
            | --- |
            | `https://table.example/t` |
        """.trimIndent()
        val blocks = OpenCodeMarkdownBlock.blocks(doc, null)
        assertEquals(listOf("https://head.example"), (blocks[0].kind as Kind.Heading).text.runs.mapNotNull { it.link })
        assertEquals(listOf("https://192.168.1.202:8101/"), (blocks[1].kind as Kind.NumberedItem).text.runs.mapNotNull { it.link })
        assertEquals(listOf("https://list.example/sh"), (blocks[2].kind as Kind.ListItem).text.runs.mapNotNull { it.link })
        assertEquals(listOf("https://quote.example/q"), (blocks[3].kind as Kind.Blockquote).text.runs.mapNotNull { it.link })
        val table = blocks[4].kind as Kind.Table
        assertEquals(listOf("https://table.example/t"), table.rows[0][0].runs.mapNotNull { it.link })
    }

    @Test fun markdownSerializationLinkPreviewsAndImagePreviewsTreatCodeAutolinksAsCode() {
        val src = "Run `curl -fsSL https://opencode.ai/install | bash` or `https://192.168.1.202:8101/`."
        val blocks = OpenCodeMarkdownBlock.blocks(src, null)
        val para = blocks.single().kind as Kind.Paragraph
        assertEquals(src, OpenCodeMarkdownBlock.markdown(para.text))
        assertEquals(emptyList<Any>(), LinkPreviewExtractor.targets(blocks.linkTextBlocks()))

        // Double-backtick span containing a backtick and a URL serializes cleanly with double backticks.
        val dbl = "Run ``curl `echo hi` https://example.com`` now."
        val dblPara = OpenCodeMarkdownBlock.blocks(dbl, null).single().kind as Kind.Paragraph
        assertEquals(dbl, OpenCodeMarkdownBlock.markdown(dblPara.text))

        // Distinct adjacent styled code spans do not merge into one span.
        val styled = OpenCodeMarkdownBlock.blocks("**`https://a.example`**`https://b.example`", null).single().kind as Kind.Paragraph
        assertEquals("`https://a.example``https://b.example`", OpenCodeMarkdownBlock.markdown(styled.text))

        // Direct image URLs inside inline code do not spawn image preview thumbnails.
        val imgBlocks = OpenCodeMarkdownBlock.blocks("See `https://example.com/pic.png`.", null)
        assertTrue(ImageLinkPolicy.plan(imgBlocks.linkTextBlocks(), growing = false).isEmpty())
    }

    @Test fun presentationSelectionAndTalkBackHintWorkForCodeAutolinks() {
        val url = "https://192.168.1.202:8101/"
        val src = "1. **01 — Split View:** `$url` (PID `611582`)"
        val item = OpenCodeMarkdownBlock.blocks(src, null).single().kind as Kind.NumberedItem
        for (linkStyle in listOf(InlineLinkStyle.Today, InlineLinkStyle.Icon, InlineLinkStyle.Address, InlineLinkStyle.Chip)) {
            val presented = MarkdownPresentation.present(
                item.text,
                PresentationOptions(style.bodyColor, style.bodySize, linkStyle = linkStyle, isGrowing = false),
                style,
                targets = emptyMap(),
                density = Density(1f),
                links = null,
                siteIcon = { null },
            )
            assertTrue("style=$linkStyle text=${presented.text.text}", presented.text.text.contains(url))
            assertTrue("no icon slot injected for style=$linkStyle", presented.inlineContent.isEmpty())
            assertTrue("no favicon fetched for style=$linkStyle", presented.fetchableLinks.isEmpty())
            val tags = presented.text.getLinkAnnotations(0, presented.text.length)
                .mapNotNull { (it.item as? LinkAnnotation.Clickable)?.tag }
            assertEquals(listOf(url), tags)
            assertEquals(listOf(url), presented.menuLinks)
            if (linkStyle != InlineLinkStyle.Today) {
                assertNotNull("TalkBack linkHint populated for style=$linkStyle", presented.linkHint)
                assertTrue(presented.linkHint!!.contains("192.168.1.202"))
            }
        }

        // Selection leaf marks only the URL slice as a link; surrounding code in the same span stays selectable.
        val cmdPara = OpenCodeMarkdownBlock.blocks("`curl https://opencode.ai/install | bash`", null).single().kind as Kind.Paragraph
        val presentedCmd = MarkdownPresentation.present(
            cmdPara.text,
            PresentationOptions(style.bodyColor, style.bodySize, linkStyle = InlineLinkStyle.Address, isGrowing = false),
            style,
            targets = emptyMap(),
            density = Density(1f),
            links = null,
            siteIcon = { null },
        )
        val leaf = TranscriptSelectionText.leaf(TranscriptSelectionLeafKey("m1", 0), TranscriptSelectionLeaf.Role.Prose, 0, presentedCmd)
        assertFalse(leaf.isLink(0)) // "curl "
        assertTrue(leaf.isLink(6)) // inside "https://opencode.ai/install"
        assertFalse(leaf.isLink(presentedCmd.text.length - 1)) // " | bash"
    }

    @Test fun adjacentProseLinkAndCodeAutolinkWithSameUrlStaySeparate() {
        val url = "https://example.com/a"
        val src = "[$url]($url)`$url`"
        val para = OpenCodeMarkdownBlock.blocks(src, null).single().kind as Kind.Paragraph
        val presented = MarkdownPresentation.present(
            para.text,
            PresentationOptions(style.bodyColor, style.bodySize, linkStyle = InlineLinkStyle.Address, isGrowing = false),
            style,
            targets = emptyMap(),
            density = Density(1f),
            links = null,
            siteIcon = { null },
        )
        assertEquals(1, presented.inlineContent.size)
        assertTrue(presented.text.text.endsWith(url))
    }

    @Test fun streamingCharByCharNeverFlashesPlaceholdersAndMatchesFinalParse() {
        val src = "See `https://192.168.1.202:8101/` and `curl -fsSL https://opencode.ai/install | bash` plus [`https://foo.com`](https://bar.com)."
        val stream = MarkdownStream()
        var finalStream = emptyList<OpenCodeMarkdownBlock>()
        for (i in 1..src.length) {
            finalStream = stream.update(src.substring(0, i), streaming = i < src.length)
        }
        assertEquals(OpenCodeMarkdownBlock.blocks(src, null), finalStream)

        // Streaming a `<placeholder>` URL never flashes clickable before `>` arrives.
        val placeholder = "`https://example.com/<id>`"
        val phStream = MarkdownStream()
        for (i in 1..placeholder.length) {
            val prefix = placeholder.substring(0, i)
            val blocks = phStream.update(prefix, streaming = i < placeholder.length)
            if (prefix.contains("<")) {
                val links = blocks.flatMap { (it.kind as? Kind.Paragraph)?.text?.runs.orEmpty() }.mapNotNull { it.link }
                assertEquals("prefix $prefix must not flash link", emptyList<String>(), links)
            }
        }
    }
}