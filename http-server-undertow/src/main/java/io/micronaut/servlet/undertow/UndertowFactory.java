/*
 * Copyright 2017-2020 original authors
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
package io.micronaut.servlet.undertow;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.env.Environment;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.io.ResourceResolver;
import io.micronaut.core.reflect.ReflectionUtils;
import io.micronaut.core.util.CollectionUtils;
import io.micronaut.http.server.exceptions.ServerStartupException;
import io.micronaut.http.ssl.SslConfiguration;
import io.micronaut.servlet.engine.MicronautServletConfiguration;
import io.micronaut.servlet.engine.initializer.MicronautServletInitializer;
import io.micronaut.servlet.engine.ServletCompressionConfiguration;
import io.micronaut.servlet.http.server.ServletServerFactory;
import io.micronaut.servlet.http.server.ServletStaticResourceConfiguration;
import io.micronaut.web.router.Router;
import io.undertow.Handlers;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.GracefulShutdownHandler;
import io.undertow.server.handlers.accesslog.AccessLogHandler;
import io.undertow.server.handlers.encoding.ContentEncodingProvider;
import io.undertow.server.handlers.encoding.ContentEncodingRepository;
import io.undertow.server.handlers.encoding.EncodingHandler;
import io.undertow.server.handlers.encoding.GzipEncodingProvider;
import io.undertow.predicate.Predicate;
import io.undertow.util.ConduitFactory;
import io.undertow.util.HeaderMap;
import io.undertow.util.Headers;

import io.undertow.servlet.Servlets;
import io.undertow.servlet.api.DeploymentInfo;
import io.undertow.servlet.api.DeploymentManager;
import io.undertow.servlet.api.InstanceHandle;
import io.undertow.servlet.api.ServletContainerInitializerInfo;
import jakarta.inject.Singleton;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import org.xnio.Option;
import org.xnio.Options;
import org.xnio.Sequence;
import org.xnio.SslClientAuthMode;
import org.xnio.conduits.StreamSinkConduit;

/**
 * Factory for the undertow server.
 *
 * @author graemerocher
 * @since 1.0
 */
@Factory
public class UndertowFactory extends ServletServerFactory {
    /**
     * Priority of the gzip encoder; there is only one, so any positive value will do.
     */
    private static final int GZIP_ENCODING_PRIORITY = 100;

    private final UndertowConfiguration configuration;
    private final @Nullable Router router;
    private final AtomicReference<@Nullable GracefulShutdownHandler> gracefulShutdownHandler = new AtomicReference<>();
    private final AtomicReference<@Nullable ExecutorService> handlerExecutor = new AtomicReference<>();
    private final AtomicReference<@Nullable HttpHandler> rootHandler = new AtomicReference<>();
    private final AtomicReference<@Nullable DeploymentManager> deploymentManager = new AtomicReference<>();

    /**
     * Default constructor.
     *
     * @param resourceResolver             The resource resolver
     * @param configuration                The configuration
     * @param sslConfiguration             The SSL configuration
     * @param applicationContext           The app context
     * @param staticResourceConfigurations The static resource configs
     */
    public UndertowFactory(
            ResourceResolver resourceResolver,
            UndertowConfiguration configuration,
            SslConfiguration sslConfiguration,
            ApplicationContext applicationContext,
            List<ServletStaticResourceConfiguration> staticResourceConfigurations) {
        super(resourceResolver, configuration, sslConfiguration, applicationContext, staticResourceConfigurations);
        this.configuration = configuration;
        this.router = applicationContext.findBean(Router.class).orElse(null);
    }

    @Override
    public UndertowConfiguration getServerConfiguration() {
        return (UndertowConfiguration) super.getServerConfiguration();
    }

    /**
     * The handler that {@link UndertowServer} uses to stop accepting requests during a graceful shutdown.
     *
     * @return The graceful shutdown handler wrapping the deployment, or {@code null} if the server has not been built
     * @since 6.2.0
     */
    @Nullable
    GracefulShutdownHandler getGracefulShutdownHandler() {
        return gracefulShutdownHandler.get();
    }

    /**
     * The handler installed on the builder as the root handler of the server: the deployment, with its compression,
     * graceful shutdown and access log.
     *
     * @return The handler, or {@code null} if the builder has not been built
     * @since 6.3.0
     */
    @Nullable
    HttpHandler getRootHandler() {
        return rootHandler.get();
    }

