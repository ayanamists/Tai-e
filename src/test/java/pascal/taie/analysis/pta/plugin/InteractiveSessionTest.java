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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pascal.taie.Main;
import pascal.taie.World;
import pascal.taie.analysis.pta.core.cs.context.Context;
import pascal.taie.analysis.pta.core.cs.element.CSManager;
import pascal.taie.analysis.pta.core.cs.element.CSObj;
import pascal.taie.analysis.pta.core.cs.element.CSVar;
import pascal.taie.analysis.pta.core.cs.element.InstanceField;
import pascal.taie.analysis.pta.core.solver.Solver;
import pascal.taie.ir.exp.Var;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class InteractiveSessionTest {

    public static final class NonInterningCheckPlugin implements Plugin {
        private Solver solver;

        @Override
        public void setSolver(Solver solver) {
            this.solver = solver;
        }

        @Override
        public void onFinish() {
            CSManager mgr = solver.getCSManager();
            int varsBefore = mgr.getCSVars().size();
            int ifieldsBefore = mgr.getInstanceFields().size();
            int sfieldsBefore = mgr.getStaticFields().size();
            int arraysBefore = mgr.getArrayIndexes().size();

            CSVar sampleVar = mgr.getCSVars().iterator().next();
            assertEquals(sampleVar, mgr.findCSVar(sampleVar.getContext(), sampleVar.getVar()));

            Context empty = solver.getContextSelector().getEmptyContext();
            Var synthetic = new Var(sampleVar.getVar().getMethod(),
                    "__nonexistent__", sampleVar.getVar().getType(), -1);
            assertNull(mgr.findCSVar(empty, synthetic));

            if (!mgr.getInstanceFields().isEmpty()) {
                InstanceField sampleField = mgr.getInstanceFields().iterator().next();
                CSObj base = sampleField.getBase();
                assertEquals(sampleField, mgr.findInstanceField(base, sampleField.getField()));
                assertTrue(mgr.findInstanceFieldsOf(base).contains(sampleField));
            }
            assertEquals(varsBefore, mgr.getCSVars().size());
            assertEquals(ifieldsBefore, mgr.getInstanceFields().size());
            assertEquals(sfieldsBefore, mgr.getStaticFields().size());
            assertEquals(arraysBefore, mgr.getArrayIndexes().size());
        }
    }

    @Test
    void testBuiltinInteractiveSessionAndReadOnlyLookups(@TempDir Path outDir) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> run = executor.submit(() -> Main.main(
                    "-cp", "src/test/resources/pta/basic",
                    "-m", "Assign",
                    "--output-dir", outDir.toString(),
                    "-a", "pta=only-app:true;implicit-entries:false;"
                            + "plugins:[pascal.taie.analysis.pta.plugin.InteractiveSessionTest$NonInterningCheckPlugin];"
                            + "interactive:true;interactive-port:0;interactive-handler:builtin"));

            Path portFile = outDir.resolve(InteractiveSession.PORT_FILE_NAME);
            int port = awaitPortFile(portFile, run);
            assertTrue(port > 0);

            try (Socket socket = new Socket("127.0.0.1", port);
                 BufferedReader in = new BufferedReader(
                         new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                String banner = in.readLine();
                assertNotNull(banner);
                assertTrue(banner.contains("ready"));

                String stats = sendCommand(in, out, "stats");
                assertTrue(stats.contains("reachable_cs_methods="));
                assertTrue(stats.contains("cs_vars="));

                String methods = sendCommand(in, out, "methods Assign");
                assertTrue(methods.contains("Assign: void main"));

                String ir = sendCommand(in, out, "ir <Assign: void main(java.lang.String[])>");
                assertTrue(ir.contains("[0@L"));

                out.write("stop\n");
                out.flush();
                assertEquals("STOPPING", in.readLine());
            }

            run.get(15, TimeUnit.SECONDS);
            assertFalse(Files.exists(portFile));
            assertNotNull(World.get());
        } finally {
            executor.shutdownNow();
        }
    }

    private static int awaitPortFile(Path portFile, Future<?> run) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (run.isDone()) {
                run.get();
                throw new AssertionError("Tai-e finished before creating port file");
            }
            if (Files.exists(portFile)) {
                String text = Files.readString(portFile, StandardCharsets.UTF_8).strip();
                if (!text.isEmpty()) {
                    return Integer.parseInt(text);
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for " + portFile);
    }

    private static String sendCommand(BufferedReader in, BufferedWriter out, String cmd)
            throws Exception {
        out.write(cmd);
        out.write('\n');
        out.flush();
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if ("---".equals(line)) {
                break;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
