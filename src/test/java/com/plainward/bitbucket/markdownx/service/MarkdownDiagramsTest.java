package com.plainward.bitbucket.markdownx.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MarkdownDiagramsTest {

    private static List<String> find(String... blocks) {
        StringBuilder html = new StringBuilder("<h1>Title</h1>\n<pre><code data-language=\"mermaid\">graph TD\n</code></pre>\n");
        for (String block : blocks) {
            html.append("<ul><li><pre><code data-language=\"plantuml\">").append(block).append("</code></pre></li></ul>\n");
        }
        return List.copyOf(MarkdownDiagramsTest.find(html.toString(), 10));
    }

    private static Set<String> find(String html, int max) {
        Set<String> found = new LinkedHashSet<>();
        MarkdownDiagrams.find(html, max, found);
        return found;
    }

    @Test
    void findsTheTextOfThePlantUmlBlocks() {
        assertEquals(List.of("A -> B\n\nB -> C", "D"), find("A -> B\n\nB -> C\n", "D\n", "D\n", " \n", ""));
        assertEquals(List.of(), List.copyOf(find("<code>language-plantuml</code><code data-language=\"plantuml2\">A</code>", 10)));
    }

    /** markdown.html is the answer of Bitbucket 10.2.8 (rest/api/1.0/markup/preview), not written by hand. */
    @Test
    void readsWhatBitbucketReallyWrites() throws Exception {
        String html;
        try (java.io.InputStream in = getClass().getResourceAsStream("/markdown.html")) {
            html = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        assertEquals(List.of("A -> B : \"x\" & <b>y</b> &lt; `z`",
                "if (a) then\n  :tab  here;\n    :indent;\nendif",
                "L1 -> L2",
                "@startuml\n\nT1 -> T2 : Стрелка\n\n@enduml",
                "F1 -> F2",
                "I1 -> I2\n  I2 -> I1",
                "Q1 -> Q2",
                "O1 -> O2"), List.copyOf(find(html, 30)));
        assertEquals(List.of("A"), List.copyOf(find("<code class=\"language-plantuml\">A</code>", 30)));
    }

    @Test
    void entitiesAreReadOnce() {
        assertEquals(List.of("A -> B : \"x\" & <b>y</b> &lt; 'z' $1 \\ Стрелка é &#1114112; &nbsp;"),
                find("A -&gt; B : &quot;x&quot; &amp; &lt;b&gt;y&lt;/b&gt; &amp;lt; &#39;z&#x27; $1 \\ Стрелка &#233; &#1114112; &nbsp;\n"));
    }

    @Test
    void tabsBecomeSpacesAsOnThePage() {
        // The block of push_check.sh: Bitbucket keeps the tab of a line in a list.
        assertEquals(List.of("if (a) then\n  :tab  here;\n    :indent;\nendif"),
                find("if (a) then\n  :tab\there;\n\t:indent;\nendif\n"));
        assertEquals(List.of("A   -&gt; B\n    c\nabcd    e".replace("&gt;", ">")), find("\tA\t-&gt; B\n  \tc\nabcd\te\n"));
    }

    @Test
    void theEndsAreCutAsInJavaScript() {
        assertEquals(List.of("A -> B"), find("\u00a0\ufeff\u2003\u000bA -&gt; B\u2028\u3000\n"));
        assertEquals(List.of("\u200bA\u0001"), find("\u200bA\u0001\n"));
    }

    @Test
    void theLimitHoldsAndTooLongBlocksDoNotCount() {
        StringBuilder html = new StringBuilder();
        html.append("<code data-language=\"plantuml\">").append("x".repeat(PlantUmlService.MAX_SOURCE_LENGTH + 1)).append("</code>");
        html.append("<code data-language=\"plantuml\">").append("&amp;".repeat(PlantUmlService.MAX_SOURCE_LENGTH)).append("</code>");
        for (int i = 0; i < 40; i++) html.append("<code data-language=\"plantuml\">A").append(i).append("</code>");
        Set<String> found = find(html.toString(), 30);
        assertEquals(30, found.size());
        assertTrue(found.contains("&".repeat(PlantUmlService.MAX_SOURCE_LENGTH)));
        assertTrue(found.contains("A28"));
    }

    @Test
    void severalMegabytesOfAnythingAreFast() {
        for (String piece : new String[]{"&", "&#", "\t", "<code data-language=\"plantuml\">", "<code data-language=\"plantuml\">\t&amp;</code>", " "}) {
            String html = "<code data-language=\"plantuml\">" + piece.repeat(4 * 1024 * 1024 / piece.length());
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> { find(html, 30); find(html + "</code>", 30); });
        }
    }
}
