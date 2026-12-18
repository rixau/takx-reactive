package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.inject.Inject;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Task;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.specs.Spec;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;

/** The web build: {@code webInstall}, {@code webBuild} and {@code checkWebBundle}. npm runs only in {@code webDir}. */
public final class WebTasks
{
    private WebTasks()
    {
    }

    /**
     * npm, found on the build's PATH. A Gradle daemon started from another shell would otherwise look the command up
     * on the PATH it was started with, not the one of the build it runs.
     */
    static String npm()
    {
        String name = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows") ? "npm.cmd" : "npm";
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (dir.isEmpty()) continue;
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        }
        return name;
    }

    /** An {@code onlyIf} on a boolean provider (a class, not a lambda, so the configuration cache can store it). */
    static final class When implements Spec<Task>
    {
        private final Provider<Boolean> condition;

        When(Provider<Boolean> condition)
        {
            this.condition = condition;
        }

        @Override
        public boolean isSatisfiedBy(Task task)
        {
            return condition.get();
        }
    }

    /** {@code node_modules} is missing in the web directory. */
    static final class NoNodeModules implements Spec<Task>
    {
        private final DirectoryProperty webDir;

        NoNodeModules(DirectoryProperty webDir)
        {
            this.webDir = webDir;
        }

        @Override
        public boolean isSatisfiedBy(Task task)
        {
            return !new File(webDir.get().getAsFile(), "node_modules").isDirectory();
        }
    }

    /** npm ci (npm install without a lockfile) only when node_modules is missing, so rebuilds stay fast. */
    public abstract static class WebInstall extends DefaultTask
    {
        @Internal
        public abstract DirectoryProperty getWebDir();

        @Inject
        protected abstract ExecOperations getExecOperations();

        @TaskAction
        public void install()
        {
            File dir = getWebDir().get().getAsFile();
            String verb = new File(dir, "package-lock.json").isFile() ? "ci" : "install";
            getExecOperations().exec(spec -> {
                spec.setWorkingDir(dir);
                spec.commandLine(npm(), verb, "--no-audit", "--no-fund");
            });
        }
    }

    /** npm run build in the web directory. Declared inputs and outputs: an unchanged web app is up to date. */
    public abstract static class WebBuild extends DefaultTask
    {
        @Internal
        public abstract DirectoryProperty getWebDir();

        @InputFiles
        @PathSensitive(PathSensitivity.RELATIVE)
        public abstract ConfigurableFileCollection getWeb();

        @OutputDirectory
        public abstract DirectoryProperty getWebDist();

        @Inject
        protected abstract ExecOperations getExecOperations();

        @TaskAction
        public void build()
        {
            File dir = getWebDir().get().getAsFile();
            getExecOperations().exec(spec -> {
                spec.setWorkingDir(dir);
                spec.commandLine(npm(), "run", "build");
            });
        }
    }

    /** The release bundle check: a jar without the page installs fine and shows a blank panel. */
    public abstract static class CheckWebBundle extends DefaultTask
    {
        private static final Pattern ROOT_ABSOLUTE = Pattern.compile("(?i)\\b(?:src|href)\\s*=\\s*[\"']?(/[^\"'\\s>]*)");

        @Internal
        public abstract DirectoryProperty getWebDist();

        @Input
        public abstract Property<Boolean> getBuildWeb();

        /** The web directory as the messages name it (relative to the project, as configured). */
        @Input
        public abstract Property<String> getWebDirLabel();

        @Input
        public abstract Property<String> getWebDistLabel();

        /** webDist as seen from webDir ("dist" in the scaffold): where vite.config.ts must write. */
        @Input
        public abstract Property<String> getWebDistFromWebDir();

        @TaskAction
        public void check() throws IOException
        {
            String web = getWebDirLabel().get();
            String dist = getWebDistLabel().get();
            File index = new File(getWebDist().get().getAsFile(), "index.html");
            if (!index.isFile()) {
                throw new GradleException(getBuildWeb().get()
                    ? dist + "/index.html is missing: the web build produced no bundle. Check the webBuild output "
                        + "(npm run build in " + web + "/) and that " + web + "/vite.config.ts writes to "
                        + getWebDistFromWebDir().get() + "/."
                    : dist + "/index.html is missing, and takxReactive.buildWeb=false skips the web build: build " + web
                        + "/ (cd " + web + " && npm ci && npm run build) and commit " + dist
                        + ", or set takxReactive.buildWeb=true.");
            }
            String html = new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8);
            List<String> bad = new ArrayList<>();
            Matcher m = ROOT_ABSOLUTE.matcher(html);
            while (m.find()) bad.add(m.group(1));
            if (!bad.isEmpty()) {
                throw new GradleException(dist + "/index.html loads root-absolute URLs " + bad.subList(0, Math.min(5, bad.size()))
                    + ": the runtime serves the page under a session-token path, so they would get 403. Set base: './' in "
                    + web + "/vite.config.ts and rebuild " + web + "/.");
            }
        }
    }
}
