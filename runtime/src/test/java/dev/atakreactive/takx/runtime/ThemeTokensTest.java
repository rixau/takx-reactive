package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The token mapping (#52): UIManager values to CSS values, and the names the SDK lists. */
class ThemeTokensTest
{
    @Test
    void colours()
    {
        assertEquals("#252526", ThemeTokens.color(new Color(0x25, 0x25, 0x26)));
        assertEquals("#dad4bc", ThemeTokens.color(new Color(0xDA, 0xD4, 0xBC)));
        assertEquals("#ff000080", ThemeTokens.color(new Color(255, 0, 0, 128)));
    }

    @Test
    void fonts()
    {
        final Font f = new Font(Font.MONOSPACED, Font.PLAIN, 13);
        assertEquals("\"Monospaced\", sans-serif", ThemeTokens.fontFamily(f));
        assertEquals("13px", ThemeTokens.fontSize(f));
        assertEquals("\"Noto Sans\", sans-serif", ThemeTokens.familyCss("Noto Sans"));
        assertEquals("\"A\\\"B\\\\C\", sans-serif", ThemeTokens.familyCss("A\"B\\C"));
    }

    @Test
    void readsEveryTokenFromItsKeyAndLeavesOutMissingOrWrongTypes()
    {
        final Map<String, Object> d = new HashMap<>();
        d.put("Panel.background", new Color(0x25, 0x25, 0x26));
        d.put("Label.foreground", Color.WHITE);
        d.put("Component.accentColor", "not a colour");
        d.put("defaultFont", new Font(Font.SERIF, Font.PLAIN, 14));
        d.put("laf.dark", Boolean.TRUE);
        final ThemeTokens.Snapshot s = ThemeTokens.read(d::get);
        assertEquals(Map.of("--takx-color-background", "#252526", "--takx-color-foreground", "#ffffff",
                "--takx-font-family", "\"Serif\", sans-serif", "--takx-font-size", "14px"), s.tokens());
        assertEquals(List.of("--takx-color-background", "--takx-color-foreground", "--takx-font-family", "--takx-font-size"),
                List.copyOf(s.tokens().keySet()), "TOKENS order");
        assertTrue(s.dark());
        assertNull(ThemeTokens.format(ThemeTokens.TOKENS.get(0), null));
    }

    @Test
    void darkFromFlatLafsFlagElseFromTheBackground()
    {
        assertFalse(ThemeTokens.dark(Map.<String, Object>of("laf.dark", false, "Panel.background", Color.BLACK)::get));
        assertTrue(ThemeTokens.dark(Map.<String, Object>of("Panel.background", new Color(0x25, 0x25, 0x26))::get));
        assertFalse(ThemeTokens.dark(Map.<String, Object>of("Panel.background", new Color(0xee, 0xee, 0xee))::get));
        assertFalse(ThemeTokens.dark(Map.<String, Object>of()::get));
    }

    @Test
    void theScriptCarriesValuesAsStringLiterals()
    {
        final ThemeTokens.Snapshot s = new ThemeTokens.Snapshot(Map.of("--takx-font-family", "\"</script>\", sans-serif"), true);
        final String js = s.script();
        assertFalse(js.contains("</script>"), js);
        assertTrue(js.contains("\"--takx-font-family\":\"\\\"\\u003c/script\\u003e\\\", sans-serif\""), js);
        assertTrue(js.endsWith(",true)"), js);
        assertTrue(js.contains("takxthemechange"), js);
    }

    @Test
    void theStyleSheetIsADataUrlOfRootProperties()
    {
        final ThemeTokens.Snapshot s = new ThemeTokens.Snapshot(Map.of(), false);
        assertEquals(":root{}", css(s.styleSheetUrl()));
        final Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("--takx-color-background", "#252526");
        m.put("--takx-font-family", ThemeTokens.familyCss("Ünï\"}\n"));
        assertEquals(":root{--takx-color-background:#252526;--takx-font-family:\"Ünï\\\"}\\a \", sans-serif;}",
                css(new ThemeTokens.Snapshot(m, true).styleSheetUrl()));
    }

    private static String css(String url)
    {
        final String prefix = "data:text/css;charset=utf-8;base64,";
        assertTrue(url.startsWith(prefix), url);
        return new String(java.util.Base64.getDecoder().decode(url.substring(prefix.length())), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The SDK's THEME_TOKENS (sdk/src/theme/index.ts) lists exactly these names, in this order. */
    @Test
    void theSdkListsTheSameTokens() throws Exception
    {
        final String root = System.getProperty("takxReactive.repoRoot");
        final Path ts = (root != null ? Path.of(root) : Path.of("").toAbsolutePath().getParent()).resolve("sdk/src/theme/index.ts");
        final String src = Files.readString(ts);
        final Matcher block = Pattern.compile("THEME_TOKENS\\s*=\\s*\\[(.*?)]", Pattern.DOTALL).matcher(src);
        assertTrue(block.find(), "THEME_TOKENS not found in " + ts);
        final List<String> sdk = new ArrayList<>();
        final Matcher name = Pattern.compile("'(--takx-[a-z-]+)'").matcher(block.group(1));
        while (name.find()) sdk.add(name.group(1));
        assertEquals(ThemeTokens.TOKENS.stream().map(ThemeTokens.Token::name).toList(), sdk);
    }

    /** #155: a zoomed page gets the font size in CSS px; nothing else changes. */
    @Test
    void atZoomPutsTheFontSizeInCssPx()
    {
        final ThemeTokens.Snapshot s = new ThemeTokens.Snapshot(java.util.Map.of("--takx-color-background", "#101010",
                "--takx-font-size", "29px"), true);
        assertEquals("14.5px", s.atZoom(2).tokens().get("--takx-font-size"));
        assertEquals("#101010", s.atZoom(2).tokens().get("--takx-color-background"));
        assertEquals(true, s.atZoom(2).dark());
        assertEquals("19.33px", s.atZoom(1.5).tokens().get("--takx-font-size"));
        assertEquals(s, s.atZoom(1));
        final ThemeTokens.Snapshot none = new ThemeTokens.Snapshot(java.util.Map.of("--takx-color-background", "#101010"), false);
        assertEquals(none, none.atZoom(2));
        assertEquals("15px", ThemeTokens.px(15.0));
        assertEquals("15px", ThemeTokens.px(14.999));
        assertEquals("14.5px", ThemeTokens.px(14.5));
    }
}
