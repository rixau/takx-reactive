package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsTest
{
    @Test
    void escapes()
    {
        assertEquals("\"plain\"", Js.string("plain"));
        assertEquals("\"a\\\"b\\\\c\\nd\"", Js.string("a\"b\\c\nd"));
        assertEquals("\"\\u003c/script\\u003e\"", Js.string("</script>"));
        assertEquals("\"\\u2028\\u2029\"", Js.string("\u2028\u2029"));
        assertEquals("\"\\u0001\"", Js.string("\u0001"));
        assertEquals("null", Js.string(null));
    }
}
