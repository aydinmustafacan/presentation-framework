package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Value;
import org.graalvm.python.embedding.GraalPyResources;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A Flask app (packed inside this JAR) behind the JDK's built-in HTTP server.
 *
 * <p>Java owns the socket and the threads; each request becomes one WSGI call into Flask (wsgi_bridge.py).
 *
 * <p>One Python context per process. A context runs Python on one thread at a time, so requests take a lock
 * and run one after another (waiting at most 5 s, then 503). A pool of Flask contexts does not work here:
 * Werkzeug imports {@code unicodedata}, a native module, and by default only one GraalPy context per process
 * may load native modules (the switch that lifts this, python.IsolateNativeModules, is experimental).
 * To serve more requests in parallel, run more processes behind a load balancer.
 *
 * <p>Boot order: create the context, warm it up with synthetic requests, and only then open the port.
 *
 * <p>Usage: {@code java -jar flask-java-server-1.0.jar [port]}. Options: {@code -Dpython.warmup.rounds=100}
 * (0 = no warm-up), {@code -Dpython.jit=true} (GraalVM JDK only; Python is interpreted otherwise).
 */
public class Main {
    private static final ReentrantLock PYTHON = new ReentrantLock(true);
    private static Value handle;

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        int rounds = Integer.getInteger("python.warmup.rounds", 100);

        long t0 = System.nanoTime();
        Engine engine = newEngine();
        Context python = GraalPyResources.contextBuilder().engine(engine).allowAllAccess(true).build();
        handle = python.eval("python", "import wsgi_bridge; wsgi_bridge.handle");
        long t1 = System.nanoTime();
        warmUp(python, rounds);
        System.out.printf("Flask: context created in %d ms, warmed up (%d rounds) in %d ms, runtime: %s%n",
                (t1 - t0) / 1_000_000, rounds, (System.nanoTime() - t1) / 1_000_000, engine.getImplementationName());

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Main::serve);
        server.setExecutor(Executors.newFixedThreadPool(8));   // reads/writes sockets in parallel; Python runs one at a time
        server.start();
        System.out.println("Flask app on http://localhost:" + port);
    }

    private static Engine newEngine() {
        var builder = Engine.newBuilder("python").option("engine.WarnInterpreterOnly", "false");
        // On a stock OpenJDK, Truffle only has its interpreter. On a GraalVM JDK, keep the JIT off unless asked.
        try (Engine probe = Engine.newBuilder().option("engine.WarnInterpreterOnly", "false").build()) {
            if (probe.getOptions().get("engine.Compilation") != null) {
                builder.option("engine.Compilation", String.valueOf(Boolean.getBoolean("python.jit")));
            }
        }
        return builder.build();
    }

    /**
     * Sends synthetic requests through the same path real ones take (Java map + byte[] -> WSGI -> Flask
     * routing -> business logic -> response). This does the lazy imports, Flask's first-request setup and
     * the interpreter's caches, and lets HotSpot compile GraalPy's interpreter, all before the port opens.
     * It also fails the boot if a route is broken, instead of failing the first user.
     */
    private static void warmUp(Context python, int rounds) {
        if (rounds <= 0) return;
        Value orders = python.eval("python", "import orders; orders");
        byte[] order = orders.getMember("sample_order").execute().asString().getBytes(StandardCharsets.UTF_8);
        byte[] batch = orders.getMember("sample_orders").execute(200).asString().getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < rounds; i++) {
            check(handle.execute("GET", "/ping", null, Map.of(), new byte[0]), "/ping");
            check(handle.execute("POST", "/quote", null, jsonHeaders(order), order), "/quote");
            if (i % 5 == 0) check(handle.execute("POST", "/report", null, jsonHeaders(batch), batch), "/report");
        }
    }

    // Werkzeug reads a request body only up to Content-Length, so synthetic requests must send it too.
    private static Map<String, String> jsonHeaders(byte[] body) {
        return Map.of("Content-Type", "application/json", "Content-Length", String.valueOf(body.length));
    }

    private static void check(Value result, String path) {
        int status = result.getArrayElement(0).asInt();
        if (status != 200) throw new IllegalStateException("warm-up " + path + " returned " + status);
    }

    private static void serve(HttpExchange ex) {
        try (ex) {
            Map<String, String> headers = new HashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k, String.join(",", v)));
            byte[] body = ex.getRequestBody().readAllBytes();

            if (!PYTHON.tryLock(5, TimeUnit.SECONDS)) { ex.sendResponseHeaders(503, -1); return; }
            int status;
            byte[] out;
            try {
                Value result = handle.execute(
                        ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestURI().getRawQuery(),
                        headers, body);
                status = result.getArrayElement(0).asInt();
                Value hs = result.getArrayElement(1);
                for (long i = 0; i < hs.getArraySize(); i++) {
                    Value h = hs.getArrayElement(i);
                    ex.getResponseHeaders().add(h.getArrayElement(0).asString(), h.getArrayElement(1).asString());
                }
                Value payload = result.getArrayElement(2);
                out = new byte[(int) payload.getBufferSize()];
                payload.readBuffer(0, out, 0, out.length);
            } finally {
                PYTHON.unlock();                     // release before writing the response to the socket
            }
            ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        } catch (Exception e) {
            e.printStackTrace();
            try { ex.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
        }
    }
}