    /**
     * The manager of the servlet deployment the builder serves, as {@link Servlets#defaultContainer()} returned it when
     * the deployment was added.
     *
     * @return The manager, or {@code null} if the builder has not been built
     * @since 6.3.0
     */
    @Nullable
    DeploymentManager getDeploymentManager() {
        return deploymentManager.get();
    }

    /**
     * Shuts down the executor the servlet deployment runs on, if this factory supplied one. Called by
     * {@link UndertowServer} when the server stops; Undertow only stops executors it created itself.
     */
    void shutdownHandlerExecutor() {
        ExecutorService executor = handlerExecutor.getAndSet(null);
        if (executor != null) {
            executor.shutdown();
        }
    }

    /**
     * The undertow builder bean.
     *
     * @param deploymentInfo       The deployment info
     * @param servletConfiguration The servlet configuration
     * @return The builder
     */
    @Singleton
    @Primary
    protected Undertow.Builder undertowBuilder(DeploymentInfo deploymentInfo, MicronautServletConfiguration servletConfiguration) {
        final Undertow.Builder builder = configuration.getUndertowBuilder();
        int port = getConfiguredPort();
        String host = getConfiguredHost();


        final String cp = getContextPath();
        final DeploymentManager deploymentManager = Servlets.defaultContainer().addDeployment(deploymentInfo);
        this.deploymentManager.set(deploymentManager);
        deploymentManager
                .deploy();
        HttpHandler httpHandler;
        try {
            httpHandler = Handlers.path(Handlers.redirect(cp))
                    .addPrefixPath(cp, deploymentManager.start());
        } catch (ServletException e) {
            throw new ServerStartupException("Error starting Undertow server: " + e.getMessage(), e);
        }
        // compression sits inside the access log, so the log records the bytes that actually went out
        httpHandler = compressIfEnabled(httpHandler);
        // a graceful shutdown refuses new requests through this handler while in-flight ones complete; it sits inside
        // the access log so that the refusals are logged too
        GracefulShutdownHandler shutdownHandler = new GracefulShutdownHandler(httpHandler);
        this.gracefulShutdownHandler.set(shutdownHandler);
        httpHandler = shutdownHandler;
        UndertowConfiguration serverConfiguration = getServerConfiguration();
        UndertowConfiguration.AccessLogConfiguration accessLogConfiguration = serverConfiguration.getAccessLogConfiguration().orElse(null);
        if (accessLogConfiguration != null) {
            httpHandler = new AccessLogHandler(
                httpHandler,
                accessLogConfiguration.builder.build(),
                accessLogConfiguration.getPattern(),
                getApplicationContext().getClassLoader()
            );
        }
        this.rootHandler.set(httpHandler);
        builder.setHandler(httpHandler);

        final SslConfiguration sslConfiguration = getSslConfiguration();
        if (sslConfiguration.isEnabled()) {
            int sslPort = sslConfiguration.getPort();
            if (sslPort == SslConfiguration.DEFAULT_PORT && getEnvironment().getActiveNames().contains(Environment.TEST)) {
                sslPort = 0; // random port
            }
            int finalSslPort = sslPort;
            SSLContext sslContext = build(sslConfiguration).orElse(null);
            if (sslContext != null) {
                // applied before the user supplied socket options so that those can still override them
                applySslSocketOptions(builder, sslConfiguration);
                builder.addHttpsListener(
                    finalSslPort,
                    host,
                    sslContext
                );
                if (getServerConfiguration().isDualProtocol()) {
                    builder.addHttpListener(
                        port,
                        host
                    );
                }
                applyAdditionalPorts(builder, host, port, sslContext);
            } else {
                builder.addHttpListener(
                    port,
                    host
                );
                applyAdditionalPorts(builder, host, port, null);
            }

        } else {
            builder.addHttpListener(
                port,
                host
            );
            applyAdditionalPorts(builder, host, port, null);
        }

        if (getServerConfiguration().getHttpVersion() == io.micronaut.http.HttpVersion.HTTP_2_0) {
            // Undertow supports HTTP/2 natively, over TLS via ALPN and in the clear via the h2c upgrade, but only
            // when asked; Jetty and Tomcat already honour micronaut.server.http-version, so this brings Undertow level
            builder.setServerOption(UndertowOptions.ENABLE_HTTP2, true);
        }

        if (servletConfiguration.getMaxThreads() != null) {
            builder.setServerOption(Options.WORKER_TASK_MAX_THREADS, servletConfiguration.getMaxThreads());
            if (servletConfiguration.getMinThreads() != null) {
                builder.setServerOption(Options.WORKER_TASK_CORE_THREADS, servletConfiguration.getMinThreads());
            }
        }
        // Undertow refuses an entity over 2MB by default, regardless of micronaut.server.max-request-size. The server
        // enforces that limit itself and answers 413, where Undertow would drop the connection: Undertow's own limit
        // is off, unless a server option below sets it
        builder.setServerOption(UndertowOptions.MAX_ENTITY_SIZE, -1L);
        builder.setServerOption(UndertowOptions.MULTIPART_MAX_ENTITY_SIZE, -1L);
        ClassLoader optionClassLoader = getEnvironment().getClassLoader();
        Map<String, String> serverOptions = configuration.getServerOptions();
        serverOptions.forEach((key, value) -> {
            Object opt = ReflectionUtils.findDeclaredField(UndertowOptions.class, key)
                    .map(field -> {
                        field.setAccessible(true);
                        try {
                            return field.get(UndertowOptions.class);
                        } catch (IllegalAccessException e) {
                            return null;
                        }
                    }).orElse(null);

            if (opt instanceof Option) {
                setServerOption(builder, (Option<?>) opt, value, optionClassLoader);
            } else {
                builder.setServerOption(Option.simple(UndertowOptions.class, key, String.class), value);
            }
        });
        Map<String, String> workerOptions = configuration.getWorkerOptions();
        workerOptions.forEach((key, value) -> {
            Object opt = getOptionValue(key);

            if (opt instanceof Option) {
                setWorkerOption(builder, (Option<?>) opt, value, optionClassLoader);
            } else {
                builder.setWorkerOption(Option.simple(Options.class, key, String.class), value);
            }
        });
        Map<String, String> socketOptions = configuration.getSocketOptions();
        socketOptions.forEach((key, value) -> {
            Object opt = getOptionValue(key);

            if (opt instanceof Option) {
                setSocketOption(builder, (Option<?>) opt, value, optionClassLoader);
            } else {
                builder.setSocketOption(Option.simple(Options.class, key, String.class), value);
            }
        });
        return builder;
    }

