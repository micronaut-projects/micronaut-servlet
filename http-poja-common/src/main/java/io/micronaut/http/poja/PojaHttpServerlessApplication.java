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
package io.micronaut.http.poja;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.annotation.Internal;
import org.jspecify.annotations.NonNull;
import io.micronaut.http.poja.exception.NoPojaRequestException;
import io.micronaut.runtime.ApplicationConfiguration;
import io.micronaut.runtime.EmbeddedApplication;
import io.micronaut.servlet.http.ServletExchange;
import io.micronaut.servlet.http.ServletHttpHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channel;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.WritableByteChannel;

/**
 * A base class for POJA serverless applications.
 * It implements {@link EmbeddedApplication} for POSIX serverless environments.
 *
 * @param <REQ> The request type
 * @param <RES> The response type
 * @author Andriy Dmytruk.
 * @since 4.10.0
 */
@Internal
public abstract class PojaHttpServerlessApplication<REQ, RES> implements EmbeddedApplication<PojaHttpServerlessApplication<REQ, RES>> {

    private final ApplicationContext applicationContext;
    private final ApplicationConfiguration applicationConfiguration;
    /**
     * The connection the run hooks of the current thread serve: the hook without the connection, which a runtime
     * written before it was passed overrides, is called by the one with it, and runs the requests of it.
     */
    private final ThreadLocal<PojaConnection> currentConnection = new ThreadLocal<>();

    /**
     * Default constructor.
     *
     * @param applicationContext       The application context
     * @param applicationConfiguration The application configuration
     */
    public PojaHttpServerlessApplication(ApplicationContext applicationContext,
                                         ApplicationConfiguration applicationConfiguration) {
        this.applicationContext = applicationContext;
        this.applicationConfiguration = applicationConfiguration;
    }

    @Override
    public ApplicationContext getApplicationContext() {
        return applicationContext;
    }

    @Override
    public ApplicationConfiguration getApplicationConfiguration() {
        return applicationConfiguration;
    }

    @Override
    public boolean isRunning() {
        return true; // once this bean is instantiated, we assume it's running, so return true.
    }

    /**
     * Run the application using a particular channel.
     *
     * @param input The input stream
     * @param output The output stream
     * @return The application
     */
    public @NonNull PojaHttpServerlessApplication<REQ, RES> start(InputStream input, OutputStream output) {
        return start(input, output, PojaConnection.UNKNOWN);
    }

    /**
     * Run the application using a particular channel, whose addresses are known.
     *
     * @param input The input stream
     * @param output The output stream
     * @param connection The addresses of the connection
     * @return The application
     * @since 6.2.0
     */
    public @NonNull PojaHttpServerlessApplication<REQ, RES> start(InputStream input, OutputStream output, PojaConnection connection) {
        if (!serve(input, output, connection)) {
            // the channel the application runs on ended, and the application with it
            this.stop();
            Thread.currentThread().interrupt();
        }
        return this;
    }

