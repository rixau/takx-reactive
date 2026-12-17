package dev.atakreactive.takx.runtime.fakemm3;

import java.io.File;
import java.util.List;
import java.util.Optional;

/** A second valid module manager interface: two candidates must not be guessed between (#229). */
public interface IPluginModuleManager
{
    void loadPluginJars(List<File> jars);

    List<Object> getAllKnownDeployments();

    Optional<Object> findDeploymentForClassLoader(ClassLoader loader);
}
