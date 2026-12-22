package core.g2d;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import core.util.FrameTimeProfiler;
import core.util.FutureUtil;
import org.jctools.queues.atomic.MpscAtomicArrayQueue;
import org.lwjgl.opengl.GL;

import core.Application;
import core.assets.EventLoopExecutor;
import core.graphic.effects.AirEffects;

import static core.Global.app;
import static core.Window.glfwHandle;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.glClearColor;
import static org.lwjgl.opengl.GL46C.GL_COLOR_BUFFER_BIT;
import static org.lwjgl.opengl.GL46C.glClear;

public final class RenderThread extends Thread implements EventLoopExecutor {
    private static final long OFFER_TIMEOUT_NS = 3_000_000_000L; // 3 секунды на запись задачи
    private static final long TASK_TIMEOUT_NS = 30_000_000_000L; // 30 секунд на выполнение задачи
    private static final long WAIT_POLL_NS = 100_000_000L;       // перерывы между опросами задачи

    private final MpscAtomicArrayQueue<Runnable> tasks = new MpscAtomicArrayQueue<>(128);
    private volatile boolean stopped;

    public RenderThread() {
        super("RenderThread");
    }

    public boolean schedule(Runnable task) {
        if (stopped || isTerminated()) {
            return false;
        }
        return tasks.offer(() -> {
            if (!stopped) {
                task.run();
            }
        });
    }

    private enum OfferResult {
        OK, NOT_STARTED, TERMINATED, INTERRUPTED, TIMEOUT
    }

