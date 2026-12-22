package io.micronaut.servlet.websocket;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.web.router.UriRouteMatch;
import io.micronaut.websocket.WebSocketSession;
import io.micronaut.websocket.annotation.OnClose;
import io.micronaut.websocket.annotation.OnMessage;
import io.micronaut.websocket.annotation.ServerWebSocket;
import io.micronaut.websocket.context.WebSocketBean;
import io.micronaut.websocket.context.WebSocketBeanRegistry;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.websocket.CloseReason;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.scheduler.NonBlocking;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a server endpoint leaves reachable from the container's session and endpoint configuration once the session
 * closed, which a container may keep for a while longer: nothing of the application, so that in development mode a
 * retired generation can be collected.
 */
class MicronautServerEndpointReleaseTest {

    static final String TEST = "MicronautServerEndpointReleaseTest";

    static ApplicationContext context;
    static ExecutorService held;
    static CompletableFuture<Void> blocked = CompletableFuture.completedFuture(null);

    @BeforeAll
    static void start() {
        context = ApplicationContext.run(Map.of("test.name", TEST));
        held = context.getBean(ExecutorService.class, io.micronaut.inject.qualifiers.Qualifiers.byName("held"));
    }

    @AfterEach
    void unblock() {
        // a test that failed while it held the executor releases it for the next
        blocked.complete(null);
    }

    @AfterAll
    static void stop() {
        context.close();
    }

