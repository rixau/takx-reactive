package dev.atakreactive.takx.runtime.fakemm;

import java.io.File;

/** A stand-in for TAKX's plugin deployment: only the jar it was deployed from. */
public final class Deployment
{
    private final File jar;

    public Deployment(File jar)
    {
        this.jar = jar;
    }

    public File getJarPhysicalFile()
    {
        return jar;
    }
}
