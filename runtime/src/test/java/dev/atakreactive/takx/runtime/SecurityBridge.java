package dev.atakreactive.takx.runtime;

import java.util.ArrayList;

/**
 * A custom bridge with every kind of public member (#187): only the marked methods may be callable from the page.
 * Every unmarked method counts a call in {@link #forbidden}, which must stay 0.
 */
public class SecurityBridge extends SecurityBase implements SecuritySurface
{
    public static String staticField = "static";
    public final String finalField = "final";

    @BridgeMethod
    public String ok(String s)
    {
        return "ok:" + s;
    }

    public String secret()
    {
        forbidden.incrementAndGet();
        return "secret";
    }

    public static String staticMethod()
    {
        return "static";
    }

    @Override
    public String fromInterface()
    {
        return "interface";
    }

    @Override
    public String overridden()
    {
        return "sub";
    }

    @BridgeMethod
    public Object javaObject()
    {
        return new ArrayList<>(java.util.List.of("live"));
    }

    @BridgeMethod
    public Number bigNumber()
    {
        return new java.math.BigDecimal("1.5");
    }

    /** Twelve arguments (review of #223): index 11 undefined must not flag index 1. */
    @BridgeMethod
    public String twelve(Object a0, Object a1, Object a2, Object a3, Object a4, Object a5, Object a6, Object a7,
                         Object a8, Object a9, Object a10, Object a11)
    {
        final StringBuilder b = new StringBuilder();
        for (Object o : new Object[] {a0, a1, a2, a3, a4, a5, a6, a7, a8, a9, a10, a11})
        {
            b.append(b.length() == 0 ? "" : ",").append(o == null ? "null" : o.getClass().getSimpleName() + ":" + o);
        }
        return b.toString();
    }

    @BridgeMethod
    public String boom()
    {
        throw new IllegalStateException("boom from java");
    }

    @Override
    public String toString()
    {
        forbidden.incrementAndGet();
        return "SecurityBridge.toString";
    }

    @Override
    public int hashCode()
    {
        forbidden.incrementAndGet();
        return 1;
    }

    @Override
    public boolean equals(Object o)
    {
        forbidden.incrementAndGet();
        return o == this;
    }
}
