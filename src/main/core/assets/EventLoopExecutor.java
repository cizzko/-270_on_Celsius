package core.assets;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

public interface EventLoopExecutor extends Executor {

    boolean isExecutorThread();

    CompletableFuture<Void> submit(Runnable action);

    <T> CompletableFuture<T> submit(Callable<? extends T> action);

    /// Submits the task and blocks until it completes on the executor thread.
    /// When already on the executor thread, runs the task inline.
    void submitAndWait(Runnable action);

    /// Submits the task and blocks until it completes on the executor thread, returning its result.
    /// When already on the executor thread, runs the task inline.
    <T> T submitAndWait(Callable<? extends T> action);
}
