package io.micronaut.servlet.http.server.jdk.websocket.session;

import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Jakarta {@code Session} of the built-in JDK server, used by hand by an endpoint, see {@link SessionApiEndpoint}.
 */
class JdkSessionApiTest {

    private static EmbeddedServer server;
    private static HttpClient client;

    @BeforeAll
    static void start() {
        server = ApplicationContext.run(EmbeddedServer.class, Map.of("spec.name", "JdkSessionApiTest"));
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        client.shutdownNow();
        server.close();
    }

    @Test
    void handlersAddedByHandAndEveryWayOfSending() throws Exception {
        Peer peer = connect("/session-api/alice?x=1&x=2");

        String open = peer.next();
        assertTrue(open.startsWith("T:"), open);
        assertTrue(open.contains("duplicate=yes"), open);
        assertTrue(open.contains("raw=yes"), open);
        assertTrue(open.contains("name=alice"), open);
        assertTrue(open.contains("version=13"), open);
        assertTrue(open.contains("subprotocol=api"), open);
        assertTrue(open.contains("extensions=0"), open);
        assertTrue(open.contains("secure=false"), open);
        assertTrue(open.contains("open=true"), open);
        assertTrue(open.contains("id=true"), open);
        assertTrue(open.contains("handlers=3"), open);
        assertTrue(open.contains("query=x=1&x=2"), open);
        assertTrue(open.contains("parameters=[1, 2]"), open);
        assertTrue(open.contains("path=/session-api/alice"), open);
        assertTrue(open.contains("handshake=uri:/session-api/alice,query:x=1&x=2,parameters:[1, 2],header:[yes],role:false,session:null"), open);
        assertTrue(open.contains("copied=uri:/session-api/alice"), open);

        peer.socket.sendText("hello", true).join();
        assertEquals("T:text:hello", peer.next());

        peer.socket.sendText("parts", true).join();
        assertEquals("T:parts", peer.next());
        assertEquals("B:3", peer.next());

        peer.socket.sendText("streams", true).join();
        assertEquals("T:written", peer.next());
        assertEquals("B:4", peer.next());

        peer.socket.sendText("objects", true).join();
        assertEquals("T:object text", peer.next());
        assertEquals("B:1", peer.next());
        assertEquals("B:2", peer.next());
        assertEquals("B:3", peer.next());

        peer.socket.sendText("async", true).join();
        assertEquals("T:async text", peer.next());
        assertEquals("B:1", peer.next());
        assertEquals("T:async object", peer.next());
        assertEquals("T:handled text", peer.next());
        assertEquals("B:2", peer.next());
        assertEquals("T:handled object", peer.next());
        assertEquals("T:async:timeout=30000 ok=true noHandler=refused", peer.next());

        peer.socket.sendText("control", true).join();
        assertEquals("T:control:batching=false tooLong=refused", peer.next());
        assertEquals("T:pong:ping data", peer.next());

        peer.socket.sendText("settings", true).join();
        assertEquals("T:settings:idle=300000 text=4096 binary=2048 installed=0 client=yyyy deploy=yy", peer.next());

        // a message the client sends in parts is delivered whole
        peer.socket.sendBinary(ByteBuffer.wrap(new byte[] {1, 2}), false).join();
        peer.socket.sendBinary(ByteBuffer.wrap(new byte[] {3}), true).join();
        assertEquals("T:binary:3 last=true", peer.next());

        // the server answers a ping with a pong, which needs no handler
        peer.socket.sendPing(ByteBuffer.wrap(new byte[] {4})).join();
        peer.socket.sendText("hello again", true).join();
        assertEquals("T:text:hello again", peer.next());

        peer.socket.sendText("remove", true).join();
        assertEquals("T:removed:2", peer.next());
        // without a binary handler, a binary message closes the session
        peer.socket.sendBinary(ByteBuffer.wrap(new byte[] {1}), true).join();
        assertEquals("C:1003", peer.next());
    }

    @Test
    void readersStreamsAndByteArrays() throws Exception {
        Peer streams = connect("/session-api/streams");
        assertTrue(streams.next().contains("handlers=3"));
        streams.socket.sendText("read me", true).join();
        assertEquals("T:reader:read me", streams.next());
        streams.socket.sendBinary(ByteBuffer.wrap(new byte[] {1, 2, 3}), true).join();
        assertEquals("T:stream:3", streams.next());
        streams.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        assertEquals("C:1000", streams.next());

        Peer bytes = connect("/session-api/bytes");
        assertTrue(bytes.next().contains("handlers=2"));
        bytes.socket.sendBinary(ByteBuffer.wrap(new byte[] {1, 2}), true).join();
        assertEquals("T:bytes:2", bytes.next());
        // without a text handler, a text message closes the session
        bytes.socket.sendText("unexpected", true).join();
        assertEquals("C:1003", bytes.next());
    }

    @Test
    void objectsWithoutAnEncoder() throws Exception {
        Peer peer = connect("/session-api/dave");
        assertNotNull(peer.next());
        peer.socket.sendText("encoded", true).join();
        assertEquals("T:42", peer.next());
        assertEquals("T:encoded:none=refused", peer.next());
        peer.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        assertEquals("C:1000", peer.next());
    }

    @Test
    void anIdleSessionIsClosed() throws Exception {
        Peer peer = connect("/session-api/erin");
        assertNotNull(peer.next());
        peer.socket.sendText("idle", true).join();
        assertEquals("C:1001", peer.next());
    }

    @Test
    void anAbnormalCloseDropsTheConnection() throws Exception {
        Peer peer = connect("/session-api/frank");
        assertNotNull(peer.next());
        peer.socket.sendText("abort", true).join();
        String event = peer.next();
        assertTrue(event.equals("C:1006") || event.startsWith("E:"), event);
    }

    @Test
    void theServerClosesTheSession() throws Exception {
        Peer peer = connect("/session-api/carol");
        assertNotNull(peer.next());
        peer.socket.sendText("close", true).join();
        assertEquals("C:1001", peer.next());
    }

    private Peer connect(String path) {
        Peer peer = new Peer();
        URI uri = URI.create("ws://localhost:" + server.getPort() + path);
        peer.socket = client.newWebSocketBuilder()
            .subprotocols("api")
            .header("X-Test", "yes")
            .buildAsync(uri, peer)
            .join();
        return peer;
    }

    private static final class Peer implements WebSocket.Listener {
        private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        private final StringBuilder text = new StringBuilder();
        private int binary;
        private WebSocket socket;

        String next() throws InterruptedException {
            String event = events.poll(10, TimeUnit.SECONDS);
            assertNotNull(event, "no message within 10 seconds");
            return event;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                events.add("T:" + text);
                text.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            binary += data.remaining();
            if (last) {
                events.add("B:" + binary);
                binary = 0;
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            events.add("C:" + statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            events.add("E:" + error);
        }
    }
}