    /**
     * Serve the requests of one connection until it ends, without stopping the application: e.g. one of several
     * connections a server accepts.
     *
     * @param input The input stream
     * @param output The output stream
     * @param connection The addresses of the connection
     * @return {@code true} if the connection is to be closed after a response, {@code false} if it ended without
     * another request
     * @since 6.3.0
     */
    public boolean serve(InputStream input, OutputStream output, PojaConnection connection) {
        final ServletHttpHandler<REQ, RES> servletHttpHandler =
            new ServletHttpHandler<>(applicationContext, applicationContext.getConversionService()) {
                @Override
                protected ServletExchange<REQ, RES> createExchange(Object request, Object response) {
                    throw new UnsupportedOperationException("Not expected in serverless mode.");
                }
            };
        try {
            // by default the hook with the connection calls the one without it, which a runtime written before the
            // connection was passed overrides
            runIndefinitely(servletHttpHandler, input, output, connection);
            return true;
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (NoPojaRequestException e) {
            return false;
        }
    }

    @Override
    public @NonNull PojaHttpServerlessApplication<REQ, RES> start() {
        try {
            // Default streams to streams based on System.inheritedChannel.
            // If not possible, use System.in/out.
            Channel channel = null;
            if (useInheritedChannel()) {
                channel = System.inheritedChannel();
            }
            if (channel != null) {
                try (InputStream in = channelInputStream(channel);
                     OutputStream out = Channels.newOutputStream((WritableByteChannel) channel)) {
                    return start(in, out, PojaConnection.of(channel));
                }
            } else {
                return start(System.in, System.out);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The input stream of an inherited channel. On some Java versions (such as 17) the stream of
     * {@link Channels#newInputStream} reports nothing available for a socket channel, while the runtime relies on
     * {@link InputStream#available()} to discard input the client has already sent before it closes the connection,
     * so the socket's own stream is used.
     *
     * @param channel The inherited channel
     * @return The input stream
     * @throws IOException If the stream cannot be created
     */
    private static InputStream channelInputStream(Channel channel) throws IOException {
        if (channel instanceof SocketChannel socketChannel && socketChannel.isBlocking()) {
            return socketChannel.socket().getInputStream();
        }
        return Channels.newInputStream((ReadableByteChannel) channel);
    }

    /**
     * A method to start the application in a loop, on the connection the hook with the connection was called for.
     * The default serves the connection, see {@link #serveConnection}; a runtime written before the connection was
     * passed overrides it, and the default hook with the connection calls it.
     *
     * @param servletHttpHandler The handler
     * @param in The input stream
     * @param out The output stream
     * @throws IOException IO exception
     */
    protected void runIndefinitely(
            ServletHttpHandler<REQ, RES> servletHttpHandler,
            InputStream in,
            OutputStream out
    ) throws IOException {
        PojaConnection current = currentConnection.get();
        serveConnection(servletHttpHandler, in, out, current == null ? PojaConnection.UNKNOWN : current);
    }

    /**
     * Serves the requests of a connection until it ends. A runtime overrides this rather than the run hooks, which
     * stay the ones a runtime written before the connection was passed overrides.
     *
     * @param servletHttpHandler The handler
     * @param in The input stream
     * @param out The output stream
     * @param connection The addresses of the connection
     * @throws IOException IO exception
     * @since 6.3.0
     */
    @SuppressWarnings({"java:S2189"})
    protected void serveConnection(
            ServletHttpHandler<REQ, RES> servletHttpHandler,
            InputStream in,
            OutputStream out,
            PojaConnection connection
    ) throws IOException {
        while (true) {
            if (!handleSingleRequest(servletHttpHandler, in, out, connection)) {
                break;
            }
        }
    }

    /**
     * A method to start the application in a loop. The default calls
     * {@link #runIndefinitely(ServletHttpHandler, InputStream, OutputStream)} for the connection, so that a runtime
     * that overrides that one, written before the connection was passed, still runs every connection.
     *
     * @param servletHttpHandler The handler
     * @param in The input stream
     * @param out The output stream
     * @param connection The addresses of the connection
     * @throws IOException IO exception
     * @since 6.2.0
     */
    protected void runIndefinitely(
            ServletHttpHandler<REQ, RES> servletHttpHandler,
            InputStream in,
            OutputStream out,
            PojaConnection connection
    ) throws IOException {
        PojaConnection previous = currentConnection.get();
        currentConnection.set(connection);
        try {
            runIndefinitely(servletHttpHandler, in, out);
        } finally {
            if (previous == null) {
                currentConnection.remove();
            } else {
                currentConnection.set(previous);
            }
        }
    }

    /**
     * Handle a single request. A runtime overrides this method; the default calls
     * {@link #handleSingleRequest(ServletHttpHandler, InputStream, OutputStream)}, which a runtime written
     * before the connection was passed overrides instead.
     *
     * @param servletHttpHandler The handler
     * @param in The input stream
     * @param out The output stream
     * @param connection The addresses of the connection
     * @return {@code true} iff more requests can come in, {@code false} when the connection should
     * be closed
     * @throws IOException IO exception
     * @since 6.3.0
     */
    protected boolean handleSingleRequest(
            ServletHttpHandler<REQ, RES> servletHttpHandler,
            InputStream in,
            OutputStream out,
            PojaConnection connection
    ) throws IOException {
        return handleSingleRequest(servletHttpHandler, in, out);
    }

    /**
     * Handle a single request.
     *
     * @param servletHttpHandler The handler
     * @param in The input stream
     * @param out The output stream
     * @return {@code true} iff more requests can come in, {@code false} when the connection should
     * be closed
     * @throws IOException IO exception
     * @deprecated Override {@link #handleSingleRequest(ServletHttpHandler, InputStream, OutputStream, PojaConnection)},
     * which also receives the addresses of the connection
     */
    @Deprecated(since = "6.3.0", forRemoval = true)
    protected boolean handleSingleRequest(
            ServletHttpHandler<REQ, RES> servletHttpHandler,
            InputStream in,
            OutputStream out
    ) throws IOException {
        throw new UnsupportedOperationException(getClass().getName() + " must override handleSingleRequest(ServletHttpHandler, InputStream, OutputStream, PojaConnection)");
    }

    /**
     * Whether to use the inherited channel by default.
     * If false, STDIN and STDOUT will be used directly instead.
     *
     * @return Whether to use the inherited channel
     */
    protected boolean useInheritedChannel() {
        return true;
    }

    @Override
    public @NonNull PojaHttpServerlessApplication<REQ, RES> stop() {
        return EmbeddedApplication.super.stop();
    }

}
