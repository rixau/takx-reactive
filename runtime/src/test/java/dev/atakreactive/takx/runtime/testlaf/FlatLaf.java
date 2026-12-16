package dev.atakreactive.takx.runtime.testlaf;

import javax.swing.plaf.metal.MetalLookAndFeel;

/**
 * Test stand-in for FlatLaf's base look and feel class (#155): the runtime finds FlatLaf by this simple class name in
 * the look and feel's class hierarchy and reads {@code util.UIScale} next to it through its class loader. The runtime
 * has no FlatLaf dependency, so the real one isn't on the test classpath.
 */
public abstract class FlatLaf extends MetalLookAndFeel
{
}
