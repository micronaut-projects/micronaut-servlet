/*
 * Copyright 2017-2024 original authors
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
package io.micronaut.http.poja.test;

import io.micronaut.http.poja.PojaConnection;
import io.micronaut.http.poja.PojaHttpServerlessApplication;
import io.micronaut.web.router.Router;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.Environment;
import io.micronaut.runtime.ApplicationConfiguration;
import io.micronaut.runtime.EmbeddedApplication;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.http.server.exceptions.ServerStartupException;
import jakarta.inject.Singleton;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An embedded server that uses {@link PojaHttpServerlessApplication} as application.
 * It can be used for testing POJA serverless applications the same way a normal micronaut
 * server would be tested.
 *
 * <p>It delegates to {@link io.micronaut.http.poja.PojaHttpServerlessApplication} by creating 2
 * pipes to communicate with the client and simplifies reading and writing to them.</p>
 *
 * @author Andriy Dmytruk
 */
@Singleton
@Requires(env = Environment.TEST)
@Replaces(EmbeddedApplication.class)
public class TestingServerlessEmbeddedApplication implements EmbeddedServer {

    private PojaHttpServerlessApplication<?, ?> application;

    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final Set<Socket> activeConnections = ConcurrentHashMap.newKeySet();
    private @Nullable ServerSocket serverSocket;
    /**
     * The sockets of the ports routes declare besides the port of the server.
     */
    private final List<ServerSocket> routePortSockets = new CopyOnWriteArrayList<>();
    private @Nullable ExecutorService connectionExecutor;
    private int port;

    /**
     * Default constructor.
     *
     * @param application The application context
     */
    public TestingServerlessEmbeddedApplication(
        PojaHttpServerlessApplication<?, ?> application
    ) {
        this.application = application;
    }

    private ServerSocket createServerSocket() {
        return createServerSocket(0);
    }

    private ServerSocket createServerSocket(int port) {
        try {
            // bound to the loopback address the client connects to, and not shared: bound to the wildcard address, or
            // with SO_REUSEADDR, the port could also be bound by another process, which might then get the connections
            ServerSocket socket = new ServerSocket();
            try {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            } catch (IOException e) {
                socket.close();
                throw e;
            }
            return socket;
        } catch (BindException e) {
            // like the other servers, so that a caller can try another port
            throw new ServerStartupException("Could not bind port " + port + ": " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not bind", e);
        }
    }

    @Override
    public TestingServerlessEmbeddedApplication start() {
        if (isRunning.getAndSet(true)) {
            return this; // Already running
        }
        ServerSocket createdServerSocket = createServerSocket();
        this.serverSocket = createdServerSocket;
        port = createdServerSocket.getLocalPort();
        ExecutorService createdConnectionExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        });
        this.connectionExecutor = createdConnectionExecutor;

        accept(createdServerSocket, createdConnectionExecutor);
        // the routes of a port answer on that port only, so the server listens on it too
        Router router = getApplicationContext().findBean(Router.class).orElse(null);
        Set<Integer> exposedPorts = router == null ? Set.of() : router.getExposedPorts();
        if (router != null && !exposedPorts.isEmpty()) {
            // and the routes without a port answer on the port of the server only, like for the Netty server
            router.applyDefaultPorts(List.of(port));
        }
        try {
            for (Integer exposedPort : exposedPorts) {
                if (exposedPort != null && exposedPort > 0 && exposedPort != port) {
                    ServerSocket routePortSocket = createServerSocket(exposedPort);
                    routePortSockets.add(routePortSocket);
                    accept(routePortSocket, createdConnectionExecutor);
                }
            }
        } catch (RuntimeException e) {
            // the sockets already bound are released, e.g. to start again on another port
            stop();
            throw e;
        }

        return this;
    }

    private void accept(ServerSocket createdServerSocket, ExecutorService createdConnectionExecutor) {
        // Run the thread that sends requests to the server
        Thread acceptThread = new Thread(() -> {
            while (!createdServerSocket.isClosed()) {
                try {
                    Socket socket = createdServerSocket.accept();
                    activeConnections.add(socket);
                    createdConnectionExecutor.execute(() -> handleConnection(socket));
                } catch (java.net.SocketException ignored) {
                    // Socket closed
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleConnection(Socket socket) {
        try (socket) {
            // one connection of many: its end does not stop the application, as the end of the channel of a
            // serverless application does
            application.serve(socket.getInputStream(), socket.getOutputStream(), PojaConnection.of(socket));
        } catch (java.net.SocketException ignored) {
            // Socket closed
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            activeConnections.remove(socket);
        }
    }

    @Override
    public @NonNull TestingServerlessEmbeddedApplication stop() {
        isRunning.set(false);
        application.stop();
        for (Socket connection : activeConnections) {
            try {
                connection.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        activeConnections.clear();
        ExecutorService currentConnectionExecutor = this.connectionExecutor;
        if (currentConnectionExecutor != null) {
            currentConnectionExecutor.shutdownNow();
        }
        this.connectionExecutor = null;
        ServerSocket currentServerSocket = this.serverSocket;
        if (currentServerSocket != null) {
            try {
                currentServerSocket.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        this.serverSocket = null;
        for (ServerSocket routePortSocket : routePortSockets) {
            try {
                routePortSocket.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        routePortSockets.clear();
        return this;
    }

    @Override
    public boolean isRunning() {
        return isRunning.get();
    }

    /**
     * Get the port.
     *
     * @return The port
     */
    @Override
    public int getPort() {
        return port;
    }

    @Override
    public String getHost() {
        return "localhost";
    }

    @Override
    public String getScheme() {
        return "http";
    }

    @Override
    public URL getURL() {
        try {
            return getURI().toURL();
        } catch (MalformedURLException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public URI getURI() {
        String host = InetAddress.getLoopbackAddress().getHostAddress();
        // an IPv6 address is bracketed in a URI
        return URI.create("http://" + (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + getPort());
    }

    @Override
    public ApplicationContext getApplicationContext() {
        return application.getApplicationContext();
    }

    @Override
    public ApplicationConfiguration getApplicationConfiguration() {
        return application.getApplicationConfiguration();
    }
}
