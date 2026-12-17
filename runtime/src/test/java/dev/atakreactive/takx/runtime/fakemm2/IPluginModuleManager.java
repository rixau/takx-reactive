package dev.atakreactive.takx.runtime.fakemm2;

import java.util.List;
import java.util.Optional;

/** A module manager interface that lacks loadPluginJars: TAKX's internals "moved" (#229). */
public interface IPluginModuleManager
{
    List<Object> getAllKnownDeployments();

    Optional<Object> findDeploymentForClassLoader(ClassLoader loader);
}
