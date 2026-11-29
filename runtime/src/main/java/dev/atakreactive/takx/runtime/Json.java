package dev.atakreactive.takx.runtime;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The strict JSON codec of the runtime and the bridge (docs/decisions/44-bridge-split.md), with no dependency.
 * <ul>
 * <li><b>Values</b> are plain Java: {@code null}, {@link Boolean}, {@link Double} (every number, as JavaScript sees
 * it), {@link String}, {@code List<Object>} and {@code Map<String, Object>} (insertion-ordered). JSON {@code null}
 * is Java {@code null}; a key with a null value is present in the map ({@code containsKey}).</li>
 * <li><b>{@link #parse}</b> is strict RFC 8259: exactly one value, then only whitespace; no NaN, Infinity, comments,
 * trailing commas, single quotes or unescaped control characters; nesting at most {@link #MAX_DEPTH}. A duplicate
 * key keeps the last value, as {@code JSON.parse} does.</li>
 * <li><b>{@link #encode}</b> writes canonical text: no whitespace, numbers as JavaScript's {@code String(n)} writes
 * them ({@code JSON.stringify}'s form), and every string escaped as {@link Js#string} does (quote, backslash,
 * controls, U+2028, U+2029, {@code <}, {@code >}; spec/behavior/takx.md BHV-TX-03), so the text is safe to splice into
 * script. Non-finite numbers are refused ({@link IllegalArgumentException}): they must never reach the wire
 * (BHV-TX-02), and {@link Obj} has the field helpers that map them to null, an omitted field or a default.</li>
 * <li><b>{@link #canonical}</b> is {@code encode(parse(text))}: the only form in which JSON text from elsewhere is
 * passed on.</li>
 * </ul>
 * Any thread; stateless.
 */
public final class Json
{
    /** Deepest nesting of arrays and objects {@link #parse} accepts. */
    public static final int MAX_DEPTH = 64;

    private Json()
    {
    }

    /** The text isn't one strict JSON value. */
    public static final class ParseException extends IllegalArgumentException
    {
        /** Offset in the input where parsing failed. */
        public final int offset;

        ParseException(String message, int offset)
        {
            super(message + " at offset " + offset);
            this.offset = offset;
        }
    }

    // --- parse

    /** Parses exactly one JSON value. Throws {@link ParseException} for anything else, including null input. */
    public static Object parse(String text)
    {
        if (text == null) throw new ParseException("no JSON text", 0);
        final Parser p = new Parser(text);
        p.ws();
        final Object v = p.value(0);
        p.ws();
        if (p.i != text.length()) throw new ParseException("text after the JSON value", p.i);
        return v;
    }

    /** {@link #encode}{@code (}{@link #parse}{@code (text))}: the canonical, script-safe form of one JSON value. */
    public static String canonical(String text)
    {
        return encode(parse(text));
    }

    private static final class Parser
    {
        final String s;
        int i;

        Parser(String s)
        {
            this.s = s;
        }

        void ws()
        {
            while (i < s.length())
            {
                final char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }

        Object value(int depth)
        {
            if (i >= s.length()) throw new ParseException("unexpected end of input", i);
            final char c = s.charAt(i);
            switch (c)
            {
                case '{':
                    return object(depth + 1);
                case '[':
                    return array(depth + 1);
                case '"':
                    return string();
                case 't':
                    literal("true");
                    return Boolean.TRUE;
                case 'f':
                    literal("false");
                    return Boolean.FALSE;
                case 'n':
                    literal("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return number();
                    throw new ParseException("unexpected character '" + c + "'", i);
            }
        }

        void literal(String word)
        {
            if (!s.startsWith(word, i)) throw new ParseException("expected " + word, i);
            i += word.length();
        }

        Map<String, Object> object(int depth)
        {
            if (depth > MAX_DEPTH) throw new ParseException("nested deeper than " + MAX_DEPTH, i);
            i++; // {
            final Map<String, Object> m = new LinkedHashMap<>();
            ws();
            if (peek() == '}')
            {
                i++;
                return m;
            }
            while (true)
            {
                ws();
                if (peek() != '"') throw new ParseException("expected a string key", i);
                final String k = string();
                ws();
                expect(':');
                ws();
                m.put(k, value(depth));
                ws();
                final char c = peek();
                i++;
                if (c == '}') return m;
                if (c != ',') throw new ParseException("expected ',' or '}'", i - 1);
            }
        }

        List<Object> array(int depth)
        {
            if (depth > MAX_DEPTH) throw new ParseException("nested deeper than " + MAX_DEPTH, i);
            i++; // [
            final List<Object> l = new ArrayList<>();
            ws();
            if (peek() == ']')
            {
                i++;
                return l;
            }
            while (true)
            {
                ws();
                l.add(value(depth));
                ws();
                final char c = peek();
                i++;
                if (c == ']') return l;
                if (c != ',') throw new ParseException("expected ',' or ']'", i - 1);
            }
        }

        char peek()
        {
            if (i >= s.length()) throw new ParseException("unexpected end of input", i);
            return s.charAt(i);
        }

        void expect(char c)
        {
            if (peek() != c) throw new ParseException("expected '" + c + "'", i);
            i++;
        }

        String string()
        {
            i++; // opening quote
            final StringBuilder b = new StringBuilder();
            while (true)
            {
                if (i >= s.length()) throw new ParseException("unterminated string", i);
                final char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c < 0x20) throw new ParseException("unescaped control character in a string", i - 1);
                if (c != '\\')
                {
                    b.append(c);
                    continue;
                }
                if (i >= s.length()) throw new ParseException("unterminated escape", i);
                final char e = s.charAt(i++);
                switch (e)
                {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw new ParseException("short \\u escape", i);
                        int v = 0;
                        for (int k = 0; k < 4; k++)
                        {
                            final int d = hexDigit(s.charAt(i + k)); // ASCII only: Character.digit takes any script's digits
                            if (d < 0) throw new ParseException("bad \\u escape", i + k);
                            v = v * 16 + d;
                        }
                        i += 4;
                        b.append((char) v);
                    }
                    default -> throw new ParseException("bad escape '\\" + e + "'", i - 1);
                }
            }
        }

        Double number()
        {
            final int start = i;
            if (s.charAt(i) == '-') i++;
            if (i >= s.length()) throw new ParseException("bad number", start);
            if (s.charAt(i) == '0') i++;
            else if (s.charAt(i) >= '1' && s.charAt(i) <= '9') digits();
            else throw new ParseException("bad number", start);
            if (i < s.length() && s.charAt(i) == '.')
            {
                i++;
                if (!digits()) throw new ParseException("bad fraction", i);
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E'))
            {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (!digits()) throw new ParseException("bad exponent", i);
            }
            // Like JSON.parse: a literal too large for a double becomes Infinity there; refuse it here, since it
            // could never be written back (BHV-TX-02).
            final double d = Double.parseDouble(s.substring(start, i));
            if (!Double.isFinite(d)) throw new ParseException("number out of range", start);
            return d;
        }

        static int hexDigit(char c)
        {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
        }

        boolean digits()
        {
            final int start = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            return i > start;
        }
    }

    // --- encode

    /**
     * Canonical JSON text for {@code value} (see the class comment for the accepted types; any other {@link Number}
     * is written as its double value). Throws {@link IllegalArgumentException} for a non-finite number, a map key
     * that isn't a string, or any other type.
     */
    public static String encode(Object value)
    {
        final StringBuilder b = new StringBuilder();
        write(b, value, 0);
        return b.toString();
    }

    /** A JSON string literal for {@code s} with the BHV-TX-03 escapes; {@code null} gives {@code null}. */
    public static String quote(String s)
    {
        return Js.string(s);
    }

    /**
     * JavaScript's {@code String(n)} for a finite double, which is also {@code JSON.stringify}'s form: integers
     * without a fraction or exponent below 1e21, exponents as {@code 1e+21} / {@code 1e-7}, {@code -0} as {@code 0}.
     */
    public static String number(double d)
    {
        if (!Double.isFinite(d)) throw new IllegalArgumentException("non-finite number: " + d);
        if (d == 0) return "0";
        // The shortest digits that round-trip (Number::toString step 5), then ECMAScript's layout.
        final BigDecimal bd = shortest(Math.abs(d));
        final String digits = bd.unscaledValue().toString(); // k significant digits
        final int k = digits.length();
        final int n = k - bd.scale(); // value = 0.digits * 10^n
        final StringBuilder b = new StringBuilder();
        if (d < 0) b.append('-');
        if (k <= n && n <= 21)
        {
            b.append(digits);
            for (int z = 0; z < n - k; z++) b.append('0');
        } else if (0 < n && n <= 21)
        {
            b.append(digits, 0, n).append('.').append(digits, n, k);
        } else if (-6 < n && n <= 0)
        {
            b.append("0.");
            for (int z = 0; z < -n; z++) b.append('0');
            b.append(digits);
        } else
        {
            final int e = n - 1;
            b.append(digits.charAt(0));
            if (k > 1) b.append('.').append(digits, 1, k);
            b.append('e').append(e >= 0 ? "+" : "-").append(Math.abs(e));
        }
        return b.toString();
    }

    /**
     * The fewest significant digits that read back as {@code d}, rounded to the nearest (Double.toString isn't
     * always shortest on Java 17, e.g. 4.9E-324 for JavaScript's 5e-324).
     */
    private static BigDecimal shortest(double d)
    {
        final BigDecimal toString = new BigDecimal(Double.toString(d)).stripTrailingZeros();
        final int k = toString.precision();
        if (k == 1) return toString;
        final BigDecimal exact = new BigDecimal(d);
        for (int p = 1; p < k; p++)
        {
            final BigDecimal r = exact.round(new MathContext(p, RoundingMode.HALF_EVEN));
            if (r.doubleValue() == d) return r.stripTrailingZeros();
        }
        return toString;
    }

    private static void write(StringBuilder b, Object v, int depth)
    {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("nested deeper than " + MAX_DEPTH);
        if (v == null) b.append("null");
        else if (v instanceof String s) b.append(Js.string(s));
        else if (v instanceof Boolean bool) b.append(bool ? "true" : "false");
        else if (v instanceof Number num) b.append(number(num.doubleValue()));
        else if (v instanceof Raw raw) b.append(raw.text);
        else if (v instanceof Obj o) b.append(o.text());
        else if (v instanceof Map<?, ?> m)
        {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet())
            {
                if (!(e.getKey() instanceof String key)) throw new IllegalArgumentException("non-string key: " + e.getKey());
                if (!first) b.append(',');
                first = false;
                b.append(Js.string(key)).append(':');
                write(b, e.getValue(), depth + 1);
            }
            b.append('}');
        } else if (v instanceof Iterable<?> it)
        {
            b.append('[');
            boolean first = true;
            for (Object o : it)
            {
                if (!first) b.append(',');
                first = false;
                write(b, o, depth + 1);
            }
            b.append(']');
        } else throw new IllegalArgumentException("can't encode " + v.getClass().getName());
    }

    /**
     * JSON text that is already canonical, embedded as is by {@link #encode} and {@link Obj}. Only made from text
     * this codec produced ({@link #raw} re-encodes anything else), so it can't smuggle unescaped text in.
     */
    public static final class Raw
    {
        final String text;

        private Raw(String text)
        {
            this.text = text;
        }

        @Override
        public String toString()
        {
            return text;
        }
    }

    /** {@code text} as an embeddable value, made canonical first (so it is strict JSON and script-safe). */
    public static Raw raw(String text)
    {
        return new Raw(canonical(text));
    }

    /**
     * Builds one JSON object, field by field, with the payload rules of spec/behavior/takx.md BHV-TX-02: a
     * {@code T | null} field is always present ({@link #nullable}), an optional field is omitted when it has no value
     * ({@link #optional}), a required number takes its default when not finite ({@link #number(String, double,
     * double)}). Keys keep insertion order. Not thread-safe; build and encode on one thread.
     */
    public static final class Obj
    {
        private final Map<String, Object> fields = new LinkedHashMap<>();

        /** A required string: {@code null} becomes {@code ""} (BHV-TX-02). */
        public Obj string(String key, String value)
        {
            fields.put(key, value == null ? "" : value);
            return this;
        }

        /** A {@code string | null} field: always present. */
        public Obj nullableString(String key, String value)
        {
            fields.put(key, value);
            return this;
        }

        /** An optional string ({@code key?: string}): omitted when {@code null}. */
        public Obj optionalString(String key, String value)
        {
            if (value != null) fields.put(key, value);
            return this;
        }

        /** A required number: {@code fallback} when {@code value} isn't finite. */
        public Obj number(String key, double value, double fallback)
        {
            fields.put(key, Double.isFinite(value) ? value : fallback);
            return this;
        }

        /** A {@code number | null} field: always present, {@code null} when absent or not finite. */
        public Obj nullable(String key, Double value)
        {
            fields.put(key, value != null && Double.isFinite(value) ? value : null);
            return this;
        }

        /** An optional number ({@code key?: number}): omitted when absent or not finite. */
        public Obj optional(String key, Double value)
        {
            if (value != null && Double.isFinite(value)) fields.put(key, value);
            return this;
        }

        public Obj bool(String key, boolean value)
        {
            fields.put(key, value);
            return this;
        }

        /** Any encodable value ({@code null} writes {@code null}): lists, maps, nested {@link Obj}, {@link Raw}. */
        public Obj value(String key, Object value)
        {
            fields.put(key, value);
            return this;
        }

        /** The fields so far, read-only. */
        public Map<String, Object> fields()
        {
            return Collections.unmodifiableMap(fields);
        }

        /** The object's canonical JSON text. */
        public String text()
        {
            return encode(fields);
        }

        @Override
        public String toString()
        {
            return text();
        }
    }

    /** A new, empty {@link Obj}. */
    public static Obj obj()
    {
        return new Obj();
    }
}
