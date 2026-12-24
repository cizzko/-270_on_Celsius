package core.tool;

import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46.*;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.system.MemoryUtil.memCalloc;
import static org.lwjgl.system.MemoryUtil.memFree;

/**
 * Standalone GPU/CPU benchmark: arithmetic throughput of {@code float}, {@code precise float},
 * {@code double} and CPU {@code float} on one identical multiply-add workload.
 *
 * <p>Each variant runs the same kernel: {@link #CHAINS} independent multiply-add chains
 * over {@link #ITERATIONS} iterations. {@code precise} forbids FMA contraction and
 * reassociation, so the difference against plain {@code float} shows what precision
 * costs on this GPU. {@code double} shows the FP64 penalty (often 1/16..1/64 of FP32
 * on consumer cards, depending on the model). {@code cpu float} runs the equivalent
 * strict Java float recurrence on all available CPU cores; CPU and GPU GFLOP/s are per
 * whole device, not per core/SM.
 *
 * <p>Timing uses {@code GL_TIME_ELAPSED} queries around GPU dispatches and
 * {@code System.nanoTime()} for the CPU variant; each variant is calibrated to ~40 ms
 * per sample and sampled {@link #SAMPLES} times, interleaved (with a rotating starting
 * variant), so clock drift affects all variants equally. Reported value is the median
 * time of one dispatch, normalized to GFLOP/s assuming FMA = 2 flops.
 * The cost of {@code precise} is workload-specific: this kernel is a pure ALU chain, a
 * real shader also pays for memory traffic. Depending on the driver/compiler,
 * {@code precise} may be slower or even faster than plain {@code float} due to
 * scheduling/codegen differences, so the sign of the difference is driver-specific.
 *
 * <p>Run: {@code ./gradlew precisionBenchmark}
 */
public final class PrecisionBenchmark {
    private static final int LOCAL_SIZE = 256;
    private static final int GROUPS = 256;
    private static final int INVOCATIONS = LOCAL_SIZE * GROUPS;
    private static final int ITERATIONS = 4096;
    private static final int CHAINS = 8;
    private static final int SAMPLES = 7;
    private static final long TARGET_SAMPLE_NS = 40_000_000L;
    private static final long WARMUP_NS = 300_000_000L;
    private static final int MAX_REPEATS = 1_000_000;

    // Exactly representable in both float and double, so all variants compute the same
    // real-number recurrence and differ only in per-operation rounding.
    private static final double MUL_VALUE = 1.0 + 0x1p-10;
    private static final double ADD_VALUE = 0x1p-23;

    private static final class Variant {
        final String label;
        final String type;
        final boolean precise;
        final boolean cpu;
        int program = -1;
        int repeats;
        final double[] samples = new double[SAMPLES];

        Variant(String label, String type, boolean precise, boolean cpu) {
            this.label = label;
            this.type = type;
            this.precise = precise;
            this.cpu = cpu;
        }

        double median() {
            double[] sorted = samples.clone();
            Arrays.sort(sorted);
            return sorted[sorted.length / 2];
        }
    }

    private PrecisionBenchmark() {
    }

    public static void main(String[] args) {
        GLFWErrorCallback.createPrint(System.err).set();
        if (!glfwInit()) {
            throw new IllegalStateException("GLFW init failed");
        }
        long window = NULL;
        try {
            glfwDefaultWindowHints();
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
            window = glfwCreateWindow(64, 64, "precision benchmark", NULL, NULL);
            if (window == NULL) {
                throw new IllegalStateException("Cannot create an OpenGL 4.6 context");
            }
            glfwMakeContextCurrent(window);
            glfwSwapInterval(0);
            org.lwjgl.opengl.GL.createCapabilities();
            run();
        } finally {
            if (window != NULL) {
                glfwDestroyWindow(window);
            }
            glfwTerminate();
            GLFWErrorCallback callback = glfwSetErrorCallback(null);
            if (callback != null) {
                callback.free();
            }
        }
    }

