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
package io.micronaut.servlet.tomcat.dev;

import io.micronaut.context.ApplicationContext;
import io.micronaut.dev.tck.ReloadHarness;
import io.micronaut.dev.tck.ReloadTck;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.servlet.tomcat.TomcatServer;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two generations of a Tomcat application in development mode: the server, its port and its thread pool are kept, and
 * each request is served by the handlers of the running generation, Micronaut's servlet and the servlets mounted beside
 * it alike.
 */
class TomcatReloadTest {

    private static final String KEPT_SERVER = "io.micronaut.servlet.tomcat.RetainedTomcatServer";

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

    private static final String FAILING_LISTENER = """
        package example;

        import jakarta.servlet.ServletContextEvent;
        import jakarta.servlet.ServletContextListener;
        import jakarta.servlet.annotation.WebListener;

        @WebListener
        public class FailingListener implements ServletContextListener {
            @Override
            public void contextInitialized(ServletContextEvent event) {
                %s
            }
        }
        """;

    /**
     * The system property naming the file a {@link #GATED_CONTROLLER} waits on while it exists.
     */
    private static final String REQUEST_GATE = "tomcat.reload.request-gate";

    /**
     * A controller that marks its entry with a file beside the gate, then answers once the gate file is deleted.
     */
    private static final String GATED_CONTROLLER = """
        package example;

        import io.micronaut.http.annotation.Controller;
        import io.micronaut.http.annotation.Get;
        import io.micronaut.http.annotation.Produces;
        import io.micronaut.http.MediaType;
        import io.micronaut.scheduling.TaskExecutors;
        import io.micronaut.scheduling.annotation.ExecuteOn;
        import java.nio.file.Files;
        import java.nio.file.Path;

        @Controller("/slow")
        public class SlowController {
            @Get
            @Produces(MediaType.TEXT_PLAIN)
            @ExecuteOn(TaskExecutors.BLOCKING)
            public String slow() throws Exception {
                Path gate = Path.of(System.getProperty("tomcat.reload.request-gate"));
                Files.writeString(Path.of(gate + ".entered"), "");
                long deadline = System.nanoTime() + 60_000_000_000L;
                while (Files.exists(gate) && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                return "%s";
            }
        }
        """;

    /**
     * The system property a {@link #SERVER_LISTENER} sets to whether the Tomcat server it saw was started.
     */
    private static final String LISTENER_SAW_STARTED = "tomcat.reload.listener-saw-started";

