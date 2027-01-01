package com.plainward.bitbucket.markdownx.service;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds the PlantUML blocks in Markdown that Bitbucket has rendered, with the text the page will send for them. */
final class MarkdownDiagrams {

    /** Bitbucket writes data-language; the page also accepts the class. */
    private static final Pattern BLOCK = Pattern.compile("<code (?:data-language=\"|class=\"language-)plantuml\">([^<]*)</code>");
    private static final Pattern ENTITY = Pattern.compile("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|(amp|lt|gt|quot|apos));");
    private static final int TAB = 4;

    private MarkdownDiagrams() {
    }

    /** Adds the sources to {@code found} until there are {@code max} of them. Leaves out those that are too long to be drawn. */
    static void find(String html, int max, Collection<String> found) {
        Matcher block = BLOCK.matcher(html);
        while (found.size() < max && block.find()) {
            if (block.end(1) - block.start(1) > 6 * PlantUmlService.MAX_SOURCE_LENGTH) {
                continue;
            }
            String source = trim(withoutTabs(text(block.group(1))));
            if (!source.isEmpty() && source.length() <= PlantUmlService.MAX_SOURCE_LENGTH) {
                found.add(source);
            }
        }
    }

    private static String text(String html) {
        Matcher entity = ENTITY.matcher(html);
        StringBuilder text = new StringBuilder(html.length());
        while (entity.find()) {
            entity.appendReplacement(text, Matcher.quoteReplacement(character(entity)));
        }
        return entity.appendTail(text).toString();
    }

    private static String character(Matcher entity) {
        if (entity.group(3) == null) {
            int code = entity.group(1) != null ? Integer.parseInt(entity.group(1)) : Integer.parseInt(entity.group(2), 16);
            return Character.isValidCodePoint(code) ? new String(Character.toChars(code)) : entity.group();
        }
        switch (entity.group(3)) {
            case "amp": return "&";
            case "lt": return "<";
            case "gt": return ">";
            case "quot": return "\"";
            default: return "'";
        }
    }

    /** Bitbucket highlights the code on a page and puts spaces in place of the tabs (CodeMirror.runMode). */
    private static String withoutTabs(String source) {
        StringBuilder text = new StringBuilder(source.length());
        int column = 0;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\t') {
                do {
                    text.append(' ');
                } while (++column % TAB != 0);
            } else {
                text.append(c);
                column = c == '\n' ? 0 : column + 1;
            }
        }
        return text.toString();
    }

    /** As trim() in JavaScript, which the page uses. */
    private static String trim(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return c >= '\t' && c <= '\r' || c == '\ufeff' || Character.isSpaceChar(c);
    }
}
