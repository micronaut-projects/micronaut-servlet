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
package io.micronaut.servlet.jetty.dev;

import io.micronaut.context.ApplicationContext;
import io.micronaut.dev.tck.ReloadHarness;
import io.micronaut.dev.tck.ReloadTck;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.servlet.http.server.DevelopmentRequestGate;
import io.micronaut.servlet.jetty.JettyServer;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two generations of a Jetty application in development mode: the server, its port and its thread pool are kept, and
 * each request is served by the handlers of the running generation, Micronaut's servlet and the servlets mounted beside
 * it alike.
 */
class JettyReloadTest {

    private static final String KEPT_SERVER = "io.micronaut.servlet.jetty.RetainedJettyServer";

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

    /**
     * The system property naming the file a {@link #GATED_CONTROLLER} waits on while it exists.
     */
    private static final String REQUEST_GATE = "jetty.reload.request-gate";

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
                Path gate = Path.of(System.getProperty("jetty.reload.request-gate"));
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
     * The system property a {@link #SERVER_LISTENER} sets to whether the Jetty server it saw was started.
     */
    private static final String LISTENER_SAW_STARTED = "jetty.reload.listener-saw-started";

    /**
     * A listener of the Jetty server bean, as an application customizes the server with: it adds a bean of the
     * generation, named by the argument, to the server.
     */
    private static final String SERVER_LISTENER = """
        package example;

        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import jakarta.inject.Singleton;
        import org.eclipse.jetty.server.Server;

        @Singleton
        public class ServerListener implements BeanCreatedEventListener<Server> {
            @Override
            public Server onCreated(BeanCreatedEvent<Server> event) {
                System.setProperty("jetty.reload.listener-saw-started", String.valueOf(event.getBean().isStarted()));
                event.getBean().addBean(new Object() {
                    @Override
                    public String toString() {
                        return "generation %s";
                    }
                });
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
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", JettyApp.get(port, "/hello"));
            assertEquals("plain first", JettyApp.get(port, "/plain/x"));

            ApplicationContext first = harness.context();
            assertOneServer(first);
            Server server = first.getBean(JettyServer.class).getServer();
            assertSame(server, first.getBean(Server.class), "the Jetty server bean is the running server");
            // starting the running generation again changes nothing
            first.getBean(JettyServer.class).start();
            assertEquals("first", JettyApp.get(port, "/hello"));
            Object kept = bean(first, KEPT_SERVER);
            first = null;

            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            ReloadTck.assertRetained(harness, kept);
            ApplicationContext second = harness.context();
            assertOneServer(second);
            JettyServer secondServer = second.getBean(JettyServer.class);
            assertSame(server, secondServer.getServer(), "the Jetty server is the first generation's");
            assertSame(server, second.getBean(Server.class), "the Jetty server bean is the running, kept server");
            secondServer.start();
            assertEquals(port, secondServer.getPort());
            assertTrue(secondServer.isRunning());
            assertTrue(server.isRunning());
            // the changed controller, and the servlet that is not Micronaut's, answer on the same server
            assertEquals("second", JettyApp.get(port, "/hello"));
            assertEquals("plain second", JettyApp.get(port, "/plain/x"));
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
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.source("example.ServerListener", SERVER_LISTENER.formatted("first"));
            harness.start();
            assertEquals("false", System.getProperty(LISTENER_SAW_STARTED));
            Server server = harness.context().getBean(JettyServer.class).getServer();
            assertTrue(hasBean(server, "generation first"));

            System.clearProperty(LISTENER_SAW_STARTED);
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.source("example.ServerListener", SERVER_LISTENER.formatted("second"));
            harness.reload();
            // the server this generation built, not the kept one, which runs already
            assertEquals("false", System.getProperty(LISTENER_SAW_STARTED));
            // what the listener added to it is not lost: the generation runs the server it customized, on the same port
            Server running = harness.context().getBean(JettyServer.class).getServer();
            assertNotSame(server, running, "a customized server is the generation's own, not the kept one");
            assertSame(running, harness.context().getBean(Server.class), "the Jetty server bean is the running server");
            assertTrue(hasBean(running, "generation second"));
            assertFalse(hasBean(running, "generation first"));
            assertFalse(server.isRunning(), "the server of the previous generation is stopped");
            assertEquals("second", JettyApp.get(port, "/hello"));
            server = null;
            running = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        } finally {
            System.clearProperty(LISTENER_SAW_STARTED);
        }
    }

    @Test
    void aConnectorConfigurationDoesNotMakeTheServerDependOnItself() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int extra = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort();
            JettyApp.properties(harness, Map.of(
                "micronaut.server.jetty.connectors.extra.port", String.valueOf(extra),
                "micronaut.server.jetty.connectors.extra.ssl-enabled", "false"
            ));
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.start();
            // a connector configuration is created with the server: handing the server over does not create it
            ApplicationContext context = harness.context();
            assertSame(context.getBean(JettyServer.class).getServer(), context.getBean(Server.class));
            assertEquals(1, context.getBeansOfType(io.micronaut.servlet.jetty.JettyConfiguration.ConnectorConfiguration.class).size());
        }
    }

    @Test
    void aServletMountedInTheNextGenerationIsServedAndOneRemovedIsNot() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.start();
            String absent = JettyApp.get(port, "/plain/x");
            assertTrue(absent.startsWith("404"), absent);

            // the next generation mounts a servlet: its mapping is registered in the next generation's servlet context
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("added"));
            harness.reload();
            assertEquals("plain added", JettyApp.get(port, "/plain/x"));

            // the class stops being a servlet rather than goes: a deleted source can outlive its deletion by a batch
            harness.source("example.PlainServlet", "package example; public class PlainServlet { }");
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertEquals("third", JettyApp.get(port, "/hello"));
            String removed = JettyApp.get(port, "/plain/x");
            assertTrue(removed.startsWith("404"), removed);

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void jettysOwnStaticResourcesResolveAClasspathPathWithTheGenerationsResources() throws Exception {
        // Jetty serves no file through a symbolic link, such as /var on macOS, where the temporary directory is
        try (ReloadHarness harness = ReloadHarness.inDirectory(project.toRealPath())) {
            int port = JettyApp.properties(harness, Map.of(
                "micronaut.server.jetty.native-static-resources", "true",
                "micronaut.router.static-resources.site.paths", "classpath:site",
                "micronaut.router.static-resources.site.mapping", "/site/**"
            ));
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.resource("site/notes.txt", "notes first");
            harness.start();
            assertServedByJetty(port, "/site/notes.txt", "notes first");

            // the next generation's resources, on the kept server
            harness.resource("site/notes.txt", "notes second");
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.reload();
            assertEquals("second", JettyApp.get(port, "/hello"));
            assertServedByJetty(port, "/site/notes.txt", "notes second");

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    /**
     * A static file served by Jetty's own resource handler, which sets Last-Modified, rather than by Micronaut's
     * static resources behind the servlet, which would serve the same mapping were Jetty's to miss it.
     */
    private static void assertServedByJetty(int port, String path, String body) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals(body, response.body());
        assertTrue(response.headers().firstValue("last-modified").isPresent(), response.headers().map().toString());
    }

    @Test
    void aRequestInFlightFinishesOnTheStoppingGeneration() throws Exception {
        Path gate = project.resolve("request-gate");
        Path entered = project.resolve("request-gate.entered");
        System.setProperty(REQUEST_GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.SlowController", GATED_CONTROLLER.formatted("slow first"));
            harness.start();
            Object kept = bean(harness.context(), KEPT_SERVER);
            Object firstGeneration = currentGeneration(kept);
            Files.writeString(gate, "");
            CompletableFuture<String> inFlight = CompletableFuture.supplyAsync(() -> JettyApp.get(port, "/slow"));
            awaitFile(entered, "the request did not reach the controller");

            harness.source("example.SlowController", JettyApp.SLOW_CONTROLLER.formatted(0, "slow second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the first generation retires while its request is still in the controller: the restart drains it
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (currentGeneration(kept) == firstGeneration) {
                assertTrue(System.nanoTime() < deadline, "the first generation did not retire");
                Thread.sleep(10);
            }
            assertFalse(inFlight.isDone(), "answered before the first generation retired");
            Files.delete(gate);

            assertEquals("slow first", inFlight.get(30, TimeUnit.SECONDS), "drained on the generation it arrived on");
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("slow second", JettyApp.get(port, "/slow"));
        } finally {
            System.clearProperty(REQUEST_GATE);
        }
    }

    /**
     * The generation the kept server serves, read from it: it changes once the running generation retires.
     */
    private static Object currentGeneration(Object kept) throws ReflectiveOperationException {
        Field gate = kept.getClass().getDeclaredField("gate");
        gate.setAccessible(true);
        return ((DevelopmentRequestGate<?>) gate.get(kept)).current();
    }

    private static void awaitFile(Path file, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(file)) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }

    @Test
    void requestsWaitForASlowNextGenerationAndAreAnsweredWithA503PastTheHold() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // the launcher's setting, which its request admission carries
            harness.manifest("requests.hold-timeout", "500ms");
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("first", JettyApp.get(port, "/hello"));

            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.source("example.SlowStart", SLOW_START.formatted(2500));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            // the next generation takes 2.5 s to start: past the hold, a request to any mapping is told to retry
            HttpResponse<String> unavailable = awaitUnavailable(port, "/plain/x");
            assertEquals(503, unavailable.statusCode());
            assertEquals("1", unavailable.headers().firstValue("Retry-After").orElse(null));
            reload.get(60, TimeUnit.SECONDS);
            assertEquals("second", JettyApp.get(port, "/hello"));
        }
    }

    @Test
    void aPlainServletRequestMadeWhileABatchCompilesIsHeldUntilTheBatchIsAdmitted() throws Exception {
        Path gate = project.resolve("compile-gate");
        Path entered = project.resolve("compile-gate.entered");
        System.setProperty(CompileGate.GATE, gate.toString());
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("first"));
            harness.start();
            assertEquals("plain first", JettyApp.get(port, "/plain/x"));

            // the next compilation holds until the gate file is deleted: the batch is in its compile phase, and the
            // first generation still runs
            Files.writeString(gate, "");
            harness.source("example.PlainServlet", JettyApp.PLAIN_SERVLET.formatted("second"));
            CompletableFuture<Void> reload = CompletableFuture.runAsync(harness::reload);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!Files.exists(entered)) {
                assertTrue(System.nanoTime() < deadline, "the compilation did not start");
                Thread.sleep(10);
            }
            CompletableFuture<String> held = CompletableFuture.supplyAsync(() -> JettyApp.get(port, "/plain/x"));
            Thread.sleep(500);
            assertFalse(held.isDone(), "answered while the batch compiles: " + (held.isDone() ? held.join() : ""));

            Files.delete(gate);
            reload.get(60, TimeUnit.SECONDS);
            // admitted as the restart is about to stop the first generation, which serves it before it stops
            assertEquals("plain first", held.get(30, TimeUnit.SECONDS));
            assertEquals("plain second", JettyApp.get(port, "/plain/x"));
        } finally {
            System.clearProperty(CompileGate.GATE);
        }
    }

    @Test
    void aChangeUnderTheServerPrefixReleasesTheServer() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.start();
            Server[] first = {harness.context().getBean(JettyServer.class).getServer()};

            // the configuration changes, together with a class, so the application restarts
            harness.resource("application.properties", JettyApp.propertiesText(port, Map.of("micronaut.server.jetty.http.request-header-size", "16384")));
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.reload();

            Server second = harness.context().getBean(JettyServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(first[0].isRunning(), "the released server is stopped");
            assertEquals(port, harness.context().getBean(JettyServer.class).getPort());
            assertEquals("second", JettyApp.get(port, "/hello"));
            first[0] = null;
            second = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aGenerationWhoseRoutesExposeAnotherPortRunsAServerOfItsOwn() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int other = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort();
            int port = JettyApp.properties(harness, Map.of("other.port", String.valueOf(other)));
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("first"));
            harness.start();
            Server[] first = {harness.context().getBean(JettyServer.class).getServer()};

            // the production server adds a connector for the exposed port once built: it is not kept
            harness.source("example.OtherController", OTHER_PORT_CONTROLLER);
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.reload();
            Server second = harness.context().getBean(JettyServer.class).getServer();
            assertNotSame(first[0], second);
            assertFalse(first[0].isRunning(), "the kept server is stopped");
            assertEquals("second", JettyApp.get(port, "/hello"));
            assertEquals("other", JettyApp.get(other, "/other"));
            assertOneServer(harness.context());
            first[0] = null;

            // without it, the next generation keeps a server again
            harness.deleteSource("example.OtherController");
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("third"));
            harness.reload();
            assertFalse(second.isRunning(), "the generation's own server is stopped");
            second = null;
            assertEquals("third", JettyApp.get(port, "/hello"));
            Object kept = bean(harness.context(), KEPT_SERVER);
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("fourth"));
            harness.reload();
            ReloadTck.assertRetained(harness, kept);
            kept = null;
            assertEquals("fourth", JettyApp.get(port, "/hello"));

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aWebSocketOfTheStoppingGenerationIsClosedGoingAwayAndTheNextServesANewOne() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of());
            harness.source("example.EchoEndpoint", JettyApp.WEBSOCKET_ENDPOINT.formatted("first"));
            harness.start();
            LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
            WebSocket socket = connect(port, events);
            socket.sendText("a", true);
            assertEquals("text first a", events.poll(10, TimeUnit.SECONDS));

            harness.source("example.EchoEndpoint", JettyApp.WEBSOCKET_ENDPOINT.formatted("second"));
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

    private static boolean hasBean(Server server, String name) {
        return server.getBeans().stream().anyMatch(bean -> name.equals(bean.toString()));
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
        assertEquals(1, context.getBeansOfType(Server.class).size(), "one Jetty server");
        assertEquals("io.micronaut.servlet.jetty.DevelopmentJettyServer", context.getBean(EmbeddedServer.class).getClass().getName());
    }

    private static Object bean(ApplicationContext context, String className) {
        try {
            return context.getBean(Class.forName(className, true, context.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new AssertionError(className + " is not on the classpath", e);
        }
    }
}
