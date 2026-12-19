package dev.atakreactive.takx.javafx;

import com.sun.javafx.webkit.Accessor;
import com.sun.webkit.PolicyClient;
import com.sun.webkit.WebPage;
import javafx.application.Platform;
import javafx.scene.web.WebEngine;

import java.lang.reflect.Field;
import java.net.URL;
import java.util.Objects;

/**
 * Puts a runtime copy's {@link NavigationDecider} in WebKit's navigation policy hook (#7, #298, #302). JavaFX has no
 * public "should override URL loading" hook, but its {@code WebPage} asks a {@link PolicyClient} before every
 * navigation, redirect, form submit and new window, in every frame, before any request is sent. {@code WebEngine}
 * leaves that client null (allow everything); the field is private, so it is set reflectively, against the OpenJFX
 * this host bundles. Moved here from the runtime's {@code NavigationLock} so runtime copies use only public JavaFX API.
 * <p>
 * The host keeps nothing: the client lives in the engine's page, so it goes when the WebView does.
 */
final class NavigationHook
{
    private NavigationHook()
    {
    }

    /** FX thread, before the engine's first load. False (logged) if the hook couldn't be set. */
    static boolean install(WebEngine engine, NavigationDecider decider)
    {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(decider, "decider");
        if (!Platform.isFxApplicationThread())
        {
            throw new IllegalStateException("TakxJavaFx.installNavigationPolicy must be called on the JavaFX thread");
        }
        try
        {
            final WebPage page = Accessor.getPageFor(engine);
            final Field f = WebPage.class.getDeclaredField("policyClient");
            f.setAccessible(true);
            final Object previous = f.get(page);
            if (previous != null)
            {
                TakxJavaFx.log.warn("[takx-reactive-javafx] the WebView already had a navigation policy ({}); "
                        + "replacing it", previous instanceof Client ? "the host's" : previous.getClass().getName());
            }
            f.set(page, new Client(page, decider));
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e)
        {
            TakxJavaFx.log.error("[takx-reactive-javafx] could not install the WebView navigation policy on OpenJFX "
                    + "{} ({})", TakxJavaFx.openJfxVersion(), e.toString());
            return false;
        }
    }

    /** WebKit's questions, on the FX thread. */
    static final class Client implements PolicyClient
    {
        private final WebPage page;
        private final NavigationDecider decider;

        Client(WebPage page, NavigationDecider decider)
        {
            this.page = page;
            this.decider = decider;
        }

        private boolean ask(NavigationAction action, URL url, long frame)
        {
            final String s = url == null ? null : url.toExternalForm();
            try
            {
                return decider.permit(action, s, isMainFrame(frame));
            } catch (RuntimeException e)
            {
                TakxJavaFx.log.warn("[takx-reactive-javafx] a navigation decider failed; refusing the {}", action, e);
                return false; // fail closed
            }
        }

        /** True if {@code frame} is the page's main frame, or if that can't be told (fail closed). */
        private boolean isMainFrame(long frame)
        {
            try
            {
                return frame == page.getMainFrame();
            } catch (RuntimeException e)
            {
                return true;
            }
        }

        @Override
        public boolean permitNavigateAction(long frame, URL url)
        {
            return ask(NavigationAction.NAVIGATE, url, frame);
        }

        @Override
        public boolean permitRedirectAction(long frame, URL url)
        {
            return ask(NavigationAction.REDIRECT, url, frame);
        }

        @Override
        public boolean permitAcceptResourceAction(long frame, URL url)
        {
            return true; // what to do with a response the checks above already allowed; nothing new is loaded
        }

        @Override
        public boolean permitSubmitDataAction(long frame, URL url, String method)
        {
            return ask(NavigationAction.SUBMIT, url, frame);
        }

        @Override
        public boolean permitResubmitDataAction(long frame, URL url, String method)
        {
            return ask(NavigationAction.SUBMIT, url, frame);
        }

        @Override
        public boolean permitEnableScriptsAction(long frame, URL url)
        {
            return true;
        }

        @Override
        public boolean permitNewPageAction(long frame, URL url)
        {
            return ask(NavigationAction.NEW_WINDOW, url, frame);
        }

        @Override
        public boolean permitClosePageAction(long frame)
        {
            return true;
        }
    }
}
