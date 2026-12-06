# Flask in a JAR with GraalPy: the example behind the deck

`flask-jar/` is a real Maven project: a Flask app (`src/main/resources/org.graalvm.python.vfs/src/app.py`)
served by a Java `main()` (`src/main/java/demo/Main.java`) through a tiny WSGI bridge, built into one runnable JAR.
Every number in the deck comes from running it; `collect.mjs` turns the outputs into `../sections/_shared/measured.json`.

```bash
cd flask-jar
mvn package                                   # -> target/flask-jar-1.0.jar (~84 MB)
java -jar target/flask-jar-1.0.jar 8080       # Java owns the socket (default)
java -jar target/flask-jar-1.0.jar 8080 --werkzeug   # Flask's own dev server instead
curl localhost:8080/  /info  /fib/90  /primes/200000  /where
```

Measurements (GraalVM JDK path is wherever you unpacked GraalVM CE 25):

```bash
./bench.sh java openjdk                      # 40 x /primes on the current JDK   -> bench-openjdk.txt
./bench.sh $GRAALVM/bin/java graalvm2        # same on a GraalVM JDK (JIT)        -> bench-graalvm2.txt
./startup.sh java openjdk && ./startup.sh $GRAALVM/bin/java graalvm   # cold starts -> startup-*.txt
# compilation trace: start with -Dpolyglot.engine.TraceCompilation=true -Dpolyglot.log.file=$PWD/trace-graalvm.log,
# append MARK-READY / MARK-REQn lines between requests, record latencies in trace-requests.txt
java -cp target/flask-jar-1.0.jar snippets/Snippet.java    # boundary conversions -> snippets/Snippet.out
java -cp target/flask-jar-1.0.jar snippets/VfsCheck.java   # meta_path, read-only VFS -> snippets/VfsCheck.out
cd .. && node collect.mjs                    # -> ../sections/_shared/measured.json
```

Measured on an Apple M1 Pro with GraalPy 25.0.5, Corretto 25.0.1 and GraalVM CE 25.0.1. `startup-cpython.txt` holds
`time python -c "import app"` on CPython 3.13 with Flask 3.1.3 installed in a venv.

## Todo app in a JAR

`todo-jar/` is the same setup applied to a small real app: a Flask todo list with Jinja-rendered HTML pages
(plain forms, no JavaScript) and a JSON API. Code and templates ship inside the JAR; todos are saved to
`TODO_FILE` (default `./todos.json`) on the host disk, so they survive restarts.

```bash
cd todo-jar
mvn package                                   # -> target/todo-jar-1.0.jar (~84 MB)
java -jar target/todo-jar-1.0.jar 8080        # open http://localhost:8080
curl -XPOST localhost:8080/api/todos -H 'Content-Type: application/json' -d '{"title":"Write slides"}'
curl -XPATCH localhost:8080/api/todos/1 -H 'Content-Type: application/json' -d '{"done":true}'
curl localhost:8080/api/todos                 # GET/POST /api/todos, GET/PATCH/DELETE /api/todos/<id>
```

Note: GraalPy's filesystem rejects `os.replace` ("Atomic move not supported"), so the app overwrites the file directly.

## Todo app with Gradle and minimal Java

`todo-gradle/` builds the same todo app with Gradle instead of Maven. Its only Java is a short
`Main.java` that opens the GraalPy context and calls `app.run()`, so Flask's own (Werkzeug) server
handles HTTP and no Java bridge is needed. The Python code is a copy of todo-jar's (the GraalPy Gradle plugin
only indexes the project's own `src/main/resources/org.graalvm.python.vfs`).

```bash
cd todo-gradle
gradle shadowJar                              # Gradle 9.1+ on JDK 25 -> build/libs/todo-gradle-1.0.jar (~84 MB)
java -jar build/libs/todo-gradle-1.0.jar 8080 # open http://localhost:8080
```

Two Shadow settings are required: GraalPy's `python` / `python-community` artifacts are POM-only and must be
excluded from the fat JAR, and `duplicatesStrategy = INCLUDE` is needed so `mergeServiceFiles()` keeps every
Truffle language (without it only `python` is registered and `import re` fails with "No language for id regex").