    /**
     * A listener of the Tomcat server bean, as an application customizes the server with: it marks the server it sees
     * with the generation that built it, as the route of its engine.
     */
    private static final String SERVER_LISTENER = """
        package example;

        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import jakarta.inject.Singleton;
        import org.apache.catalina.startup.Tomcat;

        @Singleton
        public class ServerListener implements BeanCreatedEventListener<Tomcat> {
            @Override
            public Tomcat onCreated(BeanCreatedEvent<Tomcat> event) {
                System.setProperty("tomcat.reload.listener-saw-started",
                    String.valueOf(event.getBean().getServer().getState().isAvailable()));
                event.getBean().getEngine().setJvmRoute("generation-%s");
                return event.getBean();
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

    @TempDir
    Path project;

    @Test
    void aRestartKeepsTheServerAndTheChangedControllerAndServletAnswerOnIt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", TomcatApp.get(port, "/hello"));
            assertEquals("plain first", TomcatApp.get(port, "/plain/x"));

            ApplicationContext first = harness.context();
            assertOneServer(first);
            Tomcat server = first.getBean(TomcatServer.class).getServer();
            assertSame(server, first.getBean(Tomcat.class), "the Tomcat server bean is the running server");
            // starting the running generation again changes nothing
            first.getBean(TomcatServer.class).start();
            assertEquals("first", TomcatApp.get(port, "/hello"));
            Object kept = bean(first, KEPT_SERVER);
            first = null;

            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            ReloadTck.assertRetained(harness, kept);
            ApplicationContext second = harness.context();
            assertOneServer(second);
            TomcatServer secondServer = second.getBean(TomcatServer.class);
            assertSame(server, secondServer.getServer(), "the Tomcat server is the first generation's");
            assertSame(server, second.getBean(Tomcat.class), "the Tomcat server bean is the running, kept server");
            secondServer.start();
            assertEquals(port, secondServer.getPort());
            assertTrue(secondServer.isRunning());
            assertTrue(running(server));
            // the changed controller, and the servlet that is not Micronaut's, answer on the same server
            assertEquals("second", TomcatApp.get(port, "/hello"));
            assertEquals("plain second", TomcatApp.get(port, "/plain/x"));
            second = null;
            secondServer = null;
            server = null;
            kept = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aListenerOfTheServerBeanSeesAndCustomizesTheServerTheGenerationBuilt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.source("example.ServerListener", SERVER_LISTENER.formatted("first"));
            harness.start();
            assertEquals("false", System.getProperty(LISTENER_SAW_STARTED));
            Tomcat[] first = {harness.context().getBean(TomcatServer.class).getServer()};

            System.clearProperty(LISTENER_SAW_STARTED);
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.source("example.ServerListener", SERVER_LISTENER.formatted("second"));
            harness.reload();
            // the server this generation built, not one another generation started
            assertEquals("false", System.getProperty(LISTENER_SAW_STARTED));
            Tomcat running = harness.context().getBean(TomcatServer.class).getServer();
            // what the listener customizes on the server would not reach a kept one: the generation runs its own
            assertNotSame(first[0], running);
            assertSame(running, harness.context().getBean(Tomcat.class), "the Tomcat server bean is the running server");
            assertEquals("generation-second", running.getEngine().getJvmRoute());
            assertFalse(running(first[0]), "the previous server is stopped");
            assertEquals("second", TomcatApp.get(port, "/hello"));
            first[0] = null;
            running = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        } finally {
            System.clearProperty(LISTENER_SAW_STARTED);
        }
    }

    @Test
    void aServletMountedInTheNextGenerationIsServedAndOneRemovedIsNot() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.start();
            String absent = TomcatApp.get(port, "/plain/x");
            assertTrue(absent.startsWith("404"), absent);

            // the next generation mounts a servlet: its mapping is registered in the next generation's servlet context
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("added"));
            harness.reload();
            assertEquals("plain added", TomcatApp.get(port, "/plain/x"));

            // the class stops being a servlet rather than goes: a deleted source can outlive its deletion by a batch
            harness.source("example.PlainServlet", "package example; public class PlainServlet { }");
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertEquals("third", TomcatApp.get(port, "/hello"));
            String removed = TomcatApp.get(port, "/plain/x");
            assertTrue(removed.startsWith("404"), removed);

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aRequestInFlightFinishesOnTheStoppingGeneration() throws Exception {
        Path gate = project.resolve("request-gate");
        Path entered = project.resolve("request-gate.entered");
        System.setProperty(REQUEST_GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.SlowController", GATED_CONTROLLER.formatted("slow first"));
            harness.start();
            Object kept = bean(harness.context(), KEPT_SERVER);
            Object firstGeneration = currentGeneration(kept);
            assertNotNull(firstGeneration);
            Files.writeString(gate, "");
            CompletableFuture<String> inFlight = CompletableFuture.supplyAsync(() -> TomcatApp.get(port, "/slow"));
            awaitFile(entered, "the request did not reach the controller");
            // starting the running generation again keeps it, and the request it counts
            harness.context().getBean(EmbeddedServer.class).start();
            assertSame(firstGeneration, currentGeneration(kept));

            harness.source("example.SlowController", TomcatApp.SLOW_CONTROLLER.formatted(0, "slow second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the first generation retires while its request is still in the controller: the restart drains it
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (currentGeneration(kept) == firstGeneration) {
                assertTrue(System.nanoTime() < deadline, "the first generation did not retire");
                Thread.sleep(10);
            }
            Thread.sleep(200);
            assertFalse(inFlight.isDone(), "answered before the first generation drained: " + (inFlight.isDone() ? inFlight.join() : ""));
            Files.delete(gate);

            assertEquals("slow first", inFlight.get(30, TimeUnit.SECONDS), "drained on the generation it arrived on");
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("slow second", TomcatApp.get(port, "/slow"));
            kept = null;
            firstGeneration = null;
        } finally {
            System.clearProperty(REQUEST_GATE);
        }
    }

    @Test
    void aTraceRequestHeldWhileNoContextIsDeployedIsRefusedAsTomcatRefusesIt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            Tomcat[] server = {harness.context().getBean(Tomcat.class)};
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest trace = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/plain/x"))
                .timeout(Duration.ofSeconds(30)).method("TRACE", HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(405, client.send(trace, HttpResponse.BodyHandlers.ofString()).statusCode());

            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("second"));
            harness.source("example.SlowStart", SLOW_START.formatted(1500));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the first generation's context is removed, and the next one's not deployed yet: Tomcat maps the request
            // to no context, and the gate maps it once the next generation runs
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (server[0].getHost().findChildren().length > 0) {
                assertTrue(System.nanoTime() < deadline, "the first generation's context was not removed");
                Thread.sleep(5);
            }
            HttpResponse<String> held = client.send(trace, HttpResponse.BodyHandlers.ofString());
            reload.get(60, TimeUnit.SECONDS);
            assertEquals(405, held.statusCode(), held.body());
            assertEquals("plain second", TomcatApp.get(port, "/plain/x"));
            server[0] = null;
        }
    }

    @Test
    void aServerWhosePortIsInUseFailsToStartAndTheNextGenerationStartsOnceItIsFree() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            harness.timeout(Duration.ofSeconds(15));
            int port;
            try (ServerSocket occupied = new ServerSocket()) {
                // the address the connector binds
                occupied.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                port = occupied.getLocalPort();
                TomcatApp.configuration(port, Map.of()).forEach(harness::property);
                harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
                harness.start();
                // the connector cannot bind the port: the generation does not start, rather than run without it
                assertTrue(harness.runtime().isStartFailed(), "the generation started without its connector");
            }

            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.reload();
            assertEquals("second", TomcatApp.get(port, "/hello"));
            assertTrue(harness.context().getBean(TomcatServer.class).isRunning());
        }
    }

    @Test
    void aFreshlyBuiltServerWhoseContextFailsToStartDoesNotRunAndTheNextGenerationStarts() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            harness.timeout(Duration.ofSeconds(15));
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.FailingListener", FAILING_LISTENER.formatted("throw new IllegalStateException(\"broken\");"));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.start();
            // the context of the server the generation built fails to start: the generation does not start either
            assertTrue(harness.runtime().isStartFailed(), "the generation started without its context");
            String unavailable = TomcatApp.get(port, "/hello");
            assertTrue(unavailable.startsWith("ConnectException") || unavailable.startsWith("503"), unavailable);

            harness.source("example.FailingListener", FAILING_LISTENER.formatted(""));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.reload();
            assertEquals("second", TomcatApp.get(port, "/hello"));
        }
    }

    @Test
    void requestsWaitForASlowNextGenerationAndAreAnsweredWithA503PastTheHold() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // the launcher's setting, which its request admission carries
            harness.manifest("requests.hold-timeout", "500ms");
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", TomcatApp.get(port, "/hello"));

            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.source("example.SlowStart", SLOW_START.formatted(2500));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the next generation takes 2.5 s to start: past the hold, a request to any mapping is told to retry
            HttpResponse<String> unavailable = awaitUnavailable(port, "/plain/x");
            assertEquals(503, unavailable.statusCode());
            assertEquals("1", unavailable.headers().firstValue("Retry-After").orElse(null));
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("second", TomcatApp.get(port, "/hello"));
        }
    }

    @Test
    void aPlainServletRequestMadeWhileABatchCompilesIsHeldUntilTheBatchIsAdmitted() throws Exception {
        Path gate = project.resolve("compile-gate");
        Path entered = project.resolve("compile-gate.entered");
        System.setProperty(CompileGate.GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("plain first", TomcatApp.get(port, "/plain/x"));

            // the next compilation holds until the gate file is deleted: the batch is in its compile phase, and the
            // first generation still runs
            Files.writeString(gate, "");
            harness.source("example.PlainServlet", TomcatApp.PLAIN_SERVLET.formatted("second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!Files.exists(entered)) {
                assertTrue(System.nanoTime() < deadline, "the compilation did not start");
                Thread.sleep(10);
            }
            CompletableFuture<String> held = CompletableFuture.supplyAsync(() -> TomcatApp.get(port, "/plain/x"));
            Thread.sleep(500);
            assertFalse(held.isDone(), "answered while the batch compiles: " + (held.isDone() ? held.join() : ""));

            Files.delete(gate);
            reload.get(60, TimeUnit.SECONDS);
            // admitted as the restart is about to stop the first generation, which serves it before it stops
            assertEquals("plain first", held.get(30, TimeUnit.SECONDS));
            assertEquals("plain second", TomcatApp.get(port, "/plain/x"));
        } finally {
            System.clearProperty(CompileGate.GATE);
        }
    }

    @Test
    void aGenerationWhoseContextFailsToStartLeavesTheKeptHostToTheNextOne() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            harness.timeout(Duration.ofSeconds(20));
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.start();
            assertEquals("first", TomcatApp.get(port, "/hello"));

            // the next generation's context fails to start: its listener throws
            harness.source("example.FailingListener", FAILING_LISTENER.formatted("throw new IllegalStateException(\"broken\");"));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            // the generation does not start, as its context does not
            IllegalStateException failed = assertThrows(IllegalStateException.class, harness::reload);
            assertTrue(causes(failed).contains("of the generation did not start"), causes(failed));

            // corrected, the following generation deploys its context in the kept host
            harness.source("example.FailingListener", FAILING_LISTENER.formatted(""));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertEquals("third", TomcatApp.get(port, "/hello"));
        }
    }

    @Test
    void aChangeUnderTheServerPrefixReleasesTheServer() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.start();
            Tomcat[] first = {harness.context().getBean(TomcatServer.class).getServer()};

            // the configuration changes, together with a class, so the application restarts
            harness.resource("application.properties", TomcatApp.propertiesText(port, Map.of("micronaut.server.tomcat.max-parameter-count", "2000")));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.reload();

            Tomcat second = harness.context().getBean(TomcatServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(running(first[0]), "the released server is stopped");
            assertEquals(port, harness.context().getBean(TomcatServer.class).getPort());
            assertEquals("second", TomcatApp.get(port, "/hello"));
            first[0] = null;
            second = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aGenerationWhoseRoutesExposeAnotherPortGetsAServerListeningOnIt() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int other = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort();
            int port = TomcatApp.properties(harness, Map.of("other.port", String.valueOf(other)));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("first"));
            harness.start();
            Tomcat[] first = {harness.context().getBean(TomcatServer.class).getServer()};

            // the generation's server has a connector for the exposed port: it is kept in place of the first one
            harness.source("example.OtherController", OTHER_PORT_CONTROLLER);
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("second"));
            harness.reload();
            Tomcat second = harness.context().getBean(TomcatServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(running(first[0]), "the kept server is stopped");
            assertEquals("second", TomcatApp.get(port, "/hello"));
            assertEquals("other", TomcatApp.get(other, "/other"));
            assertOneServer(harness.context());
            first[0] = null;

            // without it, the next generation's server, listening on the first port only, is kept in its place (the
            // controller changes rather than goes: a deleted source can outlive its deletion by a batch)
            harness.source("example.OtherController", OTHER_PORT_CONTROLLER.replace(", port = \"${other.port}\"", ""));
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertFalse(running(second), "the server listening on the exposed port is stopped");
            assertEquals("other", TomcatApp.get(port, "/other"));
            second = null;
            assertEquals("third", TomcatApp.get(port, "/hello"));
            Object kept = bean(harness.context(), KEPT_SERVER);
            Tomcat[] third = {harness.context().getBean(TomcatServer.class).getServer()};
            harness.source("example.HelloController", TomcatApp.CONTROLLER.formatted("fourth"));
            harness.reload();
            ReloadTck.assertRetained(harness, kept);
            assertSame(third[0], harness.context().getBean(TomcatServer.class).getServer());
            kept = null;
            third[0] = null;
            assertEquals("fourth", TomcatApp.get(port, "/hello"));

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
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.SessionServlet", TomcatApp.SESSION_SERVLET.formatted("first"));
            harness.start();
            HttpClient client = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).build();
            assertEquals("first new kept", session(client, port, "?set=kept"));
            assertEquals("first existing kept", session(client, port, ""));

            harness.source("example.SessionServlet", TomcatApp.SESSION_SERVLET.formatted("second"));
            harness.reload();
            // the stopping generation's context takes its session manager with it: the next one starts a new session
            String after = session(client, port, "");
            System.out.println("Tomcat container session across a restart: " + after);
            assertEquals("second new null", after);
        }
    }

    private static String session(HttpClient client, int port, String query) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/session" + query))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? response.body() : response.statusCode() + " " + response.body();
    }

    @Test
    void aWebSocketOfTheStoppingGenerationIsClosedGoingAwayAndTheNextServesANewOne() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.source("example.EchoEndpoint", TomcatApp.WEBSOCKET_ENDPOINT.formatted("first"));
            harness.start();
            LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
            WebSocket socket = connect(port, events);
            socket.sendText("a", true);
            assertEquals("text first a", events.poll(10, TimeUnit.SECONDS));

            harness.source("example.EchoEndpoint", TomcatApp.WEBSOCKET_ENDPOINT.formatted("second"));
            harness.reload();
            String closed = events.poll(10, TimeUnit.SECONDS);
            assertTrue(closed != null && closed.startsWith("close 1001"), "closed going away: " + closed);

            LinkedBlockingQueue<String> next = new LinkedBlockingQueue<>();
            WebSocket again = connect(port, next);
            again.sendText("b", true);
            assertEquals("text second b", next.poll(10, TimeUnit.SECONDS));
            again.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
            socket = null;
            again = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    /**
     * The generation the kept server serves, read from its gate: it changes once the running generation retires.
     */
    private static Object currentGeneration(Object kept) throws ReflectiveOperationException {
        Field gate = kept.getClass().getDeclaredField("gate");
        gate.setAccessible(true);
        Object value = gate.get(kept);
        return value.getClass().getMethod("current").invoke(value);
    }

    private static String causes(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private static void awaitFile(Path file, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file)) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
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
        assertEquals(1, context.getBeansOfType(Tomcat.class).size(), "one Tomcat server");
        assertEquals("io.micronaut.servlet.tomcat.DevelopmentTomcatServer", context.getBean(EmbeddedServer.class).getClass().getName());
    }

    private static boolean running(Tomcat tomcat) {
        return tomcat.getServer().getState().isAvailable();
    }

    private static Object bean(ApplicationContext context, String className) {
        try {
            return context.getBean(Class.forName(className, true, context.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new AssertionError(className + " is not on the classpath", e);
        }
    }
}
