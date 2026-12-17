package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The Java -> JS event encoding. ReactivePanelFxTest and EventChannelFxTest run these scripts in a real WebView. */
class BridgeInjectorTest
{
    /** The channel script (#185) around the name and data expressions. */
    private static String script(String nameLiteral, String data)
    {
        return "(function(n,d){var w=window;w.dispatchEvent(new CustomEvent(\"takx:\"+n,{detail:d}));"
                + "var b=w.__atakBridge;if(b&&typeof b.emit==='function'&&b._takxShim!==true){w.__takxDelivering=true;"
                + "try{b.emit(n,d);}finally{delete w.__takxDelivering;}}})("
                + nameLiteral + "," + data + ")";
    }

    @Test
    void jsonIsPassedAsAStringAndParsedByThePage()
    {
        assertEquals(script("\"mapClick\"", "JSON.parse(\"{\\\"lat\\\":1.5}\")"),
                BridgeInjector.emitScript("mapClick", "{\"lat\":1.5}"));
    }

    @Test
    void nullDataSendsNull()
    {
        assertEquals(script("\"e\"", "null"), BridgeInjector.emitScript("e", null));
    }

    @Test
    void neitherTheNameNorTheDataCanBreakOutOfTheirLiterals()
    {
        final String s = BridgeInjector.emitScript("a\")+alert(1)//", "1);alert(1)//");
        assertEquals(script("\"a\\\")+alert(1)//\"", "JSON.parse(\"1);alert(1)//\")"), s);
        // Line terminators that end a JS string literal, and </script>.
        assertEquals(script("\"e\"", "JSON.parse(\"\\\"\\u2028\\u003c/script\\u003e\\\"\")"),
                BridgeInjector.emitScript("e", "\" </script>\""));
    }

    @Test
    void eventNameIsRequired()
    {
        assertThrows(NullPointerException.class, () -> BridgeInjector.emitScript(null, "{}"));
        assertThrows(IllegalArgumentException.class, () -> BridgeInjector.emitScript("", "{}"));
    }
}
