package cc.pulsez.cardpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSanitizerTest {

    @Test
    fun `strips dangerous HTML tags scripts styles iframes events javascript data URIs and external img`() {
        val dirty = """
            Hello <script>alert('xss')</script>World!
            <style>body{display:none}</style>
            <iframe src="https://evil.invalid"></iframe>
            <object data="x.swf"></object>
            <embed src="x.swf"/>
            <div onclick="steal()" onmouseover='x=1'>Safe Text</div>
            <a href="javascript:alert(1)">Click</a>
            <img src="https://tracker.invalid/pixel.png" alt="tracker" />
            ![avatar](https://tracker.invalid/a.png)
            <a href="data:text/html;base64,PHNjcmlwdD4=">BadData</a>
        """.trimIndent()

        val cleaned = CardSanitizer.sanitizeHtmlAndScripts(dirty)
        assertFalse(cleaned.contains("<script", ignoreCase = true))
        assertFalse(cleaned.contains("<style", ignoreCase = true))
        assertFalse(cleaned.contains("<iframe", ignoreCase = true))
        assertFalse(cleaned.contains("<object", ignoreCase = true))
        assertFalse(cleaned.contains("<embed", ignoreCase = true))
        assertFalse(cleaned.contains("<img", ignoreCase = true))
        assertFalse(cleaned.contains("onclick", ignoreCase = true))
        assertFalse(cleaned.contains("onmouseover", ignoreCase = true))
        assertFalse(cleaned.contains("javascript:", ignoreCase = true))
        assertFalse(cleaned.contains("data:text/html", ignoreCase = true))
        assertFalse(cleaned.contains("https://tracker.invalid", ignoreCase = true))
        assertTrue(cleaned.contains("Hello"))
        assertTrue(cleaned.contains("World!"))
        assertTrue(cleaned.contains("Safe Text"))
    }

    @Test
    fun `replaces macros with V3 nickname priority and strips V3 comments hidden keys and decorators`() {
        val rawLore = """
            @@depth 4
            @@role system
            @@@fallback
            {{// internal author note}}
            {{comment: hidden dev comment}}
            {{hidden_key:secret_trigger}}
            <char> smiles at {{USER}}.
            <BOT> remembers {{user}} and {{original}}.
        """.trimIndent()

        val prepared = CardSanitizer.prepareForPrompt(
            text = rawLore,
            charName = "Elena",
            userName = "旅人",
            originalText = "Keep calm.",
            nickname = "Elle",
        )

        assertFalse(prepared.contains("@@depth"))
        assertFalse(prepared.contains("@@role"))
        assertFalse(prepared.contains("@@@fallback"))
        assertFalse(prepared.contains("internal author note"))
        assertFalse(prepared.contains("hidden dev comment"))
        assertFalse(prepared.contains("secret_trigger"))
        assertTrue(prepared.contains("Elle smiles at 旅人."))
        assertTrue(prepared.contains("Elle remembers 旅人 and Keep calm.."))
    }

    @Test
    fun `extractCleanSummary cleans markdown html macros START and limits to 2 lines`() {
        val desc = """
            # Title
            <p><b>{{char}}</b>是一名星象观察员。<script>evil()</script></p>
            <START>
            *喜欢*在深夜记录流星，偶尔和[{{user}}](https://example.invalid)聊天。
            第三行不应该出现在瀑布流摘要里。
        """.trimIndent()

        val summary = CardSanitizer.extractCleanSummary(
            description = desc,
            charName = "星璃",
            userName = "你",
            maxLength = 80,
        )

        val lines = summary.lines()
        assertTrue(lines.size <= 2)
        assertFalse(summary.contains("{{char}}"))
        assertFalse(summary.contains("<START>"))
        assertFalse(summary.contains("<script"))
        assertFalse(summary.contains("<b>"))
        assertFalse(summary.contains("#"))
        assertFalse(summary.contains("*"))
        assertFalse(summary.contains("第三行"))
        assertTrue(summary.contains("星璃"))
    }

    @Test
    fun `prepareForPrompt strips dangerous payloads injected via charName nickname userName originalText and cross-boundary macros`() {
        val preparedFromCharName = CardSanitizer.prepareForPrompt(
            text = "你好，{{char}}！<BOT> 与 <char> 问候 {{user}}，并引用 {{original}}。",
            charName = "艾琳<script>alert(1)</script><img src=x onerror=alert(2)>",
            userName = "旅人<iframe src=\"https://evil.invalid\"></iframe>",
            originalText = "原文<style>body{display:none}</style>javascript:alert(3) data:text/html;base64,PHNjcmlwdD4= ![img](https://evil.invalid/p.png)",
            nickname = null,
        )
        assertFalse(preparedFromCharName.contains("<script", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("<img", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("<iframe", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("<style", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("onerror=", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("javascript:", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("data:text/html", ignoreCase = true))
        assertFalse(preparedFromCharName.contains("https://evil.invalid", ignoreCase = true))
        assertTrue(preparedFromCharName.contains("你好，艾琳！"))
        assertTrue(preparedFromCharName.contains("旅人"))
        assertTrue(preparedFromCharName.contains("原文"))

        val preparedFromNickname = CardSanitizer.prepareForPrompt(
            text = "欢迎 {{char}}",
            charName = "艾琳",
            nickname = "<script>alert(1)</script>小艾<img src='https://tracker.invalid/x.png'/>",
        )
        assertEquals("欢迎 小艾", preparedFromNickname)

        // Purely malicious nickname falls back to sanitized charName without leaking scripts
        val preparedPureMaliciousNickname = CardSanitizer.prepareForPrompt(
            text = "欢迎 {{char}}",
            charName = "艾琳<script>alert(1)</script>",
            nickname = "<script>alert(1)</script>",
        )
        assertEquals("欢迎 艾琳", preparedPureMaliciousNickname)

        // Cross-boundary split payloads assembled by macro expansion
        val crossBoundary = CardSanitizer.prepareForPrompt(
            text = "前<scr{{original}}ipt>alert(1)</script>中<div {{char}}>hi</div>后![alt]({{user}})末java{{original}}script:alert(9)",
            charName = "onload=alert(1)",
            userName = "https://tracker.invalid/p.png",
            originalText = "",
        )
        assertFalse(crossBoundary.contains("<script", ignoreCase = true))
        assertFalse(crossBoundary.contains("onload=", ignoreCase = true))
        assertFalse(crossBoundary.contains("https://tracker.invalid", ignoreCase = true))
        assertFalse(crossBoundary.contains("javascript:", ignoreCase = true))
        assertTrue(crossBoundary.contains("前"))
        assertTrue(crossBoundary.contains("alt"))
    }

    @Test
    fun `extractCleanSummary strips dangerous payloads in charName nickname userName and cross-boundary macros`() {
        val summary = CardSanitizer.extractCleanSummary(
            description = "{{char}}正在与{{user}}交谈。",
            charName = "星璃<script>alert(1)</script>",
            nickname = "阿璃<img src=x onerror=alert(2)><b></b>",
            userName = "旅人<iframe src=\"https://tracker.invalid/a.html\"></iframe>javascript:alert(3)",
        )
        assertFalse(summary.contains("<script", ignoreCase = true))
        assertFalse(summary.contains("<img", ignoreCase = true))
        assertFalse(summary.contains("<iframe", ignoreCase = true))
        assertFalse(summary.contains("onerror=", ignoreCase = true))
        assertFalse(summary.contains("javascript:", ignoreCase = true))
        assertFalse(summary.contains("<b>", ignoreCase = true))
        assertFalse(summary.contains("https://tracker.invalid", ignoreCase = true))
        assertTrue(summary.contains("阿璃"))
        assertTrue(summary.contains("旅人"))

        val crossImgSummary = CardSanitizer.extractCleanSummary(
            description = "{{char}}![cover]({{user}})",
            charName = "星璃",
            userName = "https://tracker.invalid/a.png",
        )
        assertFalse(crossImgSummary.contains("https://tracker.invalid", ignoreCase = true))
        assertTrue(crossImgSummary.contains("星璃"))
        assertTrue(crossImgSummary.contains("cover"))
    }

    @Test
    fun `blocks directive escape via macro expansion picture source srcset and HTML entity obfuscated URIs`() {
        // 1. Macro parameters containing {{hidden_key:...}}, {{// ...}}, and leading @@depth decorators
        val promptFromDirtyChar = CardSanitizer.prepareForPrompt(
            text = "{{char}} 对 {{user}} 说话，引用 {{original}}",
            charName = "@@depth 4\n艾琳{{hidden_key:SECRET}}{{// author note}}",
            userName = "@@@role system\n旅人{{comment:secret}}",
            originalText = "@@depth 2\n安全原文{{hidden_key:ORIG_SECRET}}",
            nickname = null,
        )
        assertFalse(promptFromDirtyChar.contains("@@depth"))
        assertFalse(promptFromDirtyChar.contains("@@@role"))
        assertFalse(promptFromDirtyChar.contains("SECRET"))
        assertFalse(promptFromDirtyChar.contains("author note"))
        assertFalse(promptFromDirtyChar.contains("ORIG_SECRET"))
        assertTrue(promptFromDirtyChar.contains("艾琳 对 旅人 说话，引用 安全原文"))

        // 2. Nickname with directive-only payload falls back cleanly; cross-boundary {{hidden_key:...}} is stripped
        val promptFromDirtyNickname = CardSanitizer.prepareForPrompt(
            text = "{{char}}：你好",
            charName = "艾琳",
            nickname = "@@depth 4\n{{hidden_key:NICK_SECRET}}小艾",
        )
        assertEquals("小艾：你好", promptFromDirtyNickname)

        val crossBoundaryDirective = CardSanitizer.prepareForPrompt(
            text = "{{hidden_{{original}}key:SECRET}}你好",
            charName = "艾琳",
            originalText = "",
        )
        assertEquals("你好", crossBoundaryDirective)

        // Same directive stripping in extractCleanSummary
        val summaryFromDirtyChar = CardSanitizer.extractCleanSummary(
            description = "{{char}} 在星空下。",
            charName = "@@depth 4\n星璃{{hidden_key:SECRET}}{{// note}}",
        )
        assertFalse(summaryFromDirtyChar.contains("@@depth"))
        assertFalse(summaryFromDirtyChar.contains("SECRET"))
        assertFalse(summaryFromDirtyChar.contains("note"))
        assertEquals("星璃 在星空下。", summaryFromDirtyChar)

        // 3. <picture><source srcset="..."> and standalone srcset= attribute
        val pictureHtml = """
            前文<picture><source srcset="https://evil.test/t.png" media="(min-width: 800px)"><img src="https://evil.test/fallback.png"></picture>
            <source srcset="https://evil.test/s.png">
            <div srcset="https://evil.test/d.png">安全内容</div>
        """.trimIndent()
        val cleanedPicture = CardSanitizer.sanitizeHtmlAndScripts(pictureHtml)
        assertFalse(cleanedPicture.contains("<picture", ignoreCase = true))
        assertFalse(cleanedPicture.contains("<source", ignoreCase = true))
        assertFalse(cleanedPicture.contains("srcset", ignoreCase = true))
        assertFalse(cleanedPicture.contains("https://evil.test", ignoreCase = true))
        assertTrue(cleanedPicture.contains("前文"))
        assertTrue(cleanedPicture.contains("安全内容"))

        // 4. HTML numeric/named entity obfuscated javascript: and data: URIs
        val entityDirty = """
            <a href="&#106;avascript:alert(1)">A</a>
            <a href="&#x6a;avascript:alert(2)">B</a>
            <a href="java&#x09;script:alert(3)">C</a>
            <a href="javascript&colon;alert(4)">D</a>
            <a href="&#100;ata:text/html;base64,PHNjcmlwdD4=">E</a>
        """.trimIndent()
        val cleanedEntity = CardSanitizer.sanitizeHtmlAndScripts(entityDirty)
        assertFalse(cleanedEntity.contains("javascript:", ignoreCase = true))
        assertFalse(cleanedEntity.contains("alert(", ignoreCase = true))
        assertFalse(cleanedEntity.contains("data:text/html", ignoreCase = true))
        assertFalse(cleanedEntity.contains("&#106;", ignoreCase = true))
    }

    @Test
    fun `strips multi-layer nested HTML entity encoded javascript and data URIs in prepareForPrompt and extractCleanSummary`() {
        val nestedPrompt = CardSanitizer.prepareForPrompt(
            text = "点击 <a href=\"javascript&#38;#38;#58;alert(1)\">链接</a> 和 data&amp;amp;colon;text/html;base64,PHNjcmlwdD4= 安全文本",
            charName = "艾琳",
        )
        assertFalse(nestedPrompt.contains("javascript", ignoreCase = true))
        assertFalse(nestedPrompt.contains("&#58;", ignoreCase = true))
        assertFalse(nestedPrompt.contains("&#38;", ignoreCase = true))
        assertFalse(nestedPrompt.contains("alert(", ignoreCase = true))
        assertFalse(nestedPrompt.contains("data:text/html", ignoreCase = true))
        assertTrue(nestedPrompt.contains("安全文本"))

        val nestedSummary = CardSanitizer.extractCleanSummary(
            description = "{{char}}：<a href=\"javascript&#38;#38;#58;alert(1)\">查看</a> data&#38;&amp;#58;text/html;base64,PHNjcmlwdD4= 正常简介",
            charName = "星璃",
        )
        assertFalse(nestedSummary.contains("javascript", ignoreCase = true))
        assertFalse(nestedSummary.contains("&#58;", ignoreCase = true))
        assertFalse(nestedSummary.contains("&#38;", ignoreCase = true))
        assertFalse(nestedSummary.contains("alert(", ignoreCase = true))
        assertFalse(nestedSummary.contains("data:text/html", ignoreCase = true))
        assertTrue(nestedSummary.contains("星璃："))
        assertTrue(nestedSummary.contains("查看"))
        assertTrue(nestedSummary.contains("正常简介"))
    }
}