    private OfferResult offerBlocking(Runnable task) {
        if (stopped || isTerminated()) {
            return OfferResult.TERMINATED;
        }
        long deadline = System.nanoTime() + OFFER_TIMEOUT_NS;
        int spins = 0;
        while (!tasks.offer(task)) {
            if (stopped || isTerminated()) {
                return OfferResult.TERMINATED;
            }
            if (!isAlive()) {
                return OfferResult.NOT_STARTED;
            }
            if (Thread.currentThread().isInterrupted()) {
                return OfferResult.INTERRUPTED;
            }
            if (++spins >= 1000) {
                spins = 0;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return OfferResult.TIMEOUT;
                }
                LockSupport.parkNanos(Math.min(remaining, 100_000L));
            } else {
                Thread.onSpinWait();
            }
        }
        return OfferResult.OK;
    }

    private static RuntimeException offerFailure(OfferResult result) {
        return switch (result) {
            case NOT_STARTED -> new IllegalStateException("RenderThread not started");
            case TERMINATED -> new IllegalStateException("RenderThread terminated");
            case INTERRUPTED -> new IllegalStateException("Interrupted while offering task to RenderThread");
            case TIMEOUT -> new RejectedExecutionException("Timed out waiting for RenderThread task queue");
            case OK -> throw new AssertionError("Unexpected OK offer result");
        };
    }

    private boolean isTerminated() {
        return getState() == Thread.State.TERMINATED;
    }

    private static final class PendingTask<T> {
        private static final int PENDING = 0;
        private static final int RUNNING = 1;
        private static final int CANCELLED = 2;

        final CompletableFuture<T> future = new CompletableFuture<>();
        private final AtomicInteger state = new AtomicInteger(PENDING);

        boolean tryStart() {
            return state.compareAndSet(PENDING, RUNNING);
        }

        void fail(Throwable failure) {
            if (state.compareAndSet(PENDING, CANCELLED)) {
                future.completeExceptionally(failure);
            }
        }

        void cancel() {
            if (state.compareAndSet(PENDING, CANCELLED)) {
                future.cancel(false);
            }
        }
    }

    public boolean isRenderThread() {
        return Thread.currentThread() == this;
    }

    private <T> PendingTask<T> submitTask(Callable<? extends T> action) {
        var task = new PendingTask<T>();
        OfferResult queued = offerBlocking(() -> {
            if (stopped) {
                task.fail(new IllegalStateException("RenderThread terminated"));
                return;
            }
            if (!task.tryStart()) {
                return;
            }
            try {
                task.future.complete(action.call());
            } catch (Throwable t) {
                task.future.completeExceptionally(t);
            }
        });
        if (queued != OfferResult.OK) {
            task.future.completeExceptionally(offerFailure(queued));
        } else if (stopped) {
            task.fail(new IllegalStateException("RenderThread terminated"));
        }
        return task;
    }

    private PendingTask<Void> submitTask(Runnable action) {
        var task = new PendingTask<Void>();
        OfferResult queued = offerBlocking(() -> {
            if (stopped) {
                task.fail(new IllegalStateException("RenderThread terminated"));
                return;
            }
            if (!task.tryStart()) {
                return;
            }
            try {
                action.run();
                task.future.complete(null);
            } catch (Throwable t) {
                task.future.completeExceptionally(t);
            }
        });
        if (queued != OfferResult.OK) {
            task.future.completeExceptionally(offerFailure(queued));
        } else if (stopped) {
            task.fail(new IllegalStateException("RenderThread terminated"));
        }
        return task;
    }

    @Override
    public <T> CompletableFuture<T> submit(Callable<? extends T> action) {
        if (isRenderThread()) {
            try {
                return CompletableFuture.completedFuture(action.call());
            } catch (Throwable t) {
                return CompletableFuture.failedFuture(t);
            }
        }

        if (isTerminated()) {
            return CompletableFuture.failedFuture(new IllegalStateException("RenderThread terminated"));
        }

        return this.<T>submitTask(action).future;
    }

    private void executePendingTasks() {
        var queue = tasks;
        if (!queue.isEmpty()) // в теории гонка, но не важно, гоняем каждый такт
            queue.drain(Runnable::run);
    }

    private volatile int framerate = -1;
    private volatile boolean active = true;
    private long prevSwapTime;
    private long frameCounterTime;
    private int fpsMeasurement;
    private long lastPresentNs;
    private final FrameTimeProfiler frameProfiler = new FrameTimeProfiler(600);
    private volatile float frameP99Ms;
    @SuppressWarnings("unused")
    private int fps; // opaque поскольку это счётчик и порядок эффектов неважен

    public static final VarHandle FPS;
    static {
        try {
            FPS = MethodHandles.lookup()
                    .findVarHandle(RenderThread.class, "fps", int.class)
                    .withInvokeExactBehavior();
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    {
        prevSwapTime = frameCounterTime = System.nanoTime();
    }

    public int fps() { return (int)FPS.getOpaque(this); }

    public float frameP99Ms() { return frameP99Ms; }

    private void updateTime() {
        long now = System.nanoTime();

        if (lastPresentNs != 0L) {
            frameProfiler.addFrameTime((now - lastPresentNs) * 1e-9f);
        }
        lastPresentNs = now;

        if (now - frameCounterTime >= 1_000_000_000L) {
            frameCounterTime = now;

            FPS.setOpaque(this, fpsMeasurement);
            fpsMeasurement = 0;
            frameP99Ms = frameProfiler.p99Ms();
        }

        fpsMeasurement++;
    }

    private void nextFrame() {
        int fr = framerate;
        if (!active && (fr <= 0 || fr > 10)) {
            fr = 10;
        }
        if (fr > 0) {
            double frameTime = 1e9 / fr;
            long elapsedTime = System.nanoTime() - prevSwapTime;

            if (elapsedTime < frameTime) {
                long toWait = (long) (frameTime - elapsedTime);
                long targetTime = System.nanoTime() + toWait;

                while (toWait > 1_500_000L) {
                    long sleepMs = (toWait / 1_000_000L) - 1;
                    if (sleepMs <= 0) break;

                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                    toWait = targetTime - System.nanoTime();
                }

                while (System.nanoTime() < targetTime)
                    Thread.onSpinWait();
            }
            prevSwapTime = System.nanoTime();
        }
    }

    public void run() {
        try {
            runLoop();
        } finally {
            stopped = true;
            executePendingTasks();
        }
    }

    private void runLoop() {
        glfwMakeContextCurrent(glfwHandle);
        GL.createCapabilities(true);

        try {
            MethodHandles.lookup().ensureInitialized(Render.class);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }

        // ААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААААА
        // if (Debug.debugLevel >= 5) {
        //     glEnable(GL_DEBUG_OUTPUT);
        //     Global.app.keep(GLUtil.setupDebugMessageCallback());
        //     Global.app.keep(() -> glDisable(GL_DEBUG_OUTPUT));
        // }

        Render.init();

        glClearColor(206f / 255f, 246f / 255f, 1.0f, 1.0f);

        executePendingTasks();

        var queue = Render.queue();
        var buffer = queue.buffer;
        while (app.isRunning()) {
            executePendingTasks();

            if (buffer.tryConsume()) {
                var next = buffer.peek();
                glClear(GL_COLOR_BUFFER_BIT);
                try {
                    AirEffects.updateGpu();
                } catch (Exception e) {
                    Application.log.error("AirEffects updateGpu failed", e);
                }

                boolean hazeFbo = AirEffects.bind();
                if (hazeFbo) {
                    queue.submitWorld(next);
                    AirEffects.unbind();
                    try {
                        AirEffects.draw();
                    } catch (Exception e) {
                        Application.log.error("AirEffects draw failed with haze", e);
                    }
                    queue.submitGui(next);
                } else {
                    queue.submitCommandList(next);
                    try {
                        AirEffects.draw();
                    } catch (Exception e) {
                        Application.log.error("AirEffects draw failed", e);
                    }
                }
                glfwSwapBuffers(glfwHandle);
                updateTime();
            } else {
                //ага костылим??
                // glfwWaitEventsTimeout(0.001);
            }

            nextFrame();
        }
    }

    public void setFramerate(int framerate) {
        this.framerate = framerate;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public void setVerticalSync(boolean state) {
        submit(() -> {
            if (state) {
                glfwSwapInterval(1);
            } else {
                glfwSwapInterval(0);
            }
        });
    }

    @Override
    public boolean isExecutorThread() {
        return isRenderThread();
    }

    @Override
    public CompletableFuture<Void> submit(Runnable action) {
        if (isRenderThread()) {
            try {
                action.run();
                return CompletableFuture.completedFuture(null);
            } catch (Throwable t) {
                return CompletableFuture.failedFuture(t);
            }
        }

        if (isTerminated()) {
            return CompletableFuture.failedFuture(new IllegalStateException("RenderThread terminated"));
        }

        return submitTask(action).future;
    }

    @Override
    public void submitAndWait(Runnable action) {
        if (isRenderThread()) {
            action.run();
            return;
        }
        ensureStarted();
        await(submitTask(action));
    }

    @Override
    public <T> T submitAndWait(Callable<? extends T> action) {
        if (isRenderThread()) {
            try {
                return action.call();
            } catch (Throwable t) {
                FutureUtil.uncheckedThrow(t);
                return null; // unreachable
            }
        }
        ensureStarted();
        return await(this.<T>submitTask(action));
    }

    private void ensureStarted() {
        if (!isAlive()) {
            throw new IllegalStateException(isTerminated()
                    ? "RenderThread terminated"
                    : "RenderThread not started");
        }
    }

    private <T> T await(PendingTask<T> task) {
        long deadline = System.nanoTime() + TASK_TIMEOUT_NS;
        boolean interrupted = false;
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    task.cancel();
                    throw new IllegalStateException("Timed out waiting for RenderThread task");
                }
                try {
                    return task.future.get(Math.min(remaining, WAIT_POLL_NS), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    // GL state sync must not be abandoned while its task may still run:
                    // finish waiting and restore the interrupt flag afterwards.
                    interrupted = true;
                } catch (TimeoutException e) {
                    if (isTerminated()) {
                        task.cancel();
                        throw new IllegalStateException("RenderThread terminated while waiting for task");
                    }
                } catch (ExecutionException e) {
                    FutureUtil.uncheckedThrow(e.getCause());
                    throw new AssertionError("unreachable");
                } catch (CancellationException e) {
                    throw new IllegalStateException("RenderThread task cancelled", e);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void ensureThisThread() {
        if (!isRenderThread())
            throw new IllegalStateException("Async render state access");
    }

    @Override
    public void execute(Runnable action) {
        if (isRenderThread()) {
            action.run();
            return;
        }
        OfferResult result = offerBlocking(() -> {
            if (!stopped) {
                action.run();
            }
        });
        if (result != OfferResult.OK) {
            throw offerFailure(result);
        }
    }
}
