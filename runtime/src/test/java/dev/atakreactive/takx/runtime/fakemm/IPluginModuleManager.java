package dev.atakreactive.takx.runtime.fakemm;

import java.io.File;
import java.util.List;
import java.util.Optional;

/** A stand-in for TAKX's plugin module manager interface, for TakxModuleManagerTest (#229). */
public interface IPluginModuleManager
{
    void loadPluginJars(List<File> jars);

    List<Deployment> getAllKnownDeployments();

    Optional<Deployment> findDeploymentForClassLoader(ClassLoader loader);
}