    private static void run() {
        System.out.println("== GPU/CPU precision benchmark ==");
        System.out.printf("Renderer : %s%n", glGetString(GL_RENDERER));
        System.out.printf("Vendor   : %s%n", glGetString(GL_VENDOR));
        System.out.printf("Version  : %s%n", glGetString(GL_VERSION));
        int cpuThreads = Runtime.getRuntime().availableProcessors();
        ForkJoinPool cpuPool = new ForkJoinPool(cpuThreads);
        float[] cpuOut = new float[INVOCATIONS];
        System.out.printf("Workload : %d invocations x %d iterations x %d mul+add chains%n",
                INVOCATIONS, ITERATIONS, CHAINS);
        System.out.printf("CPU      : %d thread(s) for cpu float%n", cpuThreads);

        List<Variant> variants = new ArrayList<>();
        int ssbo = -1;
        int query = -1;
        try {
            ssbo = glGenBuffers();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            ByteBuffer zeros = memCalloc(INVOCATIONS * Double.BYTES);
            try {
                glBufferData(GL_SHADER_STORAGE_BUFFER, zeros, GL_DYNAMIC_COPY);
            } finally {
                memFree(zeros);
            }
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, ssbo);

            for (Variant variant : List.of(
                    new Variant("float", "float", false, false),
                    new Variant("precise float", "float", true, false),
                    new Variant("double", "double", false, false),
                    new Variant("cpu float", "float", true, true))) {
                if (variant.cpu) {
                    variants.add(variant);
                    continue;
                }
                try {
                    variant.program = buildProgram(variant);
                    variants.add(variant);
                } catch (ShaderBuildException e) {
                    System.err.printf("Skipping '%s': %s%n", variant.label, e.getMessage());
                }
            }
            if (variants.isEmpty()) {
                throw new IllegalStateException("No variants compiled");
            }

            for (Variant variant : variants) {
                verifyVariant(variant, ssbo, cpuPool, cpuOut);
            }

            query = glGenQueries();

            // Warm up CPU first, then GPU variants, so GPU clocks are hot before calibration.
            for (int i = variants.size() - 1; i >= 0; i--) {
                Variant variant = variants.get(i);
                long warmupDeadline = System.nanoTime() + WARMUP_NS;
                do {
                    measure(variant, 1, query, cpuPool, cpuOut);
                } while (System.nanoTime() < warmupDeadline);
            }

            for (Variant variant : variants) {
                long single = measure(variant, 1, query, cpuPool, cpuOut);
                variant.repeats = Math.max(1, Math.min(MAX_REPEATS,
                        (int) Math.round((double) TARGET_SAMPLE_NS / Math.max(1L, single))));
                System.out.printf(Locale.ROOT, "calibrate %-14s 1 dispatch = %8.3f ms -> %d dispatch(es)/sample%n",
                        variant.label, single / 1e6, variant.repeats);
            }

            for (int sample = 0; sample < SAMPLES; sample++) {
                // Rotate the starting variant so any within-round clock drift is spread evenly.
                for (int k = 0; k < variants.size(); k++) {
                    Variant variant = variants.get((sample + k) % variants.size());
                    long total = measure(variant, variant.repeats, query, cpuPool, cpuOut);
                    variant.samples[sample] = (double) total / variant.repeats;
                }
            }

            printReport(variants);
        } finally {
            cpuPool.shutdownNow();
            if (query != -1) {
                glDeleteQueries(query);
            }
            for (Variant variant : variants) {
                if (variant.program != -1) {
                    glDeleteProgram(variant.program);
                }
            }
            if (ssbo != -1) {
                glDeleteBuffers(ssbo);
            }
        }
    }

    private static void printReport(List<Variant> variants) {
        double flopsPerDispatch = (double) INVOCATIONS * ITERATIONS * CHAINS * 2.0;
        Variant reference = variants.getFirst();
        for (Variant variant : variants) {
            if (variant.label.equals("float")) {
                reference = variant;
                break;
            }
        }
        double referenceNs = Math.max(1.0, reference.median());

        System.out.println();
        System.out.printf("%-14s %14s %12s %10s %9s%n",
                "variant", "ns/dispatch", "ms/dispatch", "GFLOP/s", "vs " + reference.label);
        for (Variant variant : variants) {
            double ns = variant.median();
            double gflops = flopsPerDispatch / Math.max(1.0, ns);
            System.out.printf(Locale.ROOT, "%-14s %14.0f %12.3f %10.2f %8.2fx%n",
                    variant.label, ns, ns / 1e6, gflops, ns / referenceNs);
        }
        System.out.println();
        System.out.printf("vs %s > 1 means slower; GFLOP/s assumes FMA = 2 flops.%n", reference.label);
        System.out.println("cpu float is strict Java float (no FMA), matching precise float semantics; GFLOP/s is per whole device/all CPU threads.");
    }

    /**
     * Runs the kernel once and checks the first result against a CPU recurrence, so a
     * miscompiled or eliminated kernel cannot silently produce timings.
     */
    private static void verifyVariant(Variant variant, int ssbo, ForkJoinPool cpuPool, float[] cpuOut) {
        double expected = cpuReference();
        if (variant.cpu) {
            cpuPool.invoke(new CpuFloatTask(0, INVOCATIONS, cpuOut));
            double value = cpuOut[0];
            double relativeError = Math.abs(value - expected) / expected;
            if (!Double.isFinite(value) || relativeError > 0.01) {
                throw new IllegalStateException("Variant '" + variant.label + "' produced "
                        + value + ", expected ~" + expected + " (relative error " + relativeError + ")");
            }
            System.out.printf(Locale.ROOT, "verify   %-14s result = %.6f (double ref %.6f, rel err %.1e)%n",
                    variant.label, value, expected, relativeError);
            return;
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Poison the checked element: a kernel that writes nothing must not pass
            // by reading the previous variant's plausible value.
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, stack.calloc(8));
        }
        glUseProgram(variant.program);
        glDispatchCompute(GROUPS, 1, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        double value;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if ("double".equals(variant.type)) {
                DoubleBuffer out = stack.mallocDouble(1);
                glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, out);
                value = out.get(0);
            } else {
                FloatBuffer out = stack.mallocFloat(1);
                glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, out);
                value = out.get(0);
            }
        }
        double relativeError = Math.abs(value - expected) / expected;
        if (!Double.isFinite(value) || relativeError > 0.01) {
            throw new IllegalStateException("Variant '" + variant.label + "' produced "
                    + value + ", expected ~" + expected + " (relative error " + relativeError + ")");
        }
        System.out.printf(Locale.ROOT, "verify   %-14s result = %.6f (double ref %.6f, rel err %.1e)%n",
                variant.label, value, expected, relativeError);
    }

    /** Same recurrence as the shader for invocation 0, computed in double on the CPU. */
    private static double cpuReference() {
        double sum = 0.0;
        for (int chain = 0; chain < CHAINS; chain++) {
            double a = 0.1 * (chain + 1);
            for (int i = 0; i < ITERATIONS; i++) {
                a = a * MUL_VALUE + ADD_VALUE;
            }
            sum += a;
        }
        return sum;
    }

    private static long measure(Variant variant, int repeats, int query,
                                ForkJoinPool cpuPool, float[] cpuOut) {
        if (variant.cpu) {
            long start = System.nanoTime();
            for (int i = 0; i < repeats; i++) {
                cpuPool.invoke(new CpuFloatTask(0, INVOCATIONS, cpuOut));
            }
            return System.nanoTime() - start;
        }
        glUseProgram(variant.program);
        glBeginQuery(GL_TIME_ELAPSED, query);
        for (int i = 0; i < repeats; i++) {
            glDispatchCompute(GROUPS, 1, 1);
            // Dispatches write the same SSBO, so make them serialize instead of overlapping:
            // the measured time is then a well-defined dependent per-dispatch cost.
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        }
        glEndQuery(GL_TIME_ELAPSED);
        return glGetQueryObjectui64(query, GL_QUERY_RESULT);
    }

    private static final class CpuFloatTask extends RecursiveAction {
        private static final int GRANULARITY = 256;
        private final int from;
        private final int to;
        private final float[] out;

        CpuFloatTask(int from, int to, float[] out) {
            this.from = from;
            this.to = to;
            this.out = out;
        }

        @Override
        protected void compute() {
            if (to - from > GRANULARITY) {
                int mid = (from + to) >>> 1;
                invokeAll(new CpuFloatTask(from, mid, out), new CpuFloatTask(mid, to, out));
                return;
            }
            computeRange();
        }

        private void computeRange() {
            float mul = (float) MUL_VALUE;
            float add = (float) ADD_VALUE;
            float seedScale = 1e-3f;
            for (int idx = from; idx < to; idx++) {
                float seed = (idx & 1023) * seedScale;
                float a0 = seed + 0.1f;
                float a1 = seed + 0.2f;
                float a2 = seed + 0.3f;
                float a3 = seed + 0.4f;
                float a4 = seed + 0.5f;
                float a5 = seed + 0.6f;
                float a6 = seed + 0.7f;
                float a7 = seed + 0.8f;
                for (int i = 0; i < ITERATIONS; i++) {
                    a0 = a0 * mul + add;
                    a1 = a1 * mul + add;
                    a2 = a2 * mul + add;
                    a3 = a3 * mul + add;
                    a4 = a4 * mul + add;
                    a5 = a5 * mul + add;
                    a6 = a6 * mul + add;
                    a7 = a7 * mul + add;
                }
                out[idx] = a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7;
            }
        }
    }

    private static int buildProgram(Variant variant) {
        String source = computeSource(variant.type, variant.precise);
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new ShaderBuildException("shader compilation failed:\n" + log);
        }
        int program = glCreateProgram();
        glAttachShader(program, shader);
        glLinkProgram(program);
        glDeleteShader(shader);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            String log = glGetProgramInfoLog(program);
            glDeleteProgram(program);
            throw new ShaderBuildException("program link failed:\n" + log);
        }

        glUseProgram(program);
        int mul = glGetUniformLocation(program, "u_mul");
        int add = glGetUniformLocation(program, "u_add");
        if (mul < 0 || add < 0) {
            glDeleteProgram(program);
            throw new ShaderBuildException("u_mul/u_add were optimized out");
        }
        if ("double".equals(variant.type)) {
            glUniform1d(mul, MUL_VALUE);
            glUniform1d(add, ADD_VALUE);
        } else {
            glUniform1f(mul, (float) MUL_VALUE);
            glUniform1f(add, (float) ADD_VALUE);
        }
        return program;
    }

    private static String computeSource(String type, boolean precise) {
        String qualifier = precise ? "precise " : "";
        StringBuilder sb = new StringBuilder();
        sb.append("#version 460 core\n\n");
        sb.append("layout(local_size_x = ").append(LOCAL_SIZE).append(") in;\n\n");
        sb.append("layout(std430, binding = 0) writeonly buffer Result {\n");
        sb.append("    ").append(type).append(" results[];\n");
        sb.append("};\n\n");
        sb.append("uniform ").append(type).append(" u_mul;\n");
        sb.append("uniform ").append(type).append(" u_add;\n\n");
        sb.append("const uint ITERATIONS = ").append(ITERATIONS).append("u;\n\n");
        sb.append("void main() {\n");
        sb.append("    uint idx = gl_GlobalInvocationID.x;\n");
        sb.append("    ").append(type).append(" seed = ").append(type).append("(idx & 1023u) * ")
                .append(type).append("(1e-3);\n");
        for (int i = 0; i < CHAINS; i++) {
            sb.append("    ").append(qualifier).append(type).append(" a").append(i)
                    .append(" = seed + ").append(type).append('(')
                    .append(String.format(Locale.ROOT, "%.1f", 0.1 * (i + 1))).append(");\n");
        }
        sb.append('\n');
        sb.append("    for (uint i = 0u; i < ITERATIONS; i++) {\n");
        for (int i = 0; i < CHAINS; i++) {
            sb.append("        a").append(i).append(" = a").append(i).append(" * u_mul + u_add;\n");
        }
        sb.append("    }\n\n");
        sb.append("    results[idx] = ");
        for (int i = 0; i < CHAINS; i++) {
            if (i > 0) {
                sb.append(" + ");
            }
            sb.append('a').append(i);
        }
        sb.append(";\n}\n");
        return sb.toString();
    }

    private static final class ShaderBuildException extends RuntimeException {
        ShaderBuildException(String message) {
            super(message);
        }
    }
}
