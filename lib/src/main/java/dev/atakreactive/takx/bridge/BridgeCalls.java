package dev.atakreactive.takx.bridge;

import javax.swing.SwingUtilities;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * How every domain method runs, per the write contract (docs/decisions/0000-write-contract-sync.md, spec
 * BHV-TX-04/05). Domain methods are called by WebKit on the JavaFX thread and use exactly one of these:
 * <ul>
 * <li>{@link #read}: runs TAKX calls on the EDT and waits for the answer with a timeout ({@link EdtCall}); on a
 * timeout or an exception it returns the method's failure value.</li>
 * <li>{@link #write}: validates on the JavaFX thread, decides the return value, then queues the change to the EDT
 * and returns at once. A uid or {@code 'true'} means accepted, not applied.</li>
 * <li>{@link #guardedWrite}: a write whose answer reports a lookup ({@code 'false'} = no such target, or not this
 * plugin's). The target is resolved and checked with a read hop for the answer, and the queued task resolves and
 * checks it <b>again</b> and acts in that same EDT task, so another plugin's write or a delete-and-recreate between
 * the call and the task can't be acted on (BHV-TX-11).</li>
 * <li>{@link #run}: a {@code void} method; invalid input is a logged no-op.</li>
 * </ul>
 * All queued work goes through {@link SwingUtilities#invokeLater}, the queue {@link EdtCall#read} also uses, so a
 * read made after a write sees it (read-your-writes, BHV-HI-26). Nothing here makes the EDT wait on the JavaFX
 * thread. No exception reaches the page: everything is caught, logged and turned into the failure value; exceptions
 * in queued EDT work are logged and change nothing already returned.
 */
final class BridgeCalls
{
    /** A method's input is invalid: the method returns its failure value. Thrown by validation on the JavaFX thread. */
    static final class InvalidInput extends RuntimeException
    {
        InvalidInput(String message)
        {
            super(message, null, false, false);
        }
    }

    /** Work for the EDT. */
    @FunctionalInterface
    interface EdtTask
    {
        void run() throws Exception;
    }

    /** A read's body, run on the EDT. */
    @FunctionalInterface
    interface EdtRead<T>
    {
        T read() throws Exception;
    }

    /** A write's body, run on the JavaFX thread: validate, then say what to return and what to queue. */
    @FunctionalInterface
    interface WriteBody
    {
        Write decide() throws Exception;
    }

    /** A void method's body, run on the JavaFX thread. */
    @FunctionalInterface
    interface VoidBody
    {
        void run() throws Exception;
    }

    /** A write's outcome: the string the page gets and, if accepted, the EDT task to queue. */
    static final class Write
    {
        final String result;
        final EdtTask task;

        private Write(String result, EdtTask task)
        {
            this.result = Objects.requireNonNull(result, "result");
            this.task = task;
        }

        /** Accepted: returns {@code 'true'} and queues {@code task}. */
        static Write accepted(EdtTask task)
        {
            return new Write("true", Objects.requireNonNull(task, "task"));
        }

        /** Accepted with another answer (a create's uid): returns {@code result} and queues {@code task}. */
        static Write accepted(String result, EdtTask task)
        {
            return new Write(result, Objects.requireNonNull(task, "task"));
        }

        /** Refused: returns {@code result} (the failure value or a named error string) and queues nothing. */
        static Write refused(String result)
        {
            return new Write(result, null);
        }
    }

    private final long readTimeoutMs;

    BridgeCalls()
    {
        this(EdtCall.DEFAULT_TIMEOUT_MS);
    }

    BridgeCalls(long readTimeoutMs)
    {
        this.readTimeoutMs = readTimeoutMs;
    }

    /**
     * A read: runs {@code read} on the EDT and waits at most the read timeout. Returns {@code failure} on a timeout,
     * an exception, or a null result (a read never returns Java null to the page, BHV-TX-01).
     */
    <T> T read(String method, EdtRead<T> read, T failure)
    {
        try
        {
            final T v = EdtCall.read(read::read, readTimeoutMs);
            return v != null ? v : failure;
        } catch (EdtCall.TimeoutError e)
        {
            TakxBridge.log.warn("[takx-reactive] {}: {}; returning {}", method, e.getMessage(), failure);
            return failure;
        } catch (RuntimeException | Error e)
        {
            if (e instanceof VirtualMachineError vme) throw vme;
            TakxBridge.log.warn("[takx-reactive] {} failed; returning {}", method, failure, e);
            return failure;
        }
    }

    /**
     * A write: {@code body} validates on the calling (JavaFX) thread and decides. An {@link InvalidInput} or any
     * other exception there returns {@code failure}. An accepted write's task is queued to the EDT.
     */
    String write(String method, String failure, WriteBody body)
    {
        final Write w;
        try
        {
            w = body.decide();
        } catch (InvalidInput e)
        {
            TakxBridge.log.debug("[takx-reactive] {}: invalid input ({}); returning {}", method, e.getMessage(), failure);
            return failure;
        } catch (Exception | Error e)
        {
            if (e instanceof VirtualMachineError vme) throw vme;
            TakxBridge.log.warn("[takx-reactive] {} failed; returning {}", method, failure, e);
            return failure;
        }
        if (w == null) return failure;
        if (w.task != null) queue(method, w.task);
        return w.result;
    }

    /**
     * A write on an existing target that answers {@code 'false'} when the target is missing or not allowed (for
     * example not owned by this plugin, {@link Ownership#ownedBy}). {@code validate} checks the arguments first on
     * the JavaFX thread ({@link InvalidInput} → {@code 'false'}). Then a read hop resolves the target and applies
     * {@code allowed}; if it fails, {@code 'false'}. Otherwise the change is queued, and the queued task resolves the
     * target again, re-applies {@code allowed} and calls {@code act}, all in that one EDT task; if the target is gone
     * or no longer allowed by then, the change is a logged no-op. Returns {@code 'true'}.
     */
    <T> String guardedWrite(String method, VoidBody validate, EdtRead<T> resolve, Predicate<T> allowed, Act<T> act)
    {
        try
        {
            if (validate != null) validate.run();
        } catch (InvalidInput e)
        {
            TakxBridge.log.debug("[takx-reactive] {}: invalid input ({}); returning false", method, e.getMessage());
            return "false";
        } catch (Exception | Error e)
        {
            if (e instanceof VirtualMachineError vme) throw vme;
            TakxBridge.log.warn("[takx-reactive] {} failed; returning false", method, e);
            return "false";
        }
        final Boolean ok = read(method, () -> {
            final T target = resolve.read();
            return target != null && allowed.test(target);
        }, Boolean.FALSE);
        if (!ok) return "false";
        queue(method, new GuardedTask<>(method, resolve, allowed, act));
        return "true";
    }

    /** What a {@link #guardedWrite} does to its target, on the EDT. */
    @FunctionalInterface
    interface Act<T>
    {
        void apply(T target) throws Exception;
    }

    /** {@link #guardedWrite}'s queued task: resolve, check and act in one EDT task. A named class (Jandex). */
    static final class GuardedTask<T> implements EdtTask
    {
        private final String method;
        private final EdtRead<T> resolve;
        private final Predicate<T> allowed;
        private final Act<T> act;

        GuardedTask(String method, EdtRead<T> resolve, Predicate<T> allowed, Act<T> act)
        {
            this.method = method;
            this.resolve = resolve;
            this.allowed = allowed;
            this.act = act;
        }

        @Override
        public void run() throws Exception
        {
            final T target = resolve.read();
            if (target == null || !allowed.test(target))
            {
                TakxBridge.log.info("[takx-reactive] {}: the target changed before the write ran; nothing done", method);
                return;
            }
            act.apply(target);
        }
    }

    /** A {@code void} method: runs {@code body} on the calling thread; anything it throws is logged, never rethrown. */
    void run(String method, VoidBody body)
    {
        try
        {
            body.run();
        } catch (InvalidInput e)
        {
            TakxBridge.log.debug("[takx-reactive] {}: invalid input ({}); ignored", method, e.getMessage());
        } catch (Exception | Error e)
        {
            if (e instanceof VirtualMachineError vme) throw vme;
            TakxBridge.log.warn("[takx-reactive] {} failed", method, e);
        }
    }

    /** Queues {@code task} to the EDT (FIFO with reads). Exceptions in it are logged. Any thread; never waits. */
    void queue(String method, EdtTask task)
    {
        SwingUtilities.invokeLater(new QueuedTask(method, task));
    }

    /** A queued EDT task that logs what it throws. A named class (Jandex). */
    static final class QueuedTask implements Runnable
    {
        private final String method;
        private final EdtTask task;

        QueuedTask(String method, EdtTask task)
        {
            this.method = method;
            this.task = task;
        }

        @Override
        public void run()
        {
            try
            {
                task.run();
            } catch (Exception | Error e)
            {
                if (e instanceof VirtualMachineError vme) throw vme;
                TakxBridge.log.warn("[takx-reactive] {}: queued EDT work failed", method, e);
            }
        }
    }
}
