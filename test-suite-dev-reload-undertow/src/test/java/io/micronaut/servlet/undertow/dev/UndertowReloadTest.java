/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.servlet.undertow.dev;

import io.micronaut.context.ApplicationContext;
import io.micronaut.dev.tck.ReloadHarness;
import io.micronaut.dev.tck.ReloadTck;
import io.micronaut.core.io.socket.SocketUtils;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.servlet.http.server.DevelopmentRequestGate;
import io.micronaut.servlet.undertow.UndertowServer;
import io.micronaut.servlet.websocket.WebSocketContainerHolder;
import io.undertow.Undertow;
import io.undertow.servlet.Servlets;
import io.undertow.websockets.jsr.ServerWebSocketContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two generations of an Undertow application in development mode: the server, its port and its thread pool are kept, and
 * each request is served by the handlers of the running generation, Micronaut's servlet and the servlets mounted beside
 * it alike.
 */
class UndertowReloadTest {

    private static final String KEPT_SERVER = "io.micronaut.servlet.undertow.RetainedUndertowServer";

    /**
     * A bean of the next generation that takes its time to start, so that requests wait for it.
     */
    private static final String SLOW_START = """
        package example;

        import io.micronaut.context.annotation.Context;

        @Context
        public class SlowStart {
            public SlowStart() throws InterruptedException {
                Thread.sleep(%d);
            }
        }
        """;

    private static final String OTHER_PORT_CONTROLLER = """
        package example;

        import io.micronaut.http.annotation.Controller;
        import io.micronaut.http.annotation.Get;
        import io.micronaut.http.annotation.Produces;
        import io.micronaut.http.MediaType;

        @Controller(value = "/other", port = "${other.port}")
        public class OtherController {
            @Get
            @Produces(MediaType.TEXT_PLAIN)
            public String other() {
                return "other";
            }
        }
        """;

    /**
     * Customises the builder of each generation: its root handler, a listener of its own on {@code extra.port}.
     */
    private static final String BUILDER_CUSTOMIZER = """
        package example;

        import io.micronaut.context.annotation.Property;
        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import io.undertow.Undertow;
        import jakarta.inject.Singleton;

        @Singleton
        public class BuilderCustomizer implements BeanCreatedEventListener<Undertow.Builder> {
            private final int extraPort;

            public BuilderCustomizer(@Property(name = "extra.port") int extraPort) {
                this.extraPort = extraPort;
            }

            @Override
            public Undertow.Builder onCreated(BeanCreatedEvent<Undertow.Builder> event) {
                return event.getBean()
                    .setHandler(exchange -> exchange.getResponseSender().send("custom %1$s"))
                    .addHttpListener(extraPort, "localhost", exchange -> exchange.getResponseSender().send("extra %1$s"));
            }
        }
        """;

    /**
     * Gives the builder of each generation an XNIO worker of its own, which a builder has before its server starts.
     */
    private static final String WORKER_CUSTOMIZER = """
        package example;

        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import io.micronaut.servlet.undertow.dev.TestWorkers;
        import io.undertow.Undertow;
        import jakarta.inject.Singleton;
        import org.xnio.OptionMap;
        import org.xnio.Options;
        import org.xnio.Xnio;
        import org.xnio.XnioWorker;

        @Singleton
        public class WorkerCustomizer implements BeanCreatedEventListener<Undertow.Builder> {
            @Override
            public Undertow.Builder onCreated(BeanCreatedEvent<Undertow.Builder> event) {
                XnioWorker worker;
                try {
                    // stopped by the test: the server may stop after this listener is destroyed, and closing its
                    // listener needs the IO threads, which a shut down worker no longer runs
                    worker = TestWorkers.register(Xnio.getInstance(Undertow.class.getClassLoader())
                        .createWorker(OptionMap.builder()
                            .set(Options.WORKER_IO_THREADS, 1)
                            .set(Options.WORKER_TASK_MAX_THREADS, 4)
                            .set(Options.THREAD_DAEMON, true)
                            .getMap()));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return event.getBean().setWorker(worker);
            }
        }
        """;

