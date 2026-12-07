package demo;

import jakarta.annotation.PreDestroy;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The Python business logic, behind a pool of contexts.
 *
 * <p>A Context runs Python on one thread at a time, so a single shared context would make concurrent
 * requests queue. Instead the pool holds {@code python.pool.size} contexts that share one Engine (so the
 * parsed code is shared); each call borrows a context, runs one Python function, and gives it back.
 *
 * <p>Everything happens in the constructor: contexts are created and warmed up while Spring builds its beans,
 * which is before Tomcat starts accepting connections. The first real request therefore finds warm code.
 *
 * <p>On a stock OpenJDK (no Graal compiler) Truffle runs Python in its interpreter only. On a GraalVM JDK,
 * the JIT is switched off too unless {@code -Dpython.jit=true}, so behaviour matches on both.
 */
@Component
public class PythonLogic {
    private final Engine engine;
    private final BlockingQueue<Context> pool;
    private final List<Context> all = new ArrayList<>();
    private final Duration borrowTimeout;

    public PythonLogic(@Value("${python.pool.size:4}") int size,
                       @Value("${python.pool.borrow-timeout:5s}") Duration borrowTimeout,
                       @Value("${python.warmup.rounds:100}") int warmupRounds) throws IOException {
        this.borrowTimeout = borrowTimeout;
        var builder = Engine.newBuilder("python").option("engine.WarnInterpreterOnly", "false");
        try (Engine probe = Engine.newBuilder().option("engine.WarnInterpreterOnly", "false").build()) {
            if (probe.getOptions().get("engine.Compilation") != null) {
                builder.option("engine.Compilation", String.valueOf(Boolean.getBoolean("python.jit")));
            }
        }
        engine = builder.build();

        Source orders;
        try (var in = getClass().getResourceAsStream("/python/orders.py")) {
            orders = Source.newBuilder("python", new InputStreamReader(in, StandardCharsets.UTF_8), "orders.py").build();
        }

        long t0 = System.nanoTime();
        pool = new ArrayBlockingQueue<>(size);
        for (int i = 0; i < size; i++) {
            Context ctx = Context.newBuilder("python").engine(engine).build();
            ctx.eval(orders);
            all.add(ctx);
        }
        long t1 = System.nanoTime();
        all.forEach(ctx -> warmUp(ctx, warmupRounds));
        pool.addAll(all);
        System.out.printf("Python pool: %d contexts created in %d ms, warmed up (%d rounds each) in %d ms, runtime: %s%n",
                size, (t1 - t0) / 1_000_000, warmupRounds, (System.nanoTime() - t1) / 1_000_000,
                engine.getImplementationName());
    }

    /**
     * Calls every public function with realistic input, through the same Java-to-Python path a request uses.
     * The first calls in a context import modules lazily, fill inline caches and specialise the interpreter's
     * nodes, and HotSpot compiles GraalPy's interpreter (which is Java code) once it is hot. Doing that here
     * moves the slow first requests from the first users to boot time.
     */
    private static void warmUp(Context ctx, int rounds) {
        if (rounds <= 0) return;
        var py = ctx.getBindings("python");
        String order = py.getMember("sample_order").execute().asString();
        String batch = py.getMember("sample_orders").execute(200).asString();
        for (int i = 0; i < rounds; i++) {
            py.getMember("quote").execute(order);
            if (i % 5 == 0) py.getMember("report").execute(batch);
        }
    }

    /** Calls a Python function that takes and returns a JSON string. */
    public String call(String function, String json) {
        return with(ctx -> ctx.getBindings("python").getMember(function).execute(json).asString());
    }

    private <T> T with(Function<Context, T> work) {
        Context ctx;
        try {
            ctx = pool.poll(borrowTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "interrupted");
        }
        if (ctx == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "all Python contexts busy");
        try {
            return work.apply(ctx);
        } finally {
            pool.add(ctx);
        }
    }

    @PreDestroy
    void close() {
        all.forEach(Context::close);
        engine.close();
    }
}
