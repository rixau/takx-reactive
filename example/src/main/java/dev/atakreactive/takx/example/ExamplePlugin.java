package dev.atakreactive.takx.example;

import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.ui.IUISpaceManager;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Placeholder example plugin. #6 and #11 make it dock a ReactivePanel showing
 * the bundled web/ page; for now it only proves the plugin compiles and
 * packages against TAKX 5.8.
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = "dev.atakreactive.takx.example",
                type = "takx-reactive Example",
                version = ExampleBuildInfo.VERSION,
                iconPath = "icons/example.png",
                minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(
                name = "takx-reactive Example",
                description = "Example React panel for takx-reactive",
                longDescription = "Example plugin for takx-reactive: a React UI in a docked TAKX panel."))
public class ExamplePlugin extends AAppPlugin
{
    private static final Logger log = LoggerFactory.getLogger("takx-reactive-example");

    private final IUISpaceManager uiSpaceManager;

    @Inject
    public ExamplePlugin(IUISpaceManager uiSpaceManager)
    {
        this.uiSpaceManager = uiSpaceManager;
    }

    @Override
    public void start()
    {
        log.info("takx-reactive example {} started (ui space manager: {})", ExampleBuildInfo.VERSION,
                uiSpaceManager != null);
    }

    @Override
    public void stop()
    {
        log.info("takx-reactive example stopped");
    }

    @Override
    public void shutdown()
    {
        log.info("takx-reactive example shut down");
    }
}