## Python business logic: Spring Boot vs Flask behind a Java server

Two small apps that run the **same Python business logic** (`orders.py`: price one order with `quote`,
aggregate a batch by country and month with `report`) with Python **interpreted**, not JIT-compiled.
On a stock OpenJDK, Truffle has no compiler, so this is the default; both apps print `runtime: Interpreted`.
On a GraalVM JDK, they turn the JIT off unless started with `-Dpython.jit=true`.

- `spring-boot/`: Spring Boot owns HTTP, routing and JSON; Python only holds the business logic.
  `PythonLogic` keeps a **pool of contexts** (`python.pool.size`, default 4) sharing one Engine. A context runs
  Python on one thread at a time, so each request borrows one; if none is free within
  `python.pool.borrow-timeout` (5 s) the request gets 503.
- `flask-java-server/`: the JDK's HTTP server hands each request to a Flask app through `wsgi_bridge.py`.
  It uses **one context per process**, with requests taking turns on a lock. A pool of Flask contexts fails:
  Werkzeug imports `unicodedata`, a native module, and only one GraalPy context per process may load native
  modules (the switch that lifts this, `python.IsolateNativeModules`, is experimental). To scale, run more processes.

Both **warm up at boot, before the port opens** (`python.warmup.rounds`, default 100; 0 turns it off).
`orders.py` provides sample input (`sample_order`, `sample_orders`). Spring calls `quote` and `report` on every
context; Flask sends synthetic `/ping`, `/quote` and `/report` requests through the same WSGI path real requests take.
Besides lazy imports and caches, the warm-up gives HotSpot time to compile GraalPy's interpreter, which is Java code.
With 20 rounds, the first ~10 `/report` calls were still about 2× slower than later ones; with 100 they weren't.
A route that fails during warm-up stops the boot.

```bash
cd spring-boot && mvn package -Dmaven.test.skip=true   # -> target/spring-graalpy-1.0.jar (~178 MB)
java -jar target/spring-graalpy-1.0.jar --server.port=8080
curl -XPOST localhost:8080/quote -H 'Content-Type: application/json' \
     -d '{"country":"NL","items":[{"sku":"A1","qty":2,"price":19.99}]}'
./run.sh spring                                       # start, benchmark with ../orders-bench/bench.mjs, stop
./run.sh spring-cold -Dpython.warmup.rounds=0          # same without warm-up

cd ../flask-java-server && mvn package -Dmaven.test.skip=true   # -> target/flask-java-server-1.0.jar (~84 MB)
java -jar target/flask-java-server-1.0.jar 8080
./run.sh flask   /   ./run.sh flask-cold -Dpython.warmup.rounds=0
```

Measured on an Apple M1 Pro, Corretto 25.0.1, GraalPy 25.0.5, Spring Boot 4.1.2, Flask 3.1.3 (Python interpreted).
Times are what the client sees: p50 / p95 over 500 calls (50 for `/report`). `/report` sends 1,000 orders (142 KB).

| | Spring Boot + Python logic | Flask behind Java server |
|---|---|---|
| Ready to serve (incl. warm-up) | ~7 s (warm-up 2.1 s, 4 contexts) | ~6.7 s (warm-up 1.5 s, 1 context) |
| First `/quote` / `/report`, no warm-up | 44 ms / 162 ms | 27 ms / 339 ms |
| First `/quote` / `/report`, with warm-up | 15 ms / 69 ms | 7.5 ms / 110 ms |
| `/ping` | 0.7 / 1.2 ms (Java only) | 1.7 / 2.6 ms |
| `/quote` | 1.0 / 1.4 ms | 1.8 / 3.0 ms |
| `/report` | 42 / 52 ms | 86 / 100 ms |
| `/quote`, 16 concurrent clients | ~4,700 req/s, p95 8.5 ms | ~1,000 req/s, p95 22 ms |
| Memory (RSS) | ~635 MB | ~705 MB |

The first `/ping` costs about 30 ms in every setup, with or without warm-up; that is the client opening its first connection.
Running Flask on its own Werkzeug server inside GraalPy (not included) took minutes to answer its first request and
managed about 23 req/s under concurrent load, so it was dropped.