    @Test
    void theContextLeavesTheUserPropertiesAsTheSessionClosesAndIsCollectableWhileTheContainerKeepsTheSession() throws Exception {
        Upgrade upgrade = upgrade(SlowClose.class);
        SlowClose socket = (SlowClose) upgrade.bean.getTarget();
        assertTrue(upgrade.config.getUserProperties().containsKey(MicronautServerEndpoint.CONTEXT_PROPERTY),
            "a Micronaut endpoint keeps the context in the user properties while it is open");

        CompletableFuture<Void> release = block();
        MicronautServerEndpoint endpoint = upgrade.endpoint;
        TestSession session = upgrade.session;
        onNonBlockingThread(() -> endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.GOING_AWAY, "bye")));
        // the container invalidates the session once onClose returned, before the close handler completes
        upgrade.session.open = false;
        upgrade.session.invalidated = true;
        assertFalse(upgrade.config.getUserProperties().containsKey(MicronautServerEndpoint.CONTEXT_PROPERTY));
        assertFalse(upgrade.session.userProperties.containsKey(MicronautServerEndpoint.CONTEXT_PROPERTY));
        assertEquals(1, socket.closing.getCount(), "the close handler waits for its executor");

        release.complete(null);
        assertTrue(socket.closing.await(10, TimeUnit.SECONDS), "the close handler completed");

        // the container keeps the session, the configuration, its configurator and the endpoint
        WeakReference<WebSocketUpgradeContext> context = new WeakReference<>(upgrade.context);
        Kept kept = upgrade.kept();
        upgrade = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (context.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(50);
        }
        assertNull(context.get(), "the upgrade context is reachable from what the container keeps");
        assertNotNull(kept.session());
        assertNotNull(kept.config());
        assertNotNull(kept.endpoint());
    }

    @Test
    void theCloseOfASessionTheContainerInvalidatedAlreadyIsHandled() throws Exception {
        Upgrade upgrade = upgrade(InvalidatedClose.class);
        InvalidatedClose socket = (InvalidatedClose) upgrade.bean.getTarget();
        ServletWebSocketSessionRegistry registry = context.getBean(ServletWebSocketSupport.class).sessionRegistry();
        int registered = registry.getSessions().size();

        // neither the user properties nor the id of the session can be read any more
        upgrade.session.open = false;
        upgrade.session.invalidated = true;
        assertThrows(IllegalStateException.class, upgrade.session::getUserProperties);
        assertThrows(IllegalStateException.class, upgrade.session::getId);
        onNonBlockingThread(() -> upgrade.endpoint.onClose(upgrade.session, new CloseReason(CloseReason.CloseCodes.GOING_AWAY, "bye")));

        assertTrue(socket.closing.await(10, TimeUnit.SECONDS), "the close handler ran");
        assertFalse(upgrade.config.getUserProperties().containsKey(MicronautServerEndpoint.CONTEXT_PROPERTY));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry.getSessions().size() == registered && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(registered - 1, registry.getSessions().size(), "the session is no longer registered");
    }

    @Test
    void aHandlerDispatchedBeforeTheCloseIsBoundAgainstTheSessionItWasDispatchedFor() throws Exception {
        Upgrade upgrade = upgrade(SlowMessage.class);
        SlowMessage socket = (SlowMessage) upgrade.bean.getTarget();

        CompletableFuture<Void> release = block();
        onNonBlockingThread(() -> upgrade.session.receive(String.class, "hello"));
        // the endpoint drops its references as the session closes, while the handler waits for its executor
        onNonBlockingThread(() -> upgrade.endpoint.onClose(upgrade.session, new CloseReason(CloseReason.CloseCodes.GOING_AWAY, "bye")));
        assertTrue(socket.sessions.isEmpty());

        release.complete(null);
        assertTrue(socket.received.await(10, TimeUnit.SECONDS), "the handler ran");
        assertEquals(1, socket.sessions.size());
        assertNotNull(socket.sessions.get(0), "the handler is bound against the session it was dispatched for");
    }

    /**
     * Runs the given action on a non-blocking thread, as a container delivers what the endpoint handles, from which
     * {@code @ExecuteOn} handlers move to their executor, rather than running on the calling thread.
     */
    private static void onNonBlockingThread(Runnable action) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new NonBlockingThread(action);
        thread.setUncaughtExceptionHandler((t, e) -> failure.set(e));
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(thread.isAlive(), "the action returned");
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    /**
     * Occupies the executor of the handlers until the returned future completes.
     */
    private static CompletableFuture<Void> block() throws InterruptedException {
        CompletableFuture<Void> release = new CompletableFuture<>();
        blocked = release;
        CountDownLatch blocking = new CountDownLatch(1);
        held.execute(() -> {
            blocking.countDown();
            release.join();
        });
        assertTrue(blocking.await(10, TimeUnit.SECONDS));
        return release;
    }

    @SuppressWarnings("unchecked")
    private static Upgrade upgrade(Class<?> type) throws Exception {
        WebSocketBean<Object> bean = (WebSocketBean<Object>) WebSocketBeanRegistry.forServer(context).getWebSocket(type);
        UriRouteMatch<?, ?> routeMatch = (UriRouteMatch<?, ?>) Proxy.newProxyInstance(
            MicronautServerEndpointReleaseTest.class.getClassLoader(),
            new Class<?>[] {UriRouteMatch.class},
            (proxy, method, args) -> "getVariableValues".equals(method.getName()) ? Map.of() : null);
        WebSocketUpgradeContext upgradeContext = new WebSocketUpgradeContext(
            bean, HttpRequest.GET("/release"), routeMatch, context.getBean(ServletWebSocketSupport.class));
        MicronautEndpointConfigurator configurator = new MicronautEndpointConfigurator(
            upgradeContext, false, Map.of(), new HttpServerConfiguration.CorsConfiguration(), null, null);
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(MicronautServerEndpoint.class, "/release")
            .configurator(configurator)
            .build();
        // the handshake, as a container performs it
        configurator.modifyHandshake(config, null, null);
        MicronautServerEndpoint endpoint = configurator.getEndpointInstance(MicronautServerEndpoint.class);
        TestSession session = new TestSession();
        session.userProperties.putAll(config.getUserProperties());
        endpoint.onOpen(session, config);
        assertTrue(session.open, "the endpoint opened");
        return new Upgrade(upgradeContext, bean, config, endpoint, session);
    }

    private record Upgrade(WebSocketUpgradeContext context,
                           WebSocketBean<Object> bean,
                           ServerEndpointConfig config,
                           MicronautServerEndpoint endpoint,
                           TestSession session) {
        Kept kept() {
            return new Kept(config, endpoint, session);
        }
    }

    private static final class NonBlockingThread extends Thread implements NonBlocking {
        NonBlockingThread(Runnable action) {
            super(action);
        }
    }

    private record Kept(ServerEndpointConfig config, MicronautServerEndpoint endpoint, TestSession session) {
    }

    @Factory
    @Requires(property = "test.name", value = TEST)
    static class HeldExecutor {
        @Singleton
        @Named("held")
        ExecutorService held() {
            return Executors.newSingleThreadExecutor();
        }
    }

    @Requires(property = "test.name", value = TEST)
    @ServerWebSocket("/slow-close")
    static class SlowClose {
        final CountDownLatch closing = new CountDownLatch(1);

        @OnMessage
        public void message(String message) {
            // only the close matters
        }

        @OnClose
        @ExecuteOn("held")
        public void close(WebSocketSession session) {
            closing.countDown();
        }
    }

    @Requires(property = "test.name", value = TEST)
    @ServerWebSocket("/invalidated-close")
    static class InvalidatedClose {
        final CountDownLatch closing = new CountDownLatch(1);

        @OnMessage
        public void message(String message) {
            // only the close matters
        }

        @OnClose
        public void close() {
            closing.countDown();
        }
    }

    @Requires(property = "test.name", value = TEST)
    @ServerWebSocket("/slow-message")
    static class SlowMessage {
        final CountDownLatch received = new CountDownLatch(1);
        final List<WebSocketSession> sessions = new CopyOnWriteArrayList<>();

        @OnMessage
        @ExecuteOn("held")
        public void message(String message, WebSocketSession session) {
            sessions.add(session);
            received.countDown();
        }
    }
}