    /**
     * Records the URI of the embedded server as the application starts, before the server does.
     */
    private static final String URI_PROBE = """
        package example;

        import io.micronaut.context.event.ApplicationEventListener;
        import io.micronaut.context.event.StartupEvent;
        import io.micronaut.http.MediaType;
        import io.micronaut.http.annotation.Controller;
        import io.micronaut.http.annotation.Get;
        import io.micronaut.http.annotation.Produces;
        import io.micronaut.runtime.server.EmbeddedServer;

        @Controller("/uri")
        public class UriProbe implements ApplicationEventListener<StartupEvent> {
            private final EmbeddedServer server;
            private String uri;

            public UriProbe(EmbeddedServer server) {
                this.server = server;
            }

            @Override
            public void onApplicationEvent(StartupEvent event) {
                uri = server.getURI() + " " + server.isRunning() + " %s";
            }

            @Get
            @Produces(MediaType.TEXT_PLAIN)
            public String uri() {
                return uri;
            }
        }
        """;

    @TempDir
    Path project;

    @Test
    void aRestartKeepsTheServerAndTheChangedControllerAndServletAnswerOnIt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", UndertowApp.get(port, "/hello"));
            assertEquals("plain first", UndertowApp.get(port, "/plain/x"));

            ApplicationContext first = harness.context();
            assertOneServer(first);
            Undertow server = first.getBean(UndertowServer.class).getServer();
            Object kept = bean(first, KEPT_SERVER);
            first = null;

            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("second"));
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            ReloadTck.assertRetained(harness, kept);
            // the first generation's deployment left Undertow's static container as it stopped
            assertEquals(1, Servlets.defaultContainer().listDeployments().size(), "deployments " + Servlets.defaultContainer().listDeployments());
            ApplicationContext second = harness.context();
            assertOneServer(second);
            UndertowServer secondServer = second.getBean(UndertowServer.class);
            assertSame(server, secondServer.getServer(), "the Undertow server is the first generation's");
            assertEquals(port, secondServer.getPort());
            assertTrue(secondServer.isRunning());
            assertTrue(running(server));
            // the changed controller, and the servlet that is not Micronaut's, answer on the same server
            assertEquals("second", UndertowApp.get(port, "/hello"));
            assertEquals("plain second", UndertowApp.get(port, "/plain/x"));
            second = null;
            secondServer = null;
            server = null;
            kept = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aServletMountedInTheNextGenerationIsServedAndOneRemovedIsNot() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.start();
            String absent = UndertowApp.get(port, "/plain/x");
            assertTrue(absent.startsWith("404"), absent);

            // the next generation mounts a servlet: its mapping is registered in the next generation's servlet context
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("added"));
            harness.reload();
            assertEquals("plain added", UndertowApp.get(port, "/plain/x"));

            // the class stops being a servlet rather than goes: a deleted source can outlive its deletion by a batch
            harness.source("example.PlainServlet", "package example; public class PlainServlet { }");
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertEquals("third", UndertowApp.get(port, "/hello"));
            String removed = UndertowApp.get(port, "/plain/x");
            assertTrue(removed.startsWith("404"), removed);

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aRequestInFlightFinishesOnTheStoppingGeneration() throws Exception {
        Path gate = project.resolve("request-gate");
        Path entered = project.resolve("request-gate.entered");
        System.setProperty(UndertowApp.REQUEST_GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.GatedController", UndertowApp.GATED_CONTROLLER.formatted("gated first"));
            harness.start();
            // the request waits in the controller until the gate file is deleted
            Files.writeString(gate, "");
            CompletableFuture<String> inFlight = CompletableFuture.supplyAsync(() -> UndertowApp.get(port, "/gated"));
            awaitFile(entered);
            DevelopmentRequestGate<?> requests = requestGate(harness.context());
            Object first = requests.current();
            assertNotNull(first, "the first generation runs");

            harness.source("example.GatedController", UndertowApp.GATED_CONTROLLER.formatted("gated second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the first generation retires, and waits for the request in flight before it stops
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (requests.current() == first) {
                assertTrue(System.nanoTime() < deadline, "the first generation did not retire");
                Thread.sleep(10);
            }
            assertFalse(inFlight.isDone(), "answered before the controller returned: " + (inFlight.isDone() ? inFlight.join() : ""));

            Files.delete(gate);
            assertEquals("gated first", inFlight.get(30, TimeUnit.SECONDS), "drained on the generation it arrived on");
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("gated second", UndertowApp.get(port, "/gated"));
        } finally {
            System.clearProperty(UndertowApp.REQUEST_GATE);
        }
    }

    /**
     * A request held while a batch compiles is counted on the generation that runs as the batch is admitted. When its
     * connection closed meanwhile, which over HTTP/2 the server sees at once, Undertow would not run its handler: the
     * count is released all the same, and the next restart does not wait for it.
     */
    @Test
    void aHeldRequestWhoseConnectionClosedDoesNotHoldTheNextRestart() throws Exception {
        Path gate = project.resolve("compile-gate");
        Path entered = project.resolve("compile-gate.entered");
        System.setProperty(CompileGate.GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // a request left counted would hold the restart for that long
            harness.manifest("requests.drain-timeout", "60s");
            int port = UndertowApp.properties(harness, Map.of("micronaut.server.http-version", "2.0"));
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("first"));
            harness.start();

            HttpClient http2 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/plain/x")).build();
            // the first request upgrades the connection
            assertEquals("plain first", http2.send(request, HttpResponse.BodyHandlers.ofString()).body());
            HttpResponse<String> upgraded = http2.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(HttpClient.Version.HTTP_2, upgraded.version());

            Files.writeString(gate, "");
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            awaitFile(entered);
            CompletableFuture<HttpResponse<String>> held = http2.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            Thread.sleep(500);
            assertFalse(held.isDone(), "the request is held while the batch compiles");
            // the connection of the held request closes
            http2.shutdownNow();
            assertTrue(http2.awaitTermination(Duration.ofSeconds(10)));

            Files.delete(gate);
            reload.get(30, TimeUnit.SECONDS);
            assertEquals("plain second", UndertowApp.get(port, "/plain/x"));

            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("third"));
            CompletableFuture<Void> next = CompletableFuture.runAsync(harness::reload);
            next.get(30, TimeUnit.SECONDS);
            assertEquals("plain third", UndertowApp.get(port, "/plain/x"));
        } finally {
            System.clearProperty(CompileGate.GATE);
        }
    }

    /**
     * Before the kept server started, the development server answers as the production server does before it starts;
     * a later generation, before its own start, already finds the listener of the kept server.
     */
    @Test
    void theUriOfTheServerBeforeItStarts() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.UriProbe", URI_PROBE.formatted("first"));
            harness.start();
            assertEquals("http://localhost false first", UndertowApp.get(port, "/uri"));

            harness.source("example.UriProbe", URI_PROBE.formatted("second"));
            harness.reload();
            String second = UndertowApp.get(port, "/uri");
            assertTrue(second.startsWith("http://") && second.endsWith(":" + port + " false second"), second);
        }
    }

    /**
     * A listener of the builder may replace its root handler and add listeners with handlers of their own: each
     * generation then runs a server of its own, which serves what the generation's listener configured, and whose worker
     * its WebSocket container uses.
     */
    @Test
    void aGenerationWhoseBuilderAListenerCustomisesRunsAServerOfItsOwn() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int extra = SocketUtils.findAvailableTcpPort();
            int port = UndertowApp.properties(harness, Map.of("extra.port", String.valueOf(extra)));
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.source("example.BuilderCustomizer", BUILDER_CUSTOMIZER.formatted("first"));
            harness.start();
            // a generation's own server starts after the generation, and nothing holds the requests meanwhile
            assertEquals("custom first", awaitGet(port, "/hello", "custom first"));
            assertEquals("extra first", UndertowApp.get(extra, "/"));
            assertWebSocketsUseTheWorkerOfTheServer(harness.context());

            harness.source("example.BuilderCustomizer", BUILDER_CUSTOMIZER.formatted("second"));
            harness.reload();
            assertEquals("custom second", awaitGet(port, "/hello", "custom second"));
            assertEquals("extra second", UndertowApp.get(extra, "/"));
            assertWebSocketsUseTheWorkerOfTheServer(harness.context());
            assertOneServer(harness.context());

            // without it, the next generation keeps a server again (the class changes rather than goes: a deleted
            // source can outlive its deletion by a batch)
            harness.source("example.BuilderCustomizer", "package example; public class BuilderCustomizer { }");
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("third"));
            harness.reload();
            // the kept server starts after the generation too, its listeners once it starts
            assertEquals("third", awaitGet(port, "/hello", "third"));
            assertFalse(UndertowApp.get(extra, "/").startsWith("extra"), "the listener of the customised generation is closed");
            Object kept = bean(harness.context(), KEPT_SERVER);
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("fourth"));
            harness.reload();
            ReloadTck.assertRetained(harness, kept);
            kept = null;
            assertEquals("fourth", UndertowApp.get(port, "/hello"));

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aBuilderWithAWorkerOfItsOwnServesRequests() throws Exception {
        int workers;
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.source("example.WorkerCustomizer", WORKER_CUSTOMIZER);
            harness.start();
            // the generation runs a server of its own, which starts after it
            assertEquals("first", awaitGet(port, "/hello", "first"));

            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("second"));
            harness.reload();
            assertEquals("second", awaitGet(port, "/hello", "second"));
        } finally {
            workers = TestWorkers.stop();
        }
        // past the block, so that it does not replace a failure in it
        assertEquals(2, workers, "each generation had a worker of its own");
    }

    @Test
    void requestsWaitForASlowNextGenerationAndAreAnsweredWithA503PastTheHold() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // the launcher's setting, which its request admission carries
            harness.manifest("requests.hold-timeout", "500ms");
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", UndertowApp.get(port, "/hello"));

            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("second"));
            harness.source("example.SlowStart", SLOW_START.formatted(2500));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the next generation takes 2.5 s to start: past the hold, a request to any mapping is told to retry
            HttpResponse<String> unavailable = awaitUnavailable(port, "/plain/x");
            assertEquals(503, unavailable.statusCode());
            assertEquals("1", unavailable.headers().firstValue("Retry-After").orElse(null));
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("second", UndertowApp.get(port, "/hello"));
        }
    }

    @Test
    void aPlainServletRequestMadeWhileABatchCompilesIsHeldUntilTheBatchIsAdmitted() throws Exception {
        Path gate = project.resolve("compile-gate");
        Path entered = project.resolve("compile-gate.entered");
        System.setProperty(CompileGate.GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("plain first", UndertowApp.get(port, "/plain/x"));

            // the next compilation holds until the gate file is deleted: the batch is in its compile phase, and the
            // first generation still runs
            Files.writeString(gate, "");
            harness.source("example.PlainServlet", UndertowApp.PLAIN_SERVLET.formatted("second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!Files.exists(entered)) {
                assertTrue(System.nanoTime() < deadline, "the compilation did not start");
                Thread.sleep(10);
            }
            CompletableFuture<String> held = CompletableFuture.supplyAsync(() -> UndertowApp.get(port, "/plain/x"));
            Thread.sleep(500);
            assertFalse(held.isDone(), "answered while the batch compiles: " + (held.isDone() ? held.join() : ""));

            Files.delete(gate);
            reload.get(60, TimeUnit.SECONDS);
            // admitted as the restart is about to stop the first generation, which serves it before it stops
            assertEquals("plain first", held.get(30, TimeUnit.SECONDS));
            assertEquals("plain second", UndertowApp.get(port, "/plain/x"));
        } finally {
            System.clearProperty(CompileGate.GATE);
        }
    }

    @Test
    void aChangeUnderTheServerPrefixReleasesTheServer() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.start();
            Undertow[] first = {harness.context().getBean(UndertowServer.class).getServer()};

            // the configuration changes, together with a class, so the application restarts
            harness.resource("application.properties", UndertowApp.propertiesText(port, Map.of("micronaut.server.idle-timeout", "61s")));
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("second"));
            harness.reload();

            Undertow second = harness.context().getBean(UndertowServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(running(first[0]), "the released server is stopped");
            assertEquals(port, harness.context().getBean(UndertowServer.class).getPort());
            assertEquals("second", UndertowApp.get(port, "/hello"));
            first[0] = null;
            second = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aGenerationWhoseRoutesExposeAnotherPortGetsAServerListeningOnIt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int other = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort();
            int port = UndertowApp.properties(harness, Map.of("other.port", String.valueOf(other)));
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("first"));
            harness.start();
            Undertow[] first = {harness.context().getBean(UndertowServer.class).getServer()};

            // the generation's server has a connector for the exposed port: it is kept in place of the first one
            harness.source("example.OtherController", OTHER_PORT_CONTROLLER);
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("second"));
            harness.reload();
            Undertow second = harness.context().getBean(UndertowServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(running(first[0]), "the kept server is stopped");
            assertEquals("second", UndertowApp.get(port, "/hello"));
            assertEquals("other", UndertowApp.get(other, "/other"));
            assertOneServer(harness.context());
            first[0] = null;

            // without it, the next generation's server, listening on the first port only, is kept in its place (the
            // controller changes rather than goes: a deleted source can outlive its deletion by a batch)
            harness.source("example.OtherController", OTHER_PORT_CONTROLLER.replace(", port = \"${other.port}\"", ""));
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertFalse(running(second), "the server listening on the exposed port is stopped");
            assertEquals("other", UndertowApp.get(port, "/other"));
            second = null;
            assertEquals("third", UndertowApp.get(port, "/hello"));
            Object kept = bean(harness.context(), KEPT_SERVER);
            Undertow[] third = {harness.context().getBean(UndertowServer.class).getServer()};
            harness.source("example.HelloController", UndertowApp.CONTROLLER.formatted("fourth"));
            harness.reload();
            ReloadTck.assertRetained(harness, kept);
            assertSame(third[0], harness.context().getBean(UndertowServer.class).getServer());
            kept = null;
            third[0] = null;
            assertEquals("fourth", UndertowApp.get(port, "/hello"));

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    /**
     * Each generation deploys its own context, with its own session manager: a session of the stopping generation is
     * measured in the next one, through the session cookie.
     */
    @Test
    void aContainerSessionAcrossARestart() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.SessionServlet", UndertowApp.SESSION_SERVLET.formatted("first"));
            harness.start();
            HttpClient client = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).build();
            assertEquals("first new kept", session(client, port, "?set=kept"));
            assertEquals("first existing kept", session(client, port, ""));

            harness.source("example.SessionServlet", UndertowApp.SESSION_SERVLET.formatted("second"));
            harness.reload();
            // the stopping generation's context takes its session manager with it: the next one starts a new session
            String after = session(client, port, "");
            System.out.println("Undertow container session across a restart: " + after);
            assertEquals("second new null", after);
        }
    }

    private static String session(HttpClient client, int port, String query) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/session" + query))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? response.body() : response.statusCode() + " " + response.body();
    }

    private static final String SEND_TIMEOUT_ENDPOINT = """
        package example;

        import jakarta.websocket.OnMessage;
        import jakarta.websocket.Session;
        import jakarta.websocket.server.ServerEndpoint;

        @ServerEndpoint("/echo")
        public class EchoEndpoint {
            @OnMessage
            public String echo(String message, Session session) {
                return "timeout " + session.getAsyncRemote().getSendTimeout();
            }
        }
        """;

    /**
     * In development mode an asynchronous send has no timeout, so that Undertow schedules no task that would hold a
     * retired generation, unless the configuration sets one.
     */
    @Test
    void anAsynchronousSendHasNoTimeoutUnlessOneIsConfigured() throws Exception {
        for (String configured : new String[] {null, "5s"}) {
            try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
                int port = UndertowApp.properties(harness, configured == null ? Map.of() : Map.of("micronaut.servlet.websocket.async-send-timeout", configured));
                harness.source("example.EchoEndpoint", SEND_TIMEOUT_ENDPOINT);
                harness.start();
                LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
                WebSocket socket = connect(port, events);
                socket.sendText("a", true);
                assertEquals(configured == null ? "text timeout 0" : "text timeout 5000", events.poll(10, TimeUnit.SECONDS), String.valueOf(configured));
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void aWebSocketOfTheStoppingGenerationIsClosedGoingAwayAndTheNextServesANewOne() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = UndertowApp.properties(harness, Map.of());
            harness.source("example.EchoEndpoint", UndertowApp.WEBSOCKET_ENDPOINT.formatted("first"));
            harness.start();
            LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
            WebSocket socket = connect(port, events);
            socket.sendText("a", true);
            assertEquals("text first a", events.poll(10, TimeUnit.SECONDS));
            assertWebSocketsUseTheWorkerOfTheServer(harness.context());

            harness.source("example.EchoEndpoint", UndertowApp.WEBSOCKET_ENDPOINT.formatted("second"));
            harness.reload();
            String closed = events.poll(10, TimeUnit.SECONDS);
            assertTrue(closed != null && closed.startsWith("close 1001"), "closed going away: " + closed);

            LinkedBlockingQueue<String> next = new LinkedBlockingQueue<>();
            WebSocket again = connect(port, next);
            again.sendText("b", true);
            assertEquals("text second b", next.poll(10, TimeUnit.SECONDS));
            assertWebSocketsUseTheWorkerOfTheServer(harness.context());
            again.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
            socket = null;
            again = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    private static HttpResponse<String> awaitUnavailable(int port, String path) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 503) {
                return response;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("No request was answered with a 503");
    }

    private static WebSocket connect(int port, LinkedBlockingQueue<String> events) throws Exception {
        return HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port + "/echo"), new WebSocket.Listener() {
            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                events.add("text " + data);
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                events.add("close " + statusCode + " " + reason);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                events.add("error " + error);
            }
        }).get(10, TimeUnit.SECONDS);
    }

    /**
     * In development mode the development server and the server built by the development factory replace the
     * production beans: there is one of each.
     */
    private static void assertOneServer(ApplicationContext context) {
        assertEquals(1, context.getBeansOfType(EmbeddedServer.class).size(), "one embedded server");
        assertEquals(1, context.getBeansOfType(Undertow.class).size(), "one Undertow server");
        assertEquals("io.micronaut.servlet.undertow.DevelopmentUndertowServer", context.getBean(EmbeddedServer.class).getClass().getName());
    }

    /**
     * The JSR-356 container of the generation's deployment uses the worker of the kept server, rather than the one of
     * Undertow's static default container.
     */
    private static void assertWebSocketsUseTheWorkerOfTheServer(ApplicationContext context) {
        Object container = context.getBean(WebSocketContainerHolder.class).get();
        assertTrue(container instanceof ServerWebSocketContainer, "the container of the deployment: " + container);
        assertNotNull(((ServerWebSocketContainer) container).getXnioWorker());
        assertSame(context.getBean(UndertowServer.class).getServer().getWorker(), ((ServerWebSocketContainer) container).getXnioWorker(),
            "the WebSocket container uses the worker of the running server");
    }

    /**
     * Requests the path on a new connection each time until the expected body is answered: a generation that runs a
     * server of its own starts it after the generation started, and a connection kept alive to the server of the
     * previous generation, whose worker the application gave it and which therefore stays, would be answered by it.
     *
     * @return The last answer
     */
    private static String awaitGet(int port, String path, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String answer;
        do {
            try (HttpClient client = HttpClient.newHttpClient()) {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
                answer = response.statusCode() == 200 ? response.body() : response.statusCode() + " " + response.body();
            } catch (IOException e) {
                answer = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            if (expected.equals(answer)) {
                return answer;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        return answer;
    }

    private static DevelopmentRequestGate<?> requestGate(ApplicationContext context) throws ReflectiveOperationException {
        Object kept = bean(context, KEPT_SERVER);
        Field gate = kept.getClass().getDeclaredField("gate");
        gate.setAccessible(true);
        return (DevelopmentRequestGate<?>) gate.get(kept);
    }

    private static void awaitFile(Path file) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file)) {
            assertTrue(System.nanoTime() < deadline, file + " was not created");
            Thread.sleep(10);
        }
    }

    private static boolean running(Undertow undertow) {
        return undertow.getWorker() != null;
    }

    private static Object bean(ApplicationContext context, String className) {
        try {
            return context.getBean(Class.forName(className, true, context.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new AssertionError(className + " is not on the classpath", e);
        }
    }
}
