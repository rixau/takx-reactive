package dev.atakreactive.takx.runtime;

/**
 * ConversionFxTest's custom bridge (#187): one method per argument and return type the core bridge and the example's
 * custom bridges use, so the page's view of each conversion can be compared with 0.1's direct exposure.
 */
public class ConversionBridge
{
    private static String d(Object o)
    {
        return o == null ? "<null>" : o.getClass().getSimpleName() + ":" + o;
    }

    @BridgeMethod
    public String echoString(String v) { return d(v); }
    @BridgeMethod
    public String echoInt(int v) { return d(v); }
    @BridgeMethod
    public String echoLong(long v) { return d(v); }
    @BridgeMethod
    public String echoDouble(double v) { return d(v); }
    @BridgeMethod
    public String echoFloat(float v) { return d(v); }
    @BridgeMethod
    public String echoBoolean(boolean v) { return d(v); }
    @BridgeMethod
    public String echoBoxedInt(Integer v) { return d(v); }
    @BridgeMethod
    public String echoBoxedLong(Long v) { return d(v); }
    @BridgeMethod
    public String echoBoxedDouble(Double v) { return d(v); }
    @BridgeMethod
    public String echoBoxedBoolean(Boolean v) { return d(v); }
    @BridgeMethod
    public String echoObject(Object v) { return v instanceof netscape.javascript.JSObject ? "JSObject" : d(v); }
    @BridgeMethod
    public String echoShort(short v) { return d(v); }
    @BridgeMethod
    public String echoByte(byte v) { return d(v); }
    @BridgeMethod
    public String echoChar(char v) { return d((int) v); }
    @BridgeMethod
    public String echoBoxedFloat(Float v) { return d(v); }
    @BridgeMethod
    public String echoBoxedShort(Short v) { return d(v); }
    @BridgeMethod
    public String echoBoxedByte(Byte v) { return d(v); }
    @BridgeMethod
    public String echoBoxedChar(Character v) { return v == null ? d(null) : "Character:" + (int) v.charValue(); }
    @BridgeMethod
    public String echoNumber(Number v) { return d(v); }
    @BridgeMethod
    public String echoJSObject(netscape.javascript.JSObject v) { return v == null ? d(null) : "JSObject"; }
    @BridgeMethod
    public String two(String a, String b) { return d(a) + "," + d(b); }

    @BridgeMethod
    public String retString() { return "s"; }
    @BridgeMethod
    public String retEmpty() { return ""; }
    @BridgeMethod
    public String retNullString() { return null; }
    @BridgeMethod
    public int retInt() { return 42; }
    @BridgeMethod
    public long retLong() { return 1L << 40; }
    @BridgeMethod
    public double retDouble() { return 2.5; }
    @BridgeMethod
    public boolean retBoolean() { return true; }
    @BridgeMethod
    public Integer retBoxedInt() { return 7; }
    @BridgeMethod
    public Integer retBoxedNull() { return null; }
    @BridgeMethod
    public void retVoid() { }
    @BridgeMethod
    public String retUnicode() { return "\u00e9\u2713\"'\\</script>"; }

    @BridgeMethod
    public char retChar() { return 'A'; }
    @BridgeMethod
    public float retFloat() { return 1.25f; }
    @BridgeMethod
    public short retShort() { return (short) 300; }
    @BridgeMethod
    public byte retByte() { return (byte) -5; }
    @BridgeMethod
    public Long retBoxedLong() { return 1L << 41; }
    @BridgeMethod
    public Double retBoxedDouble() { return 0.5; }
    @BridgeMethod
    public Boolean retBoxedBoolean() { return Boolean.FALSE; }
    @BridgeMethod
    public Object retObjectString() { return "o"; }
    @BridgeMethod
    public float retFloatNaN() { return Float.NaN; }
    @BridgeMethod
    public netscape.javascript.JSObject retJSObjectEcho(netscape.javascript.JSObject o) { return o; }

    @BridgeMethod
    public String boom() { throw new IllegalStateException("boom"); }
    @BridgeMethod
    public String boomChecked() throws Exception { throw new java.io.IOException("checked boom"); }
    @BridgeMethod
    public String boomNullMessage() { throw new UnsupportedOperationException(); }
}
