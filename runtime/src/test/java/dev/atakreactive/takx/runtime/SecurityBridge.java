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
