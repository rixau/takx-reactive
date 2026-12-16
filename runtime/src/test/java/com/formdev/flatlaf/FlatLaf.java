package com.formdev.flatlaf;

import javax.swing.plaf.metal.MetalLookAndFeel;

/**
 * Test stand-in for FlatLaf's base look and feel class (#155): the runtime finds FlatLaf by this class name in the
 * look and feel's class hierarchy and reads {@link com.formdev.flatlaf.util.UIScale} through its class loader. The
 * runtime has no FlatLaf dependency, so the real one isn't on the test classpath.
 */
public abstract class FlatLaf extends MetalLookAndFeel
{
}
