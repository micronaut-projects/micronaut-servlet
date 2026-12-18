package io.micronaut.servlet.http.server.jdk.websocket.session;

import io.micronaut.context.annotation.Requires;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.EncodeException;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.PongMessage;
import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpoint;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Uses the {@link Session} the built-in JDK server gives a Jakarta endpoint as an application would without
 * annotated text and binary message methods: handlers added and removed by hand, every way of sending, the settings of the
 * session and of its container. Each answer is a text message the test reads.
 */
@Requires(property = "spec.name", value = "JdkSessionApiTest")
@ServerEndpoint(value = "/session-api/{name}", subprotocols = "api", configurator = RecordingConfigurator.class)
public class SessionApiEndpoint {

    @OnOpen
    public void open(Session session, EndpointConfig config) throws IOException {
        List<String> facts = new ArrayList<>();
        String name = session.getPathParameters().get("name");
        switch (name) {
            case "streams" -> {
                session.addMessageHandler(Reader.class, (MessageHandler.Whole<Reader>) reader -> reply(session, "reader:" + read(reader)));
                session.addMessageHandler(InputStream.class, (MessageHandler.Whole<InputStream>) in -> reply(session, "stream:" + read(in)));
            }
            case "bytes" -> session.addMessageHandler(byte[].class, (MessageHandler.Whole<byte[]>) bytes -> reply(session, "bytes:" + bytes.length));
            default -> {
                session.addMessageHandler(new TextHandler(session));
                session.addMessageHandler(new BinaryParts(session));
                facts.add("duplicate=" + refused(() -> session.addMessageHandler(String.class, (MessageHandler.Whole<String>) text -> { })));
                facts.add("raw=" + refused(() -> session.addMessageHandler(new RawHandler())));
            }
        }
        facts.add("name=" + name);
        facts.add("version=" + session.getProtocolVersion());
        facts.add("subprotocol=" + session.getNegotiatedSubprotocol());
        facts.add("extensions=" + session.getNegotiatedExtensions().size());
        facts.add("secure=" + session.isSecure());
        facts.add("open=" + session.isOpen());
        facts.add("id=" + !session.getId().isEmpty());
        facts.add("handlers=" + session.getMessageHandlers().size());
        facts.add("query=" + session.getQueryString());
        facts.add("parameters=" + session.getRequestParameterMap().get("x"));
        facts.add("path=" + session.getRequestURI().getPath());
        facts.add("principal=" + session.getUserPrincipal());
        facts.add("sessions=" + session.getOpenSessions().size());
        facts.add("handshake=" + config.getUserProperties().get(RecordingConfigurator.HANDSHAKE));
        facts.add("copied=" + session.getUserProperties().get(RecordingConfigurator.HANDSHAKE));
        session.getBasicRemote().sendText(String.join(" ", facts));
    }

    /**
     * The pong handler, which the endpoint declares as a method, as it must declare one.
     *
     * @param pong The pong
     * @param session The session
     */
    @OnMessage
    public void pong(PongMessage pong, Session session) {
        reply(session, "pong:" + StandardCharsets.UTF_8.decode(pong.getApplicationData()));
    }

    private static String refused(Runnable registration) {
        try {
            registration.run();
            return "no";
        } catch (IllegalStateException e) {
            return "yes";
        }
    }