    /**
     * Wraps the handler so responses are compressed when the client accepts it.
     *
     * <p>Undertow compresses responses itself, so the shared configuration is wired to its encoder rather than
     * reimplemented: it already settles HEAD, ranges, already encoded bodies and the {@code Vary} header.</p>
     *
     * @param httpHandler The handler serving requests
     * @return The handler to install on the builder
     */
    private HttpHandler compressIfEnabled(HttpHandler httpHandler) {
        ServletCompressionConfiguration compression = getApplicationContext()
            .findBean(ServletCompressionConfiguration.class)
            .orElse(null);
        if (compression == null || !compression.isEnabled()) {
            return httpHandler;
        }
        Predicate compressible = compressible(compression.getContentTypes(), compression.getThreshold());
        ContentEncodingProvider weakEtagGzip = weakEtagGzip();
        HttpHandler encoding = new EncodingHandler(new ContentEncodingRepository()
            .addEncodingHandler(
                "gzip",
                weakEtagGzip,
                GZIP_ENCODING_PRIORITY,
                compressible
            ))
            .setNext(httpHandler)
            // RFC 9110 12.5.3: without an acceptable encoding the Accept-Encoding header is disregarded and the
            // response is sent as it is, rather than answered with 406
            .setNoEncodingHandler(httpHandler);
        return exchange -> {
            // added before the encoding handler adds its own, so it sees the headers that one sets
            exchange.addResponseWrapper(UndertowFactory::withoutIdentityEncoding);
            encoding.handleRequest(exchange);
        };
    }

