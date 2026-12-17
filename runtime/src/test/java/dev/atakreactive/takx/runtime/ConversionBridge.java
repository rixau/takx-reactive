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

    public String echoString(String v) { return d(v); }
    public String echoInt(int v) { return d(v); }
    public String echoLong(long v) { return d(v); }
    public String echoDouble(double v) { return d(v); }
    public String echoFloat(float v) { return d(v); }
    public String echoBoolean(boolean v) { return d(v); }
    public String echoBoxedInt(Integer v) { return d(v); }
    public String echoBoxedLong(Long v) { return d(v); }
    public String echoBoxedDouble(Double v) { return d(v); }
    public String echoBoxedBoolean(Boolean v) { return d(v); }
    public String echoObject(Object v) { return v instanceof netscape.javascript.JSObject ? "JSObject" : d(v); }
    public String echoShort(short v) { return d(v); }
    public String echoByte(byte v) { return d(v); }
    public String echoChar(char v) { return d((int) v); }
    public String echoBoxedFloat(Float v) { return d(v); }
    public String echoBoxedShort(Short v) { return d(v); }
    public String echoBoxedByte(Byte v) { return d(v); }
    public String echoBoxedChar(Character v) { return v == null ? d(null) : "Character:" + (int) v.charValue(); }
    public String echoNumber(Number v) { return d(v); }
    public String echoJSObject(netscape.javascript.JSObject v) { return v == null ? d(null) : "JSObject"; }
    public String two(String a, String b) { return d(a) + "," + d(b); }

    public String retString() { return "s"; }
    public String retEmpty() { return ""; }
    public String retNullString() { return null; }
    public int retInt() { return 42; }
    public long retLong() { return 1L << 40; }
    public double retDouble() { return 2.5; }
    public boolean retBoolean() { return true; }
    public Integer retBoxedInt() { return 7; }
    public Integer retBoxedNull() { return null; }
    public void retVoid() { }
    public String retUnicode() { return "\u00e9\u2713\"'\\</script>"; }

    public char retChar() { return 'A'; }
    public float retFloat() { return 1.25f; }
    public short retShort() { return (short) 300; }
    public byte retByte() { return (byte) -5; }
    public Long retBoxedLong() { return 1L << 41; }
    public Double retBoxedDouble() { return 0.5; }
    public Boolean retBoxedBoolean() { return Boolean.FALSE; }
    public Object retObjectString() { return "o"; }
    public float retFloatNaN() { return Float.NaN; }
    public netscape.javascript.JSObject retJSObjectEcho(netscape.javascript.JSObject o) { return o; }

    public String boom() { throw new IllegalStateException("boom"); }
    public String boomChecked() throws Exception { throw new java.io.IOException("checked boom"); }
    public String boomNullMessage() { throw new UnsupportedOperationException(); }
}