    static void reply(Session session, String text) {
        try {
            session.getBasicRemote().sendText(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Reader reader) {
        try {
            StringWriter out = new StringWriter();
            reader.transferTo(out);
            return out.toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int read(InputStream in) {
        try {
            return in.readAllBytes().length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A text handler registered without its type, which the session reads from the interface it implements.
     */
    static final class TextHandler implements MessageHandler.Whole<String> {
        private final Session session;

        TextHandler(Session session) {
            this.session = session;
        }

        @Override
        public void onMessage(String message) {
            try {
                command(message);
            } catch (Exception e) {
                reply(session, "failed:" + e);
            }
        }

        private void command(String message) throws Exception {
            RemoteEndpoint.Basic basic = session.getBasicRemote();
            RemoteEndpoint.Async async = session.getAsyncRemote();
            switch (message) {
                case "parts" -> {
                    basic.sendText("pa", false);
                    basic.sendText("rts", true);
                    basic.sendBinary(ByteBuffer.wrap(new byte[] {1, 2}), false);
                    basic.sendBinary(ByteBuffer.wrap(new byte[] {3}), true);
                }
                case "streams" -> {
                    try (Writer writer = basic.getSendWriter()) {
                        writer.write("written");
                    }
                    try (OutputStream out = basic.getSendStream()) {
                        out.write(new byte[] {1, 2, 3, 4});
                    }
                }
                case "objects" -> {
                    basic.sendObject("object text");
                    basic.sendObject(new byte[] {9});
                    basic.sendObject(ByteBuffer.wrap(new byte[] {8, 8}));
                    basic.sendBinary(ByteBuffer.wrap(new byte[] {7, 7, 7}));
                }
                case "async" -> {
                    async.setSendTimeout(TimeUnit.SECONDS.toMillis(30));
                    long timeout = async.getSendTimeout();
                    async.sendText("async text").get(10, TimeUnit.SECONDS);
                    async.sendBinary(ByteBuffer.wrap(new byte[] {5})).get(10, TimeUnit.SECONDS);
                    async.sendObject("async object").get(10, TimeUnit.SECONDS);
                    CompletableFuture<SendResult> text = new CompletableFuture<>();
                    async.sendText("handled text", text::complete);
                    CompletableFuture<SendResult> binary = new CompletableFuture<>();
                    async.sendBinary(ByteBuffer.wrap(new byte[] {6, 6}), binary::complete);
                    CompletableFuture<SendResult> object = new CompletableFuture<>();
                    async.sendObject("handled object", object::complete);
                    boolean ok = text.get(10, TimeUnit.SECONDS).isOK() && binary.get(10, TimeUnit.SECONDS).isOK()
                        && object.get(10, TimeUnit.SECONDS).isOK();
                    String noHandler;
                    try {
                        async.sendText("never", null);
                        noHandler = "accepted";
                    } catch (IllegalArgumentException e) {
                        noHandler = "refused";
                    }
                    basic.sendText("async:timeout=" + timeout + " ok=" + ok + " noHandler=" + noHandler);
                }
                case "control" -> {
                    basic.setBatchingAllowed(true);
                    boolean batching = basic.getBatchingAllowed();
                    basic.flushBatch();
                    async.setBatchingAllowed(true);
                    async.flushBatch();
                    basic.sendPong(null);
                    String tooLong;
                    try {
                        basic.sendPing(ByteBuffer.allocate(126));
                        tooLong = "sent";
                    } catch (IllegalArgumentException e) {
                        tooLong = "refused";
                    }
                    basic.sendText("control:batching=" + batching + " tooLong=" + tooLong);
                    // the client answers with a pong, which the pong handler reports
                    basic.sendPing(ByteBuffer.wrap("ping data".getBytes(StandardCharsets.UTF_8)));
                }
                case "settings" -> basic.sendText("settings:" + settings());
                case "encoded" -> {
                    // without an encoder of the endpoint, a number is sent as its text, and other objects not at all
                    basic.sendObject(42);
                    basic.sendText("encoded:none=" + encodeRefused(new Object()));
                }
                case "idle" -> session.setMaxIdleTimeout(300);
                case "abort" -> session.close(new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY, "dropped"));
                case "remove" -> {
                    for (MessageHandler handler : session.getMessageHandlers()) {
                        if (handler instanceof BinaryParts) {
                            session.removeMessageHandler(handler);
                        }
                    }
                    basic.sendText("removed:" + session.getMessageHandlers().size());
                }
                case "close" -> session.close(new CloseReason(CloseReason.CloseCodes.GOING_AWAY, "asked to"));
                default -> basic.sendText("text:" + message);
            }
        }

        private String encodeRefused(Object data) throws IOException {
            try {
                session.getBasicRemote().sendObject(data);
                return "sent";
            } catch (EncodeException e) {
                return "refused";
            }
        }

        private String settings() {
            List<String> values = new ArrayList<>();
            session.setMaxIdleTimeout(TimeUnit.MINUTES.toMillis(5));
            values.add("idle=" + session.getMaxIdleTimeout());
            session.setMaxTextMessageBufferSize(4096);
            values.add("text=" + session.getMaxTextMessageBufferSize());
            session.setMaxBinaryMessageBufferSize(2048);
            values.add("binary=" + session.getMaxBinaryMessageBufferSize());
            WebSocketContainer container = session.getContainer();
            container.setAsyncSendTimeout(container.getDefaultAsyncSendTimeout());
            container.setDefaultMaxSessionIdleTimeout(container.getDefaultMaxSessionIdleTimeout());
            container.setDefaultMaxTextMessageBufferSize(container.getDefaultMaxTextMessageBufferSize());
            container.setDefaultMaxBinaryMessageBufferSize(container.getDefaultMaxBinaryMessageBufferSize());
            values.add("installed=" + container.getInstalledExtensions().size());
            URI uri = URI.create("ws://localhost/never");
            values.add("client=" + deploymentRefused(() -> container.connectToServer(SessionApiEndpoint.class, uri))
                + deploymentRefused(() -> container.connectToServer(new SessionApiEndpoint(), uri))
                + deploymentRefused(() -> container.connectToServer((jakarta.websocket.Endpoint) null, null, uri))
                + deploymentRefused(() -> container.connectToServer(jakarta.websocket.Endpoint.class, null, uri)));
            ServerContainer server = (ServerContainer) container;
            values.add("deploy=" + deploymentRefused(() -> server.addEndpoint(SessionApiEndpoint.class))
                + deploymentRefused(() -> server.addEndpoint((jakarta.websocket.server.ServerEndpointConfig) null)));
            return String.join(" ", values);
        }

        private static String deploymentRefused(Deployment deployment) {
            try {
                deployment.run();
                return "n";
            } catch (DeploymentException e) {
                return "y";
            } catch (IOException e) {
                return "e";
            }
        }
    }

    /**
     * A binary handler of message parts registered without its type.
     */
    static final class BinaryParts implements MessageHandler.Partial<ByteBuffer> {
        private final Session session;

        BinaryParts(Session session) {
            this.session = session;
        }

        @Override
        public void onMessage(ByteBuffer part, boolean last) {
            reply(session, "binary:" + part.remaining() + " last=" + last);
        }
    }

    /**
     * A handler whose message type cannot be told.
     */
    @SuppressWarnings("rawtypes")
    static final class RawHandler implements MessageHandler.Whole {
        @Override
        public void onMessage(Object message) {
            // never registered
        }
    }

    @FunctionalInterface
    interface Deployment {
        void run() throws DeploymentException, IOException;
    }
}
