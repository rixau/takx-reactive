package dev.atakreactive.takx.runtime;

import java.awt.Color;
import java.awt.Font;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * TAKX's look and feel as CSS custom properties on the page's {@code :root} (#52,
 * docs/decisions/52-close-dropdown-and-theme.md). The names, the {@code UIManager} key each comes from and the value
 * formats are the contract: the SDK's {@code THEME_TOKENS} lists the same names (a runtime test compares them), and
 * the example's {@code TakxTruth} formats {@code UIManager}'s values the same way for the Test page.
 * <ul>
 * <li>colours: {@code #rrggbb}, lower case, or {@code #rrggbbaa} when not opaque;</li>
 * <li>{@code --takx-font-family}: {@code "<family>", sans-serif} ({@code "} and {@code \} in the name escaped);</li>
 * <li>{@code --takx-font-size}: {@code <size>px}, the font's size in CSS px: its integer size in Swing px divided by the
 * panel's page zoom ({@link Snapshot#atZoom}, #155), with at most two decimals;</li>
 * <li>a key the look and feel doesn't define leaves its property unset (the page's own fallback applies).</li>
 * </ul>
 * Dark or light: FlatLaf's {@code laf.dark}; for another look and feel, the background's luminance. The page gets
 * class {@code takx-dark} or {@code takx-light} on {@code <html>} (OpenJFX 21's WebKit has no {@code color-scheme}).
 */
final class ThemeTokens
{
    /** One custom property and the {@code UIManager} key it is read from. {@code kind}: color, font-family or font-size. */
    record Token(String name, String key, String kind)
    {
    }

    static final String COLOR = "color";
    static final String FONT_FAMILY = "font-family";
    static final String FONT_SIZE = "font-size";

    /** Every token, in the order the page receives them. FlatLaf keys (TAKX 5.8's look and feel is FlatLaf). */
    static final List<Token> TOKENS = List.of(
            new Token("--takx-color-background", "Panel.background", COLOR),
            new Token("--takx-color-foreground", "Label.foreground", COLOR),
            new Token("--takx-color-foreground-muted", "Label.disabledForeground", COLOR),
            new Token("--takx-color-accent", "Component.accentColor", COLOR),
            new Token("--takx-color-on-accent", "Button.default.foreground", COLOR),
            new Token("--takx-color-border", "Component.borderColor", COLOR),
            new Token("--takx-color-separator", "Separator.foreground", COLOR),
            new Token("--takx-color-input-background", "TextField.background", COLOR),
            new Token("--takx-color-input-foreground", "TextField.foreground", COLOR),
            new Token("--takx-color-button-background", "Button.background", COLOR),
            new Token("--takx-color-button-foreground", "Button.foreground", COLOR),
            new Token("--takx-color-selection-background", "List.selectionBackground", COLOR),
            new Token("--takx-color-selection-foreground", "List.selectionForeground", COLOR),
            new Token("--takx-font-family", "defaultFont", FONT_FAMILY),
            new Token("--takx-font-size", "defaultFont", FONT_SIZE));

    /** FlatLaf's flag for a dark look and feel. */
    static final String DARK_KEY = "laf.dark";
    static final String DARK_CLASS = "takx-dark";
    static final String LIGHT_CLASS = "takx-light";
    /** DOM event dispatched on {@code window} after the tokens were set (at every injection and every change). */
    static final String CHANGE_EVENT = "takxthemechange";

    private ThemeTokens()
    {
    }

    /** What the page gets: the tokens TAKX defines, in {@link #TOKENS} order, and dark or light. */
    record Snapshot(Map<String, String> tokens, boolean dark)
    {
        Snapshot
        {
            tokens = Collections.unmodifiableMap(new LinkedHashMap<>(tokens));
        }

        /**
         * This snapshot for a page at {@code zoom} (#155): {@code --takx-font-size} is read in Swing px, and a page
         * zoomed by {@code zoom} needs it in CSS px, so it is divided by the zoom. The rest is unchanged.
         */
        Snapshot atZoom(double zoom)
        {
            final String size = tokens.get("--takx-font-size");
            if (zoom == 1 || size == null || !size.endsWith("px")) return this;
            final Map<String, String> m = new LinkedHashMap<>(tokens);
            try
            {
                m.put("--takx-font-size", px(Double.parseDouble(size.substring(0, size.length() - 2)) / zoom));
            } catch (NumberFormatException e)
            {
                return this;
            }
            return new Snapshot(m, dark);
        }

        /**
         * The tokens as a user style sheet ({@code :root{...}}) in a {@code data:} URL, for
         * {@code WebEngine.setUserStyleSheetLocation}: WebKit applies it to every document from its first style
         * calculation, before the page's first paint, and it isn't page content, so the panel's CSP doesn't apply.
         * Values are already CSS-safe (hex colours, a quoted and escaped family, a px size).
         */
        String styleSheetUrl()
        {
            final StringBuilder css = new StringBuilder(":root{");
            for (Map.Entry<String, String> e : tokens.entrySet())
            {
                css.append(e.getKey()).append(':').append(e.getValue()).append(';');
            }
            css.append('}');
            return "data:text/css;charset=utf-8;base64,"
                    + Base64.getEncoder().encodeToString(css.toString().getBytes(StandardCharsets.UTF_8));
        }

        /**
         * The script that applies it to the current document: sets every token on {@code <html>}'s style through
         * the CSSOM (not an inline {@code <style>} or script, so the panel's CSP doesn't apply), removes
         * {@code --takx-*} properties that are no longer defined, sets the dark/light class, then
         * dispatches {@link #CHANGE_EVENT}. Values go in as JS string literals.
         */
        String script()
        {
            final StringBuilder t = new StringBuilder("{");
            for (Map.Entry<String, String> e : tokens.entrySet())
            {
                if (t.length() > 1) t.append(',');
                t.append(Js.string(e.getKey())).append(':').append(Js.string(e.getValue()));
            }
            t.append('}');
            return "(function(t,d){var r=document.documentElement;if(!r)return;var s=r.style,o=[],i,k;"
                    + "for(i=0;i<s.length;i++){if(s[i].indexOf('--takx-')===0&&!Object.prototype.hasOwnProperty.call(t,s[i]))o.push(s[i]);}"
                    + "for(i=0;i<o.length;i++)s.removeProperty(o[i]);"
                    + "for(k in t)if(Object.prototype.hasOwnProperty.call(t,k))s.setProperty(k,t[k]);"
                    + "r.classList.toggle('" + DARK_CLASS + "',d);r.classList.toggle('" + LIGHT_CLASS + "',!d);"
                    + "window.dispatchEvent(new Event('" + CHANGE_EVENT + "'));})(" + t + "," + dark + ")";
        }
    }

    /** Reads every token through {@code defaults} ({@code UIManager::get} in the runtime; EDT). */
    static Snapshot read(Function<String, Object> defaults)
    {
        Objects.requireNonNull(defaults, "defaults");
        final Map<String, String> m = new LinkedHashMap<>();
        for (Token tk : TOKENS)
        {
            final String v = format(tk, defaults.apply(tk.key()));
            if (v != null) m.put(tk.name(), v);
        }
        return new Snapshot(m, dark(defaults));
    }

    /** The CSS value of {@code token} for a {@code UIManager} value, or null if it has the wrong type or is missing. */
    static String format(Token token, Object value)
    {
        return switch (token.kind())
        {
            case COLOR -> value instanceof Color c ? color(c) : null;
            case FONT_FAMILY -> value instanceof Font f ? fontFamily(f) : null;
            case FONT_SIZE -> value instanceof Font f ? fontSize(f) : null;
            default -> null;
        };
    }

    /** {@code #rrggbb}, or {@code #rrggbbaa} when not opaque. */
    static String color(Color c)
    {
        final String rgb = String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
        return c.getAlpha() == 255 ? rgb : rgb + String.format("%02x", c.getAlpha());
    }

    /** {@code "<family>", sans-serif}: the family Swing renders with ({@code Font.getFamily()}). */
    static String fontFamily(Font f)
    {
        return familyCss(f.getFamily());
    }

    /** {@code "<family>", sans-serif}, with {@code "}, {@code \} and control characters escaped (CSS escapes). */
    static String familyCss(String family)
    {
        final StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < family.length(); i++)
        {
            final char c = family.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x7f) b.append('\\').append(Integer.toHexString(c)).append(' ');
            else b.append(c);
        }
        return b.append("\", sans-serif").toString();
    }

    /** {@code <size>px}, in Swing px ({@link Snapshot#atZoom} turns it into CSS px for a zoomed page). */
    static String fontSize(Font f)
    {
        return f.getSize() + "px";
    }

    /** {@code <n>px} with at most two decimals and no trailing zeros ({@code 15px}, {@code 14.5px}). */
    static String px(double v)
    {
        final double r = Math.round(v * 100) / 100.0;
        return (r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r)) + "px";
    }

    /** FlatLaf's {@code laf.dark}; otherwise whether {@code Panel.background} is dark. */
    static boolean dark(Function<String, Object> defaults)
    {
        final Object flag = defaults.apply(DARK_KEY);
        if (flag instanceof Boolean b) return b;
        final Object bg = defaults.apply("Panel.background");
        if (!(bg instanceof Color c)) return false;
        final double luma = (0.2126 * c.getRed() + 0.7152 * c.getGreen() + 0.0722 * c.getBlue()) / 255.0;
        return luma < 0.5;
    }
}
