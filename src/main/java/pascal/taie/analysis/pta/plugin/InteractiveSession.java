/*
 * Tai-e: A Static Analysis Framework for Java
 *
 * Copyright (C) 2022 Tian Tan <tiantan@nju.edu.cn>
 * Copyright (C) 2022 Yue Li <yueli@nju.edu.cn>
 *
 * This file is part of Tai-e.
 *
 * Tai-e is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License
 * as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Tai-e is distributed in the hope that it will be useful,but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Lesser General
 * Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with Tai-e. If not, see <https://www.gnu.org/licenses/>.
 */

package pascal.taie.analysis.pta.plugin;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pascal.taie.World;
import pascal.taie.analysis.graph.callgraph.CallGraph;
import pascal.taie.analysis.graph.callgraph.Edge;
import pascal.taie.analysis.pta.PointerAnalysisResult;
import pascal.taie.analysis.pta.core.cs.element.CSCallSite;
import pascal.taie.analysis.pta.core.cs.element.CSManager;
import pascal.taie.analysis.pta.core.cs.element.CSMethod;
import pascal.taie.analysis.pta.core.cs.element.CSObj;
import pascal.taie.analysis.pta.core.cs.element.CSVar;
import pascal.taie.analysis.pta.core.solver.Solver;
import pascal.taie.config.AnalysisOptions;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JMethod;
import pascal.taie.util.AnalysisException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the JVM alive at {@link #onFinish()} so users or external REPL
 * bridges (such as Clojure nREPL / Ascent-JVM) can interactively query the
 * completed {@link Solver} and {@link World} without re-running pointer analysis.
 */
public class InteractiveSession implements Plugin {

    public static final String PORT_FILE_NAME = "taie-repl.port";

    private static final Logger logger =
            LoggerFactory.getLogger(InteractiveSession.class);

    private static final String DEFAULT_HOST = "127.0.0.1";

    private static final String CLOJURE_REPL_NS = "ascent.taie.repl";

    private static final int MAX_LIST_RESULTS = 50;

    private Solver solver;

    /**
     * Pluggable server handler invoked with the live session {@link Handle}.
     */
    @FunctionalInterface
    public interface Handler {
        void serve(Handle handle) throws Exception;
    }

    /**
     * Live handle passed to an interactive session handler.
     */
    public static final class Handle {

        private final Solver solver;
        private final World world;
        private final String host;
        private final int port;
        private final Path outputDir;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Runnable onStop;
        private volatile Path portFile;

        Handle(Solver solver, World world, String host, int port, Path outputDir) {
            this.solver = solver;
            this.world = world;
            this.host = host;
            this.port = port;
            this.outputDir = outputDir;
        }

        public Solver getSolver() {
            return solver;
        }

        public World getWorld() {
            return world;
        }

        public PointerAnalysisResult getResult() {
            return solver.getResult();
        }

        public String getHost() {
            return host;
        }

        public int getPort() {
            return port;
        }

        public Path getOutputDir() {
            return outputDir;
        }

        public boolean isRunning() {
            return running.get();
        }

        public void setOnStop(@Nullable Runnable onStop) {
            this.onStop = onStop;
        }

        public Path writePortFile(int actualPort) throws IOException {
            Files.createDirectories(outputDir);
            Path target = outputDir.resolve(PORT_FILE_NAME);
            Files.writeString(target, Integer.toString(actualPort),
                    StandardCharsets.UTF_8);
            this.portFile = target;
            return target;
        }

        public void stop() {
            if (running.compareAndSet(true, false)) {
                Runnable hook = this.onStop;
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Throwable t) {
                        logger.warn("Error while stopping interactive session", t);
                    }
                }
                Path file = this.portFile;
                if (file != null) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException e) {
                        logger.debug("Failed to delete port file {}", file, e);
                    }
                }
                done.countDown();
            }
        }

        public void awaitStop() throws InterruptedException {
            done.await();
        }
    }

    @Override
    public void setSolver(Solver solver) {
        this.solver = solver;
    }

    @Override
    public void onFinish() {
        AnalysisOptions options = solver.getOptions();
        String host = options.getString("interactive-host");
        if (host == null || host.isBlank()) {
            host = DEFAULT_HOST;
        }
        int port = options.getInt("interactive-port");
        String handlerSpec = options.getString("interactive-handler");
        Path outputDir = World.get().getOptions().getOutputDir().toPath();

        Handle handle = new Handle(solver, World.get(), host, port, outputDir);
        Thread shutdownHook = new Thread(handle::stop, "taie-interactive-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            Handler handler = resolveHandler(handlerSpec);
            handler.serve(handle);
        } catch (Exception e) {
            handle.stop();
            throw new AnalysisException("Interactive session failed", e);
        } finally {
            handle.stop();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down
            }
        }
    }

    private Handler resolveHandler(@Nullable String handlerSpec) {
        if (handlerSpec == null || handlerSpec.isBlank() || "auto".equals(handlerSpec)) {
            Handler clojureHandler = tryCreateClojureHandler();
            return clojureHandler != null ? clojureHandler : InteractiveSession::serveBuiltin;
        }
        if ("builtin".equals(handlerSpec)) {
            return InteractiveSession::serveBuiltin;
        }
        if ("clojure".equals(handlerSpec)) {
            Handler clojureHandler = tryCreateClojureHandler();
            if (clojureHandler == null) {
                throw new AnalysisException(
                        "Clojure runtime or " + CLOJURE_REPL_NS + " not found on classpath");
            }
            return clojureHandler;
        }
        try {
            Class<?> clazz = Class.forName(handlerSpec);
            Constructor<?> ctor = clazz.getConstructor();
            return (Handler) ctor.newInstance();
        } catch (Exception e) {
            throw new AnalysisException(
                    "Failed to instantiate interactive handler: " + handlerSpec, e);
        }
    }

    @Nullable
    private static Handler tryCreateClojureHandler() {
        try {
            Class<?> clojure = Class.forName("clojure.java.api.Clojure");
            Method varMethod = clojure.getMethod("var", Object.class, Object.class);
            Method readMethod = clojure.getMethod("read", String.class);
            Class<?> ifn = Class.forName("clojure.lang.IFn");
            Method invokeMethod = ifn.getMethod("invoke", Object.class);
            Object require = varMethod.invoke(null, "clojure.core", "require");
            Object nsSym = readMethod.invoke(null, CLOJURE_REPL_NS);
            invokeMethod.invoke(require, nsSym);
            Object serve = varMethod.invoke(null, CLOJURE_REPL_NS, "serve!");
            return handle -> invokeMethod.invoke(serve, handle);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (Exception e) {
            logger.debug("Clojure interactive bridge {} unavailable: {}",
                    CLOJURE_REPL_NS, e.getMessage());
            return null;
        }
    }

    /**
     * Built-in line-oriented TCP inspector used when Clojure/nREPL is not present.
     */
    static void serveBuiltin(Handle handle) throws IOException {
        InetAddress addr = InetAddress.getByName(handle.getHost());
        try (ServerSocket server = new ServerSocket(handle.getPort(), 16, addr)) {
            int actualPort = server.getLocalPort();
            Path portFile = handle.writePortFile(actualPort);
            handle.setOnStop(() -> {
                try {
                    server.close();
                } catch (IOException ignored) {
                    // ignore close errors during shutdown
                }
            });
            logger.info("Tai-e interactive inspector listening on {}:{} (port file: {})",
                    handle.getHost(), actualPort, portFile);
            while (handle.isRunning()) {
                Socket client;
                try {
                    client = server.accept();
                } catch (SocketException e) {
                    if (!handle.isRunning()) {
                        break;
                    }
                    throw e;
                }
                handleClient(client, handle);
            }
        }
    }

    private static void handleClient(Socket client, Handle handle) {
        try (Socket s = client;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(
                     new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
            out.write("Tai-e interactive session ready. Type 'help', 'quit', or 'stop'.\n");
            out.flush();
            String line;
            while (handle.isRunning() && (line = in.readLine()) != null) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if ("quit".equals(trimmed)) {
                    out.write("BYE\n");
                    out.flush();
                    break;
                }
                if ("stop".equals(trimmed)) {
                    out.write("STOPPING\n");
                    out.flush();
                    handle.stop();
                    break;
                }
                String response = executeCommand(trimmed, handle.getSolver());
                out.write(response);
                if (!response.endsWith("\n")) {
                    out.write('\n');
                }
                out.write("---\n");
                out.flush();
            }
        } catch (IOException e) {
            if (handle.isRunning()) {
                logger.warn("Interactive client I/O error", e);
            }
        }
    }

    static String executeCommand(String command, Solver solver) {
        String[] parts = command.split("\\s+", 2);
        String op = parts[0];
        String arg = parts.length > 1 ? parts[1].strip() : "";
        return switch (op) {
            case "help" -> """
                    Commands:
                      stats                  Show PTA summary counts
                      methods [filter]       List reachable CSMethods (max 50)
                      callers <methodSig>    List incoming call edges for method signature
                      callees <methodSig>    List outgoing call edges for method signature
                      ir <methodSig>         Print IR statements of a method
                      pts <methodSig> <var>  Print points-to set of variable in method
                      quit                   Close client connection
                      stop                   Stop interactive session and exit Tai-e""";
            case "stats" -> formatStats(solver);
            case "methods" -> formatMethods(solver, arg);
            case "callers" -> formatCallEdges(solver, arg, true);
            case "callees" -> formatCallEdges(solver, arg, false);
            case "ir" -> formatIR(arg);
            case "pts" -> formatPointsTo(solver, arg);
            default -> "Unknown command: " + op + " (type 'help')";
        };
    }

    private static String formatStats(Solver solver) {
        CallGraph<CSCallSite, CSMethod> cg = solver.getResult().getCSCallGraph();
        CSManager mgr = solver.getCSManager();
        return String.format(
                "reachable_cs_methods=%d entries=%d cs_vars=%d cs_objs=%d "
                        + "instance_fields=%d static_fields=%d array_indexes=%d",
                cg.getNumberOfMethods(),
                cg.entryMethods().count(),
                mgr.getCSVars().size(),
                mgr.getObjects().size(),
                mgr.getInstanceFields().size(),
                mgr.getStaticFields().size(),
                mgr.getArrayIndexes().size());
    }

    private static String formatMethods(Solver solver, String filter) {
        CallGraph<CSCallSite, CSMethod> cg = solver.getResult().getCSCallGraph();
        StringBuilder sb = new StringBuilder();
        List<CSMethod> matches = cg.reachableMethods()
                .filter(m -> filter.isEmpty() || m.toString().contains(filter))
                .limit(MAX_LIST_RESULTS)
                .toList();
        for (CSMethod m : matches) {
            sb.append(m).append('\n');
        }
        if (matches.isEmpty()) {
            sb.append("(none)\n");
        }
        return sb.toString();
    }

    private static String formatCallEdges(Solver solver, String methodSig, boolean incoming) {
        JMethod method = World.get().getClassHierarchy().getMethod(methodSig);
        if (method == null) {
            return "Method not found: " + methodSig;
        }
        CallGraph<CSCallSite, CSMethod> cg = solver.getResult().getCSCallGraph();
        StringBuilder sb = new StringBuilder();
        cg.reachableMethods()
                .filter(cm -> cm.getMethod().equals(method))
                .forEach(cm -> {
                    if (incoming) {
                        cg.edgesInTo(cm).forEach(e -> sb.append(formatEdge(e)).append('\n'));
                    } else {
                        cg.getCallSitesIn(cm).forEach(cs ->
                                cs.getEdges().forEach(e -> sb.append(formatEdge(e)).append('\n')));
                    }
                });
        return sb.isEmpty() ? "(none)" : sb.toString();
    }

    private static String formatEdge(Edge<CSCallSite, CSMethod> edge) {
        return edge.getKind() + " " + edge.getCallSite() + " -> " + edge.getCallee();
    }

    private static String formatIR(String methodSig) {
        JMethod method = World.get().getClassHierarchy().getMethod(methodSig);
        if (method == null) {
            return "Method not found: " + methodSig;
        }
        if (method.isAbstract() || method.isNative()) {
            return "No IR (abstract or native): " + methodSig;
        }
        IR ir = method.getIR();
        StringBuilder sb = new StringBuilder();
        for (Stmt stmt : ir.getStmts()) {
            sb.append(String.format("[%d@L%d] %s%n",
                    stmt.getIndex(), stmt.getLineNumber(), stmt));
        }
        return sb.toString();
    }

    private static String formatPointsTo(Solver solver, String arg) {
        int split = arg.lastIndexOf(' ');
        if (split <= 0) {
            return "Usage: pts <methodSig> <varName>";
        }
        String methodSig = arg.substring(0, split).strip();
        String varName = arg.substring(split + 1).strip();
        JMethod method = World.get().getClassHierarchy().getMethod(methodSig);
        if (method == null) {
            return "Method not found: " + methodSig;
        }
        if (method.isAbstract() || method.isNative()) {
            return "No IR: " + methodSig;
        }
        Var target = null;
        for (Var v : method.getIR().getVars()) {
            if (v.getName().equals(varName)) {
                target = v;
                break;
            }
        }
        if (target == null) {
            return "Var not found: " + varName;
        }
        CSManager mgr = solver.getCSManager();
        StringBuilder sb = new StringBuilder();
        for (CSVar csVar : mgr.getCSVarsOf(target)) {
            sb.append(csVar.getContext()).append(":\n");
            for (CSObj obj : csVar.getObjects()) {
                sb.append("  ").append(obj).append('\n');
            }
        }
        return sb.isEmpty() ? "(empty)" : sb.toString();
    }
}