    /**
     * Drops a {@code Content-Encoding: identity} header: identity is not a content coding a response names
     * (RFC 9110 8.4.1), Undertow sets it when the client asked for it.
     *
     * @param factory The factory of the wrapped conduit
     * @param exchange The exchange
     * @return The conduit
     */
    private static StreamSinkConduit withoutIdentityEncoding(ConduitFactory<StreamSinkConduit> factory, HttpServerExchange exchange) {
        HeaderMap headers = exchange.getResponseHeaders();
        String contentEncoding = headers.getFirst(Headers.CONTENT_ENCODING);
        if (contentEncoding != null && Headers.IDENTITY.equalToString(contentEncoding.trim())) {
            headers.remove(Headers.CONTENT_ENCODING);
        }
        return factory.create();
    }

    /**
     * Whether a response is worth compressing: its type benefits and it is large enough to pay for the encoding.
     *
     * <p>Undertow's own size predicates read the request, so the response is inspected here instead. The response
     * headers are available because Undertow resolves this predicate when it wraps the response conduit, as the
     * response is committed after the handler has run, not when the EncodingHandler receives the request.</p>
     *
     * @param contentTypes The content types to compress
     * @param threshold The size from which a body is compressed
     * @return The predicate
     */
    private static Predicate compressible(Set<String> contentTypes, long threshold) {
        return exchange -> {
            String contentType = exchange.getResponseHeaders().getFirst(Headers.CONTENT_TYPE);
            if (contentType == null) {
                return false;
            }
            int parameters = contentType.indexOf(';');
            String bare = (parameters == -1 ? contentType : contentType.substring(0, parameters)).trim();
            if (contentTypes.stream().noneMatch(bare::equalsIgnoreCase)) {
                return false;
            }
            String length = exchange.getResponseHeaders().getFirst(Headers.CONTENT_LENGTH);
            if (length == null) {
                return true;
            }
            try {
                return Long.parseLong(length) >= threshold;
            } catch (NumberFormatException _) {
                return true;
            }
        };
    }

    /**
     * Gzip that weakens a strong entity tag: the compressed bytes are not those a strong entity tag names, so the
     * tag of a response compressed on the fly is the weak tag of the resource, as on the Netty server and Tomcat.
     *
     * @return The encoding provider
     */
    private static ContentEncodingProvider weakEtagGzip() {
        ContentEncodingProvider gzip = new GzipEncodingProvider();
        return () -> (factory, exchange) -> {
            HeaderMap headers = exchange.getResponseHeaders();
            String etag = headers.getFirst(Headers.ETAG);
            if (etag != null && !etag.startsWith("W/")) {
                headers.put(Headers.ETAG, "W/" + etag);
            }
            return gzip.getResponseWrapper().wrap(factory, exchange);
        };
    }

    private void applyAdditionalPorts(Undertow.Builder builder, String host, int serverPort, @Nullable SSLContext sslContext) {
        if (router != null) {
            Set<Integer> exposedPorts = router.getExposedPorts();
            if (CollectionUtils.isNotEmpty(exposedPorts)) {
                for (Integer exposedPort : exposedPorts) {
                    if (!exposedPort.equals(serverPort)) {
                        addListener(builder, host, sslContext, exposedPort);
                    }
                }
            }
        }
    }

    private static void addListener(Undertow.Builder builder, String host, @Nullable SSLContext sslContext, Integer exposedPort) {
        if (sslContext != null) {
            builder.addHttpsListener(exposedPort, host, sslContext);
        } else {
            builder.addHttpListener(exposedPort, host);
        }
    }

    private @Nullable Object getOptionValue(String key) {
        return ReflectionUtils.findDeclaredField(Options.class, key)
                .map(field -> {
                    field.setAccessible(true);
                    try {
                        return field.get(Options.class);
                    } catch (IllegalAccessException e) {
                        return null;
                    }
                }).orElse(null);
    }

    /**
     * The undertow bean.
     *
     * @param builder The builder
     * @return The undertow bean
     */
    @Singleton
    @Primary
    protected Undertow undertowServer(Undertow.Builder builder) {
        return builder.build();
    }

    /**
     * The deployment info bean.
     *
     * @param servletConfiguration The servlet configuration.
     * @return The deployment info
     * @deprecated Use {@link #deploymentInfo(MicronautServletConfiguration, Collection)}
     */
    @Deprecated(forRemoval = true, since = "4.8.0")
    protected DeploymentInfo deploymentInfo(MicronautServletConfiguration servletConfiguration) {
        return deploymentInfo(servletConfiguration, getApplicationContext().getBeansOfType(ServletContainerInitializer.class));
    }

