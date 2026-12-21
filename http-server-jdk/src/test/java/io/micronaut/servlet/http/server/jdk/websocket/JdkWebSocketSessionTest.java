package io.micronaut.servlet.http.server.jdk.websocket;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import io.micronaut.http.server.HttpServerConfiguration;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EncodeException;
import jakarta.websocket.Encoder;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdkWebSocketSessionTest {

    private final JdkServerContainer container = new JdkServerContainer(
        new JdkWebSocketCapability(new HttpServerConfiguration()), new HttpServerConfiguration(), null);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final AtomicBoolean aborted = new AtomicBoolean();
    private final List<String> events = new ArrayList<>();

    @AfterEach
    void close() {
        container.close();
    }

    @Test
    void deliversTheMessagesToTheHandlersOfTheirType() throws Exception {
        byte[] frames = concat(
            text("hello"),
            WebSocketFrameDecoderTest.frame(true, 0x2, new byte[] {1, 2}),
            WebSocketFrameDecoderTest.frame(true, 0x9, new byte[] {7}),
            WebSocketFrameDecoderTest.frame(true, 0xA, new byte[] {8}),
            closeFrame(1000, "bye"));
        JdkWebSocketSession session = session(frames, ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> {
            s.addMessageHandler(String.class, (MessageHandler.Whole<String>) text -> {
                events.add("text:" + text);
                try {
                    s.getBasicRemote().sendText("echo:" + text);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            s.addMessageHandler(byte[].class, (MessageHandler.Partial<byte[]>) (bytes, last) -> events.add("binary:" + bytes.length + ":" + last));
            s.addMessageHandler(PongMessage.class, (MessageHandler.Whole<PongMessage>) pong -> events.add("pong:" + pong.getApplicationData().get()));
        });

        session.run();

        assertEquals(List.of("open", "text:hello", "binary:2:true", "pong:8", "close:1000:bye"), events);
        List<int[]> written = opcodes();
        assertEquals(List.of(0x1, 0xA, 0x8), written.stream().map(f -> f[0]).toList());
        assertFalse(session.isOpen());
        assertTrue(session.isCloseSent());
    }

    @Test
    void readersStreamsAndBuffersReceiveTheirMessages() {
        byte[] frames = concat(text("abc"), WebSocketFrameDecoderTest.frame(true, 0x2, new byte[] {1, 2, 3}), closeFrame(1001, ""));
        session(frames, ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> {
            s.addMessageHandler(Reader.class, (MessageHandler.Whole<Reader>) reader -> events.add("reader"));
            s.addMessageHandler(InputStream.class, (MessageHandler.Whole<InputStream>) stream -> events.add("stream"));
        }).run();
        assertEquals(List.of("open", "reader", "stream", "close:1001:"), events);

        events.clear();
        out.reset();
        session(concat(WebSocketFrameDecoderTest.frame(true, 0x2, new byte[] {1}), closeFrame(1000, "")),
            ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(),
            s -> s.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buffer -> {
                events.add("buffer:" + buffer.remaining());
                throw new IllegalStateException("handler failed");
            })).run();
        assertEquals(List.of("open", "buffer:1", "error:handler failed", "close:1000:"), events);
    }

    @Test
    void aMessageWithoutAHandlerClosesTheSession() {
        session(text("x"), ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { }).run();
        assertEquals(List.of("open", "close:1006:"), events);
        assertEquals(0x8, opcodes().get(0)[0]);

        events.clear();
        out.reset();
        session(WebSocketFrameDecoderTest.frame(true, 0x2, new byte[] {1}), ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { }).run();
        assertEquals(0x8, opcodes().get(0)[0]);
    }

    @Test
    void anEndpointThatFailsToOpenIsClosed() {
        session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> {
            throw new IllegalStateException("cannot open");
        }).run();
        assertEquals(List.of("open", "error:cannot open", "close:1011:Endpoint failed to open"), events);
    }

    @Test
    void anEndOfTheStreamClosesAbnormally() {
        session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { }).run();
        assertEquals(List.of("open", "close:1006:"), events);
    }

    @Test
    void aProtocolErrorClosesTheSession() {
        // a reserved opcode
        session(WebSocketFrameDecoderTest.frame(true, 0x3, new byte[0]), ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { }).run();
        assertEquals("open", events.get(0));
        assertEquals("close:1002", events.get(1).substring(0, 10));
    }

    @Test
    void handlersAreRegisteredOncePerKind() {
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        MessageHandler.Whole<String> text = new TextHandler();
        session.addMessageHandler(text);
        assertThrows(IllegalStateException.class, () -> session.addMessageHandler(String.class, (MessageHandler.Whole<String>) t -> { }));
        MessageHandler.Whole<List<String>> generic = new ListHandler();
        assertThrows(IllegalStateException.class, () -> session.addMessageHandler(generic));
        assertThrows(IllegalStateException.class, () -> session.addMessageHandler((MessageHandler.Whole<Object>) o -> { }));
        assertThrows(IllegalStateException.class, () -> session.addMessageHandler(Reader.class, (MessageHandler.Partial<Reader>) (r, l) -> { }));
        assertThrows(IllegalStateException.class, () -> session.addMessageHandler(PongMessage.class, (MessageHandler.Partial<PongMessage>) (r, l) -> { }));
        MessageHandler.Whole<ByteBuffer> binary = b -> { };
        MessageHandler.Whole<PongMessage> pong = p -> { };
        session.addMessageHandler(ByteBuffer.class, binary);
        session.addMessageHandler(PongMessage.class, pong);
        assertEquals(3, session.getMessageHandlers().size());
        session.removeMessageHandler(text);
        session.removeMessageHandler(binary);
        session.removeMessageHandler(pong);
        assertTrue(session.getMessageHandlers().isEmpty());
    }

    @Test
    void theSessionDescribesItsConnection() throws Exception {
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build();
        config.getUserProperties().put("k", "v");
        JdkWebSocketSession session = session(new byte[0], config, s -> { });
        assertEquals("1", session.getId());
        assertEquals("JdkWebSocketSession[1]", session.toString());
        assertEquals("13", session.getProtocolVersion());
        assertEquals("proto", session.getNegotiatedSubprotocol());
        assertTrue(session.getNegotiatedExtensions().isEmpty());
        assertFalse(session.isSecure());
        assertTrue(session.isOpen());
        assertEquals(URI.create("ws://example.com/chat/1?a=b"), session.getRequestURI());
        assertEquals("a=b", session.getQueryString());
        assertEquals(List.of("b"), session.getRequestParameterMap().get("a"));
        assertEquals(Map.of("id", "1"), session.getPathParameters());
        assertEquals("v", session.getUserProperties().get("k"));
        assertNull(session.getUserPrincipal());
        assertTrue(session.getOpenSessions().isEmpty());
        assertEquals(container, session.getContainer());
        session.setMaxBinaryMessageBufferSize(10);
        session.setMaxTextMessageBufferSize(11);
        assertEquals(10, session.getMaxBinaryMessageBufferSize());
        assertEquals(11, session.getMaxTextMessageBufferSize());
        session.setMaxIdleTimeout(100_000);
        assertEquals(100_000, session.getMaxIdleTimeout());
        session.setMaxIdleTimeout(0);

        session.close();
        assertFalse(session.isOpen());
        // a second close does nothing
        session.close();
        assertEquals(1, opcodes().size());
    }

    @Test
    void anAbnormalCloseDropsTheConnection() throws IOException {
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        session.close(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY, ""));
        assertTrue(aborted.get());
        assertEquals(0, out.size());
    }

    @Test
    void goingAwaySendsAClose() {
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        session.goingAway();
        assertTrue(session.isCloseSent());
        session.abort();
        assertTrue(aborted.get());
    }

    @Test
    void stoppingDropsASessionWhosePeerDoesNotAnswerTheClose() {
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        container.addSession(session);

        container.close();

        // the close went out, the peer never answered it: the session is dropped after the grace period
        assertTrue(session.isCloseSent());
        assertTrue(aborted.get());
        container.removeSession(session);
    }

    @Test
    void anIdleSessionIsClosed() throws Exception {
        container.setDefaultMaxSessionIdleTimeout(50);
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        container.setDefaultMaxSessionIdleTimeout(0);
        session.setMaxIdleTimeout(50);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!session.isCloseSent() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(session.isCloseSent());
        assertFalse(session.isOpen());
    }

    @Test
    void theRemotesWriteFrames() throws Exception {
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(Endpoint.class, "/chat")
            .encoders(List.of(TextEncoder.class, BinaryEncoder.class)).build();
        JdkWebSocketSession session = session(new byte[0], config, s -> { });
        var basic = session.getBasicRemote();
        basic.sendText("a");
        basic.sendBinary(ByteBuffer.wrap(new byte[] {1}));
        basic.sendText("b", false);
        basic.sendText("c", true);
        basic.sendBinary(ByteBuffer.wrap(new byte[] {2}), true);
        basic.sendPing(ByteBuffer.wrap(new byte[] {3}));
        basic.sendPong(null);
        assertThrows(IllegalArgumentException.class, () -> basic.sendPing(ByteBuffer.allocate(126)));
        basic.sendObject("s");
        basic.sendObject(new byte[] {4});
        basic.sendObject(ByteBuffer.wrap(new byte[] {5}));
        basic.sendObject(new StringBuilder("sb"));
        basic.sendObject(List.of(1));
        basic.sendObject(42);
        try (OutputStream stream = basic.getSendStream()) {
            stream.write(6);
        }
        try (Writer writer = basic.getSendWriter()) {
            writer.write("w");
        }
        assertThrows(EncodeException.class, () -> basic.sendObject(new Object()));
        basic.setBatchingAllowed(true);
        assertFalse(basic.getBatchingAllowed());
        basic.flushBatch();

        var async = session.getAsyncRemote();
        async.setSendTimeout(10_000);
        assertEquals(10_000, async.getSendTimeout());
        async.sendText("x").get(5, TimeUnit.SECONDS);
        async.sendBinary(ByteBuffer.wrap(new byte[] {7})).get(5, TimeUnit.SECONDS);
        async.sendObject("y").get(5, TimeUnit.SECONDS);
        List<Boolean> results = new ArrayList<>();
        async.sendText("z", result -> results.add(result.isOK()));
        async.sendBinary(ByteBuffer.wrap(new byte[] {8}), result -> results.add(result.isOK()));
        async.sendObject(new Object(), result -> results.add(result.isOK()));
        async.setSendTimeout(0);
        async.sendText("t", result -> {
            throw new IllegalStateException("handler failed");
        });
        assertThrows(IllegalArgumentException.class, () -> async.sendText("n", null));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (results.size() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(List.of(true, true, false), results);
        session.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, "done"));
        assertThrows(IOException.class, () -> basic.sendText("late"));
        assertTrue(opcodes().size() > 15);
    }

    @Test
    void aClosedContainerSchedulesNothing() throws Exception {
        container.close();
        AtomicBoolean ran = new AtomicBoolean();
        var future = container.schedule(() -> ran.set(true), 1);
        assertTrue(future.isDone());
        Thread.sleep(50);
        assertFalse(ran.get());
    }

    @Test
    void anEncoderThatFailsFailsTheSend() {
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(Endpoint.class, "/chat")
            .encoders(List.of(FailingEncoder.class, TextStreamEncoder.class, BinaryStreamEncoder.class, BrokenEncoder.class)).build();
        JdkWebSocketSession session = session(new byte[0], config, s -> { });
        EncodeException failed = assertThrows(EncodeException.class, () -> session.encode(1L));
        assertEquals("fails", failed.getMessage());
        EncodeException wrapped = assertThrows(EncodeException.class, () -> session.encode(1.5d));
        assertInstanceOf(IllegalStateException.class, wrapped.getCause());
        assertDoesEncode("ts", session, new StringBuilder("ts"));
        assertInstanceOf(ByteBuffer.class, assertDoesEncode(null, session, List.of()));
        assertEquals("true", assertDoesEncode(null, session, true));
    }

    private static Object assertDoesEncode(String expected, JdkWebSocketSession session, Object data) {
        try {
            Object encoded = session.encode(data);
            if (expected != null) {
                assertEquals(expected, encoded);
            }
            return encoded;
        } catch (EncodeException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aCloseDeadlineScheduledAsTheSessionEndsIsCancelledAtOnce() throws Exception {
        JdkWebSocketSession session = session(new byte[0], ServerEndpointConfig.Builder.create(Endpoint.class, "/chat").build(), s -> { });
        // no idle check, whose scheduling would wait for the scheduler held below
        session.setMaxIdleTimeout(0);
        Object schedulerLock = field(container, "schedulerLock");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> {
            synchronized (schedulerLock) {
                held.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        assertTrue(held.await(10, TimeUnit.SECONDS));

        // the close waits in schedule(), before it returns the future of the deadline
        Thread closer = Thread.ofPlatform().start(() -> {
            try {
                session.close();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (closer.getState() != Thread.State.BLOCKED) {
            assertTrue(System.nanoTime() < waitUntil, "the close did not reach schedule()");
            Thread.onSpinWait();
        }

        // meanwhile the session ends, with no deadline yet to cancel
        session.run();
        assertTrue(events.contains("close:1006:"));

        release.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(10));
        holder.join(TimeUnit.SECONDS.toMillis(10));
        AtomicReference<Future<?>> closeDeadline = field(session, "closeDeadline");
        Future<?> deadline = closeDeadline.get();
        assertNotNull(deadline, "the close scheduled its deadline");
        assertTrue(deadline.isCancelled(), "the deadline of a session that ended is not kept until it runs");
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(owner);
    }

    private JdkWebSocketSession session(byte[] input, ServerEndpointConfig config, Consumer<Session> onOpen) {
        Endpoint endpoint = new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig endpointConfig) {
                events.add("open");
                onOpen.accept(session);
            }

            @Override
            public void onClose(Session session, CloseReason closeReason) {
                events.add("close:" + closeReason.getCloseCode().getCode() + ":" + closeReason.getReasonPhrase());
            }

            @Override
            public void onError(Session session, Throwable thr) {
                events.add("error:" + thr.getMessage());
            }
        };
        WebSocketConnection connection = new WebSocketConnection(out, Runnable::run, () -> aborted.set(true));
        JdkHandshakeRequest request = new JdkHandshakeRequest(new FakeExchange(), Map.of("id", "1"));
        return new JdkWebSocketSession("1", container, endpoint, config, "key", connection,
            new ByteArrayInputStream(input), request, "proto");
    }

    private static byte[] text(String text) {
        return WebSocketFrameDecoderTest.frame(true, 0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] closeFrame(int code, String reason) {
        ByteBuffer payload = WebSocketFrames.closePayload(code, reason);
        byte[] bytes = new byte[payload.remaining()];
        payload.get(bytes);
        return WebSocketFrameDecoderTest.frame(true, 0x8, bytes);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }

    /**
     * @return The opcode and the length of each frame the server wrote
     */
    private List<int[]> opcodes() {
        byte[] bytes = out.toByteArray();
        List<int[]> frames = new ArrayList<>();
        int p = 0;
        while (p < bytes.length) {
            int opcode = bytes[p] & 0x0F;
            int length = bytes[p + 1] & 0x7F;
            frames.add(new int[] {opcode, length});
            p += 2 + length;
        }
        return frames;
    }

    static final class TextHandler implements MessageHandler.Whole<String> {
        @Override
        public void onMessage(String message) {
            // only its type is used
        }
    }

    static final class ListHandler implements MessageHandler.Whole<List<String>> {
        @Override
        public void onMessage(List<String> message) {
            // only its type is used
        }
    }

    public static final class TextEncoder implements Encoder.Text<CharSequence> {
        @Override
        public String encode(CharSequence object) {
            return object.toString();
        }
    }

    public static final class BinaryEncoder implements Encoder.Binary<List<?>> {
        @Override
        public ByteBuffer encode(List<?> object) {
            return ByteBuffer.wrap(new byte[] {(byte) object.size()});
        }
    }

    public static final class FailingEncoder implements Encoder.Text<Long> {
        @Override
        public String encode(Long object) throws EncodeException {
            throw new EncodeException(object, "fails");
        }
    }

    public static final class BrokenEncoder implements Encoder.Text<Double> {
        @Override
        public String encode(Double object) {
            throw new IllegalStateException("broken");
        }
    }

    public static final class TextStreamEncoder implements Encoder.TextStream<CharSequence> {
        @Override
        public void encode(CharSequence object, Writer writer) throws IOException {
            writer.write(object.toString());
        }
    }

    public static final class BinaryStreamEncoder implements Encoder.BinaryStream<List<?>> {
        @Override
        public void encode(List<?> object, OutputStream os) throws IOException {
            os.write(object.size());
        }
    }

    private static final class FakeExchange extends HttpExchange {
        private final Headers headers = new Headers(Map.of("Host", List.of("example.com")));

        @Override
        public Headers getRequestHeaders() {
            return headers;
        }

        @Override
        public Headers getResponseHeaders() {
            return new Headers();
        }

        @Override
        public URI getRequestURI() {
            return URI.create("/chat/1?a=b");
        }

        @Override
        public String getRequestMethod() {
            return "GET";
        }

        @Override
        public HttpContext getHttpContext() {
            return null;
        }

        @Override
        public void close() {
            // nothing to release
        }

        @Override
        public InputStream getRequestBody() {
            return InputStream.nullInputStream();
        }

        @Override
        public OutputStream getResponseBody() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public void sendResponseHeaders(int rCode, long responseLength) {
            // the session sends no response
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return new InetSocketAddress("127.0.0.1", 1234);
        }

        @Override
        public int getResponseCode() {
            return -1;
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return new InetSocketAddress("127.0.0.1", 8080);
        }

        @Override
        public String getProtocol() {
            return "HTTP/1.1";
        }

        @Override
        public Object getAttribute(String name) {
            return null;
        }

        @Override
        public void setAttribute(String name, Object value) {
            // attributes are not used
        }

        @Override
        public void setStreams(InputStream i, OutputStream o) {
            // the streams are not used
        }

        @Override
        public HttpPrincipal getPrincipal() {
            return null;
        }
    }
}
