package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The Java -> JS event encoding. ReactivePanelFxTest runs these scripts in a real WebView. */
class BridgeInjectorTest
{
    @Test
    void jsonIsPassedAsAStringAndParsedByThePage()
    {
        assertEquals("window.__atakBridge && window.__atakBridge.emit(\"mapClick\",JSON.parse(\"{\\\"lat\\\":1.5}\"))",
                BridgeInjector.emitScript("mapClick", "{\"lat\":1.5}"));
    }

    @Test
    void nullDataSendsNull()
    {
        assertEquals("window.__atakBridge && window.__atakBridge.emit(\"e\",null)", BridgeInjector.emitScript("e", null));
    }

    @Test
    void neitherTheNameNorTheDataCanBreakOutOfTheirLiterals()
    {
        final String s = BridgeInjector.emitScript("a\")+alert(1)//", "1);alert(1)//");
        assertEquals("window.__atakBridge && window.__atakBridge.emit(\"a\\\")+alert(1)//\",JSON.parse(\"1);alert(1)//\"))", s);
        // Line terminators that end a JS string literal, and </script>.
        assertEquals("window.__atakBridge && window.__atakBridge.emit(\"e\",JSON.parse(\"\\\"\\u2028\\u003c/script\\u003e\\\"\"))",
                BridgeInjector.emitScript("e", "\" </script>\""));
    }

    @Test
    void eventNameIsRequired()
    {
        assertThrows(NullPointerException.class, () -> BridgeInjector.emitScript(null, "{}"));
        assertThrows(IllegalArgumentException.class, () -> BridgeInjector.emitScript("", "{}"));
    }
}