    /**
     * The deployment info bean.
     *
     * @param servletConfiguration The servlet configuration.
     * @param servletInitializers The servlet initializer
     * @return The deployment info
     */
    @Singleton
    @Primary
    protected DeploymentInfo deploymentInfo(MicronautServletConfiguration servletConfiguration, Collection<ServletContainerInitializer> servletInitializers) {
        final String cp = getContextPath();
        for (ServletContainerInitializer servletInitializer : servletInitializers) {
            if (servletInitializer instanceof MicronautServletInitializer micronautServletInitializer) {
                getStaticResourceConfigurations().forEach(config ->
                    micronautServletInitializer.addMicronautServletMapping(config.getMapping())
                );
            }
        }
        DeploymentInfo deploymentInfo = Servlets.deployment()
            .setDeploymentName(servletConfiguration.getName())
            .setClassLoader(getEnvironment().getClassLoader())
            .setContextPath(cp)
            // a multipart filename or field without a charset of its own is UTF-8, like on the other servers,
            // not ISO-8859-1, Undertow's default
            .setDefaultRequestEncoding(getServerConfiguration().getDefaultCharset().name());
        if (servletConfiguration.isEnableVirtualThreads()) {
            // without this every servlet invocation runs on the XNIO worker pool, eight threads per core by default,
            // and enable-virtual-threads was silently ignored: a blocking controller capped out at that pool's size
            ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("undertow-handler-", 1L).factory()
            );
            handlerExecutor.set(executor);
            deploymentInfo.setExecutor(executor);
        }
        for (ServletContainerInitializer servletInitializer : servletInitializers) {
            deploymentInfo
                .addServletContainerInitializer(new ServletContainerInitializerInfo(
                    servletInitializer.getClass(),
                    () -> new InstanceHandle<>() {
                        @Override
                        public ServletContainerInitializer getInstance() {
                            return servletInitializer;
                        }

                        @Override
                        public void release() {

                        }
                    },
                    Set.of(servletInitializer.getClass())
                ));
        }
        return deploymentInfo;
    }

    private static void applySslSocketOptions(Undertow.Builder builder, SslConfiguration sslConfiguration) {
        // only set when configured, so that a mode set directly on the builder is kept. When unset, XNIO does not
        // request a client certificate (NOT_REQUESTED), like Tomcat (certificateVerification none); note that Jetty
        // instead defaults to NEED when micronaut.ssl.client-authentication is not configured
        sslConfiguration.getClientAuthentication().ifPresent(clientAuthentication ->
            builder.setSocketOption(Options.SSL_CLIENT_AUTH_MODE, switch (clientAuthentication) {
                case NEED -> SslClientAuthMode.REQUIRED;
                case WANT -> SslClientAuthMode.REQUESTED;
            })
        );
        sslConfiguration.getProtocols().ifPresent(protocols ->
            builder.setSocketOption(Options.SSL_ENABLED_PROTOCOLS, Sequence.of(protocols))
        );
        sslConfiguration.getCiphers().ifPresent(ciphers ->
            builder.setSocketOption(Options.SSL_ENABLED_CIPHER_SUITES, Sequence.of(ciphers))
        );
    }

    // configuration values are strings, so typed options (for example SSL_CLIENT_AUTH_MODE or
    // SSL_ENABLED_PROTOCOLS) are parsed into the option's type rather than stored as strings, which XNIO would
    // reject with a ClassCastException when the option is read. An option type XNIO has no parser for (only
    // SSL_RNG_OPTIONS, an OptionMap) now fails at startup with an IllegalArgumentException instead
    private static <T> void setServerOption(Undertow.Builder builder, Option<T> option, String value, ClassLoader classLoader) {
        builder.setServerOption(option, option.parseValue(value, classLoader));
    }

    private static <T> void setWorkerOption(Undertow.Builder builder, Option<T> option, String value, ClassLoader classLoader) {
        builder.setWorkerOption(option, option.parseValue(value, classLoader));
    }

    private static <T> void setSocketOption(Undertow.Builder builder, Option<T> option, String value, ClassLoader classLoader) {
        builder.setSocketOption(option, option.parseValue(value, classLoader));
    }
}
