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
package io.micronaut.servlet.jetty;

import static io.micronaut.core.util.StringUtils.isEmpty;

import ch.qos.logback.access.jetty.RequestLogImpl;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.Environment;
import io.micronaut.context.exceptions.ConfigurationException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.io.ResourceResolver;
import io.micronaut.core.util.StringUtils;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.http.ssl.ClientAuthentication;
import io.micronaut.http.ssl.KeyExchangeGroups;
import io.micronaut.http.ssl.SslConfiguration;
import io.micronaut.http.ssl.SslConfigurationException;
import io.micronaut.inject.qualifiers.Qualifiers;
import io.micronaut.servlet.engine.ServletCompressionConfiguration;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.servlet.engine.MicronautServletConfiguration;
import io.micronaut.servlet.http.server.ServletServerFactory;
import io.micronaut.servlet.http.server.ServletStaticResourceConfiguration;
import io.micronaut.servlet.http.server.TlsKeyExchangeGroups;
import jakarta.inject.Singleton;
import jakarta.servlet.ServletContainerInitializer;

import java.security.KeyStore;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.stream.Stream;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.CustomRequestLog;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.RequestLog;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.handler.ContextHandlerCollection;
import org.eclipse.jetty.server.handler.gzip.GzipHandler;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.server.handler.CrossOriginHandler;
import org.eclipse.jetty.util.resource.Resource;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Factory for the Jetty server.
 *
 * @author graemerocher
 * @since 1.0
 */
@Factory
public class JettyFactory extends ServletServerFactory {

    private static final Logger LOG = LoggerFactory.getLogger(JettyFactory.class);

    private final JettyConfiguration jettyConfiguration;

    /**
     * Default constructor.
     *
     * @param resourceResolver             The resource resolver
     * @param serverConfiguration          The server config
     * @param sslConfiguration             The SSL config
     * @param applicationContext           The app context
     * @param staticResourceConfigurations The static resource configs
     */
    public JettyFactory(
        ResourceResolver resourceResolver,
        JettyConfiguration serverConfiguration,
        SslConfiguration sslConfiguration,
        ApplicationContext applicationContext,
        List<ServletStaticResourceConfiguration> staticResourceConfigurations) {
        super(
            resourceResolver,
            serverConfiguration,
            sslConfiguration,
            applicationContext,
            staticResourceConfigurations
        );
        this.jettyConfiguration = serverConfiguration;
    }

    /**
     * Builds the Jetty server bean.
     *
     * @param applicationContext    This application context
     * @param configuration         The servlet configuration
     * @param jettySslConfiguration The Jetty SSL config
     * @return The Jetty server bean
     */
    protected Server jettyServer(
        ApplicationContext applicationContext,
        MicronautServletConfiguration configuration,
        JettyConfiguration.JettySslConfiguration jettySslConfiguration
    ) throws Exception {
        return jettyServer(
            applicationContext,
            configuration,
            jettySslConfiguration,
            applicationContext.getBeansOfType(ServletContainerInitializer.class)
        );
    }

    /**
     * Builds the Jetty server bean.
     *
     * @param applicationContext          This application context
     * @param configuration               The servlet configuration
     * @param jettySslConfiguration       The Jetty SSL config
     * @param servletContainerInitializers The micronaut servlet initializer
     * @return The Jetty server bean
     */
    protected Server jettyServer(
        ApplicationContext applicationContext,
        MicronautServletConfiguration configuration,
        JettyConfiguration.JettySslConfiguration jettySslConfiguration,
        Collection<ServletContainerInitializer> servletContainerInitializers
    ) throws Exception {
        return jettyServer(
            applicationContext,
            configuration,
            jettySslConfiguration,
            servletContainerInitializers,
            null
        );
    }

    /**
     * Builds the Jetty server bean.
     *
     * @param applicationContext          This application context
     * @param configuration               The servlet configuration
     * @param jettySslConfiguration       The Jetty SSL config
     * @param servletContainerInitializers The micronaut servlet initializer
     * @param requestLog                  The access log
     * @return The Jetty server bean
     */
    @Singleton
    @Primary
    protected Server jettyServer(
        ApplicationContext applicationContext,
        MicronautServletConfiguration configuration,
        JettyConfiguration.JettySslConfiguration jettySslConfiguration,
        Collection<ServletContainerInitializer> servletContainerInitializers,
        @Nullable RequestLog requestLog
    ) throws Exception {
        final String host = getConfiguredHost();
        final Integer port = getConfiguredPort();
        String contextPath = getContextPath();

        Server server = newServer(applicationContext, configuration);
        // open the connectors only once the context and the Micronaut servlet have started, so a connection
        // accepted by the port is served rather than queued until the application is ready
        server.setOpenEarly(false);

        if (requestLog != null) {
            server.setRequestLog(requestLog);
        }

        final ServletContextHandler contextHandler = newJettyContext(server, contextPath);
        // Jetty refuses a URL-encoded form over 200000 bytes by default, a limit of its own on top of
        // micronaut.server.max-request-size, which the server enforces itself and answers with 413
        long maxRequestSize = getServerConfiguration().getMaxRequestSize();
        contextHandler.setMaxFormContentSize(maxRequestSize > 0 && maxRequestSize < Integer.MAX_VALUE ? (int) maxRequestSize : -1);
        server.setHandler(contextHandler);
        configureServletInitializer(server, contextHandler, servletContainerInitializers);
        ResourceFactory resourceFactory = ResourceFactory.of(server);

        final SslConfiguration sslConfiguration = getSslConfiguration();
        ServerConnector https = null;
        if (sslConfiguration.isEnabled()) {
            https = newHttpsConnector(server, sslConfiguration, jettySslConfiguration, resourceFactory);

        }
        final ServerConnector http = newHttpConnector(server, host, port);
        configureConnectors(server, http, https);
        if (sslConfiguration.isEnabled()) {
            checkKeyExchangeGroups(server);
        }

        return server;
    }

    /**
     * Fails if the TLS key exchange groups apply, but an HTTPS connector, for example one of a subclass, has an
     * {@link SslContextFactory} that does not apply them.
     */
    private void checkKeyExchangeGroups(Server server) {
        if (!KeyExchangeGroups.isConfigured(TlsKeyExchangeGroups.serverConfiguration(getSslConfiguration(), getApplicationContext()))) {
            return;
        }
        for (Connector connector : server.getConnectors()) {
            for (ConnectionFactory connectionFactory : connector.getConnectionFactories()) {
                if (connectionFactory instanceof SslConnectionFactory ssl
                    && !(ssl.getSslContextFactory() instanceof KeyExchangeGroupsSslContextFactory)) {
                    throw new SslConfigurationException("The TLS key exchange groups cannot be applied to the Jetty SslContextFactory "
                        + ssl.getSslContextFactory().getClass().getName() + " of connector " + connector);
                }
            }
        }
    }

    /**
     * @param jettyRequestLog the jetty request log configuration.
     * @return {@link CustomRequestLog}.
     */
    @Singleton
    @Requires(property = JettyConfiguration.JettyRequestLog.ENABLED_PROPERTY, value = StringUtils.TRUE)
    RequestLog requestLog(JettyConfiguration.JettyRequestLog jettyRequestLog) {
        return new CustomRequestLog(
            jettyRequestLog.requestLogWriter,
            jettyRequestLog.getPattern()
        );
    }

    /**
     * @param jettyRequestLog the jetty request log configuration.
     * @return {@link RequestLog} logback-access impl.
     */
    @Singleton
    @Primary
    @Requires(property = JettyConfiguration.JettyRequestLog.ENABLED_PROPERTY, value = StringUtils.TRUE)
    @Requires(classes = RequestLogImpl.class)
    RequestLog requestLogImpl(JettyConfiguration.JettyRequestLog jettyRequestLog) {
        RequestLogImpl requestLog = new RequestLogImpl();
        requestLog.setResource(jettyRequestLog.getResourcePath());
        requestLog.setQuiet(jettyRequestLog.isQuiet());
        requestLog.setFileName(jettyRequestLog.getFileName());
        return requestLog;
    }

    /**
     * Create the HTTP connector.
     * @param server The server
     * @param host The host
     * @param port The port
     * @return The server connector.
     */
    protected @NonNull ServerConnector newHttpConnector(@NonNull Server server, @NonNull String host, @NonNull Integer port) {
        HttpConfiguration httpConfig = jettyConfiguration.getHttpConfiguration();
        HttpConnectionFactory http11 = new HttpConnectionFactory(httpConfig);
        HttpServerConfiguration serverConfiguration = getServerConfiguration();
        final ServerConnector http;
        if (serverConfiguration.getHttpVersion() == io.micronaut.http.HttpVersion.HTTP_2_0) {
            HTTP2CServerConnectionFactory h2c = new HTTP2CServerConnectionFactory(httpConfig);
            http = new ServerConnector(server, http11, h2c);
        } else {
            http = new ServerConnector(server, http11);
        }

        http.setPort(port);
        http.setHost(host);
        return http;
    }

    /**
     * Create the HTTPS connector.
     *
     * @param server                The server
     * @param sslConfiguration      The SSL configuration
     * @param jettySslConfiguration The Jetty SSL configuration
     * @param resourceFactory       The Resource factory
     * @return The server connector
     */
    protected @NonNull ServerConnector newHttpsConnector(
        @NonNull Server server,
        @NonNull SslConfiguration sslConfiguration,
        JettyConfiguration.@NonNull JettySslConfiguration jettySslConfiguration, ResourceFactory resourceFactory) throws Exception {
        ServerConnector https;
        final HttpConfiguration httpConfig = jettyConfiguration.getHttpConfiguration();
        int securePort = sslConfiguration.getPort();
        if (securePort == SslConfiguration.DEFAULT_PORT && getEnvironment().getActiveNames().contains(Environment.TEST)) {
            securePort = 0; // random port
        }
        httpConfig.setSecurePort(securePort);

        SslContextFactory.Server sslContextFactory = new KeyExchangeGroupsSslContextFactory();
        updateSslContextFactory(sslContextFactory, resourceFactory, sslConfiguration);

        HttpConfiguration httpsConfig = new HttpConfiguration(httpConfig);
        httpsConfig.addCustomizer(jettySslConfiguration);

        // The ConnectionFactory for HTTP/1.1.
        HttpConnectionFactory http11 = new HttpConnectionFactory(httpsConfig);

        if (getServerConfiguration().getHttpVersion() == io.micronaut.http.HttpVersion.HTTP_2_0) {
            // The ConnectionFactory for HTTP/2.
            HTTP2ServerConnectionFactory h2 = new HTTP2ServerConnectionFactory(httpConfig);
            // The ALPN ConnectionFactory.
            ALPNServerConnectionFactory alpn = new ALPNServerConnectionFactory();
            // The default protocol to use in case there is no negotiation.
            alpn.setDefaultProtocol(http11.getProtocol());
            // The ConnectionFactory for TLS.
            SslConnectionFactory tls = new SslConnectionFactory(sslContextFactory, alpn.getProtocol());
            // The ServerConnector instance.
            https = new ServerConnector(server, tls, alpn, h2, http11);
        } else {
            SslConnectionFactory sslConnectionFactory = new SslConnectionFactory(sslContextFactory, HttpVersion.HTTP_1_1.asString());
            https = new ServerConnector(server,
                sslConnectionFactory,
                http11
            );
        }

        https.setPort(securePort);
        return https;
    }

    /**
     * Updates given ssl context factory with values from ssl configuration, for an SSL context reload. The TLS key
     * exchange groups and protocols of a {@link KeyExchangeGroupsSslContextFactory} are not changed: the returned
     * action applies them once the context is reloaded.
     *
     * @param sslContextFactory the ssl context factory
     * @param resourceFactory the resource factory
     * @return The action that applies the TLS key exchange settings
     * @throws Exception an exception
     */
    Runnable updateSslContextFactory(SslContextFactory.Server sslContextFactory, ResourceFactory resourceFactory) throws Exception {
        return updateSslContextFactory(sslContextFactory, resourceFactory, getSslConfiguration(), true);
    }

    /**
     * Updates given ssl context factory with values from ssl configuration.
     *
     * @param sslContextFactory the ssl context factory
     * @param resourceFactory the resource factory
     * @param sslConfiguration the ssl configuration
     * @throws Exception an exception
     */
    void updateSslContextFactory(SslContextFactory.Server sslContextFactory, ResourceFactory resourceFactory, SslConfiguration sslConfiguration) throws Exception {
        updateSslContextFactory(sslContextFactory, resourceFactory, sslConfiguration, false).run();
    }

    private Runnable updateSslContextFactory(SslContextFactory.Server sslContextFactory,
                                             ResourceFactory resourceFactory,
                                             SslConfiguration sslConfiguration,
                                             boolean reload) throws Exception {
        // the protocols and key exchange groups are read from micronaut.server.ssl, which inherits micronaut.ssl, as
        // a post-quantum policy is set there. They are validated before the factory changes
        SslConfiguration serverSsl = TlsKeyExchangeGroups.serverConfiguration(sslConfiguration, getApplicationContext());
        String[] keyExchangeGroups = TlsKeyExchangeGroups.resolve(serverSsl, null, true, group -> true, "JDK");
        String[] protocols = serverSsl.getProtocols().orElse(null);
        Runnable applyKeyExchange;
        if (sslContextFactory instanceof KeyExchangeGroupsSslContextFactory groupsFactory) {
            // a reload that disables SSL does not stop the HTTPS connector, which keeps its policy
            applyKeyExchange = reload && !serverSsl.isEnabled()
                ? () -> { }
                : () -> groupsFactory.setKeyExchange(keyExchangeGroups, protocols);
        } else if (keyExchangeGroups != null && !reload) {
            throw new SslConfigurationException("The TLS key exchange groups cannot be applied to the Jetty SslContextFactory " + sslContextFactory.getClass().getName());
        } else {
            // a connector with another factory failed the startup when the groups applied then
            if (keyExchangeGroups != null) {
                LOG.warn("The TLS key exchange groups are not applied to the Jetty SslContextFactory {}", sslContextFactory.getClass().getName());
            }
            applyKeyExchange = () -> { };
        }

        ClientAuthentication clientAuth = sslConfiguration.getClientAuthentication().orElse(ClientAuthentication.NEED);
        sslContextFactory.setWantClientAuth(clientAuth == ClientAuthentication.WANT);
        sslContextFactory.setNeedClientAuth(clientAuth == ClientAuthentication.NEED);

        sslConfiguration.getProtocol().ifPresent(sslContextFactory::setProtocol);
        if (protocols != null) {
            sslContextFactory.setIncludeProtocols(protocols);
        }
        sslConfiguration.getCiphers().ifPresent(sslContextFactory::setIncludeCipherSuites);
        configureKeyStore(sslConfiguration, sslContextFactory, resourceFactory);
        configureTrustStore(sslConfiguration, sslContextFactory, resourceFactory);
        return applyKeyExchange;
    }

    /**
     * Configures key store.
     * @param sslConfiguration the {@link SslConfiguration}
     * @param sslContextFactory the {@link SslContextFactory.Server}
     * @param resourceFactory the {@link ResourceFactory}
     */
    protected void configureKeyStore(SslConfiguration sslConfiguration, SslContextFactory.Server sslContextFactory, ResourceFactory resourceFactory) throws Exception {
        Optional<KeyStore> keyStore = getKeyStore(sslConfiguration);
        if (keyStore.isPresent()) {
            sslContextFactory.setKeyStore(keyStore.get());
        } else {
            SslConfiguration.KeyStoreConfiguration keyStoreConfig = sslConfiguration.getKeyStore();
            keyStoreConfig.getPassword().ifPresent(sslContextFactory::setKeyStorePassword);
            keyStoreConfig.getPath().ifPresent(path -> sslContextFactory.setKeyStorePath(resolveStorePath(path, resourceFactory)));
            keyStoreConfig.getProvider().ifPresent(sslContextFactory::setKeyStoreProvider);
            keyStoreConfig.getType().ifPresent(sslContextFactory::setKeyStoreType);
        }
    }

    /**
     * Configures trust store.
     * @param sslConfiguration the {@link SslConfiguration}
     * @param sslContextFactory the {@link SslContextFactory.Server}
     * @param resourceFactory the {@link ResourceFactory}
     */
    protected void configureTrustStore(SslConfiguration sslConfiguration, SslContextFactory.Server sslContextFactory, ResourceFactory resourceFactory) throws Exception {
        Optional<KeyStore> trustStore = getTrustStore(sslConfiguration);
        if (trustStore.isPresent()) {
            sslContextFactory.setTrustStore(trustStore.get());
        } else {
            SslConfiguration.TrustStoreConfiguration trustStoreConfig = sslConfiguration.getTrustStore();
            trustStoreConfig.getPassword().ifPresent(sslContextFactory::setTrustStorePassword);
            trustStoreConfig.getPath().ifPresent(path -> sslContextFactory.setTrustStorePath(resolveStorePath(path, resourceFactory)));
            trustStoreConfig.getProvider().ifPresent(sslContextFactory::setTrustStoreProvider);
            trustStoreConfig.getType().ifPresent(sslContextFactory::setTrustStoreType);
        }
    }

    /**
     * Configures the servlet initializer.
     *
     * @param server                      The server
     * @param contextHandler              The context handler
     * @param servletContainerInitializers The servlet initializers
     */
    protected void configureServletInitializer(Server server, ServletContextHandler contextHandler, Collection<ServletContainerInitializer> servletContainerInitializers) {
        boolean nativeStaticResources = jettyConfiguration.isNativeStaticResources();
        for (ServletContainerInitializer servletContainerInitializer : servletContainerInitializers) {
            contextHandler.addServletContainerInitializer(servletContainerInitializer);
        }

        // by default static resources are served through the Micronaut servlet by the same static resource resolver
        // the other runtimes use, so filters, CORS and the file response configuration apply to them uniformly;
        // Jetty's own ResourceHandler is an opt-in
        Stream<ContextHandler> staticResourceHandlers = nativeStaticResources
            ? getStaticResourceConfigurations().stream().map(servletStaticResourceConfiguration -> toHandler(servletStaticResourceConfiguration, ResourceFactory.of(contextHandler)))
            : Stream.empty();
        List<ContextHandler> resourceHandlers = Stream.concat(Stream.of(contextHandler), staticResourceHandlers).toList();

        ContextHandlerCollection contextHandlerCollection = new ContextHandlerCollection(
            resourceHandlers.toArray(new ContextHandler[0])
        );
        server.setHandler(compressIfEnabled(contextHandlerCollection));
    }

    /**
     * Create the Jetty context.
     *
     * @param server      The server
     * @param contextPath The context path
     * @return The handler
     */
    protected @NonNull ServletContextHandler newJettyContext(@NonNull Server server, @NonNull String contextPath) {
        return new ServletContextHandler(
            contextPath,
            false,
            false
        );
    }

    /**
     * Configures the server connectors.
     *
     * @param server        The server
     * @param http          The HTTP connector
     * @param https         The HTTPS connector if configured.
     */
    protected void configureConnectors(@NonNull Server server, @NonNull ServerConnector http, @Nullable ServerConnector https) {
        HttpServerConfiguration serverConfiguration = getServerConfiguration();
        if (https != null) {
            server.addConnector(https); // must be first
            if (serverConfiguration.isDualProtocol()) {
                server.addConnector(http);
            }
        } else {
            server.addConnector(http);
        }
    }

    /**
     * Create a new server instance.
     *
     * @param applicationContext The application context
     * @param configuration      The configuration
     * @return The server
     */
    protected @NonNull Server newServer(@NonNull ApplicationContext applicationContext, @NonNull MicronautServletConfiguration configuration) {
        QueuedThreadPool threadPool;
        if (configuration.getMaxThreads() != null) {
            if (configuration.getMinThreads() != null) {
                threadPool = new QueuedThreadPool(configuration.getMaxThreads(), configuration.getMinThreads());
            } else {
                threadPool = new QueuedThreadPool(configuration.getMaxThreads());
            }
        } else {
            threadPool = new QueuedThreadPool();
        }

        if (configuration.isEnableVirtualThreads()) {
            threadPool.setVirtualThreadsExecutor(
                applicationContext.getBean(ExecutorService.class, Qualifiers.byName(TaskExecutors.BLOCKING))
            );
        }
        return new Server(threadPool);
    }

    /**
     * For each static resource configuration, create a {@link ContextHandler} that serves the static resources.
     *
     * @param config The static resource configuration
     * @return the context handler
     */
    private ContextHandler toHandler(ServletStaticResourceConfiguration config, ResourceFactory resourceFactory) {
        ResourceHandler resourceHandler = new ResourceHandler();
        Resource[] resourceArray = config.getPaths().stream()
            .map(path -> {
                Resource resource;
                if (path.startsWith(ServletStaticResourceConfiguration.CLASSPATH_PREFIX)) {
                    String cp = path.substring(ServletStaticResourceConfiguration.CLASSPATH_PREFIX.length());
                    resource = resourceFactory.newClassLoaderResource(cp);
                } else {
                    try {
                        resource = resourceFactory.newResource(path);
                    } catch (Exception e) {
                        throw new ConfigurationException("Static resource path doesn't exist: " + path, e);
                    }
                }
                if (resource == null || !resource.exists()) {
                    throw new ConfigurationException("Static resource path doesn't exist: " + path);
                }
                return resource;
            }).toArray(Resource[]::new);

        String path = config.getMapping();
        if (path.endsWith("/**")) {
            path = path.substring(0, path.length() - 3);
        }

        final String mapping = path;

        Resource combined = ResourceFactory.combine(resourceArray);
        resourceHandler.setBaseResource(combined);
        resourceHandler.setDirAllowed(false);
        if (!isEmpty(config.getCacheControl())) {
            resourceHandler.setCacheControl(config.getCacheControl());
        }

        ContextHandler contextHandler = new ContextHandler(path);
        contextHandler.setHandler(resourceHandler);
        contextHandler.setDisplayName("Static Resources " + mapping);

        if (getServerConfiguration().getCors().isEnabled()) {
            addCorsHandler(contextHandler);
        }

        return contextHandler;
    }

    /**
     * Wraps the server's handler so responses are compressed when the client accepts it.
     *
     * <p>Jetty compresses responses itself, so the shared configuration is wired to its encoder rather than
     * reimplemented: it already settles HEAD, ranges, already encoded bodies and the {@code Vary} header.</p>
     *
     * <p>Jetty 12.1 deprecates {@code GzipHandler} in favour of {@code CompressionHandler} from the separate
     * {@code jetty-compression-server} module. It still ships and works, and the replacement is an additional
     * dependency with its own configuration model; moving to it is a change of its own, not part of enabling
     * compression.</p>
     *
     * @param handler The handler serving requests
     * @return The handler to install on the server
     */
    @SuppressWarnings({"java:S5738", "removal"})
    private Handler compressIfEnabled(Handler handler) {
        ServletCompressionConfiguration compression = getApplicationContext()
            .findBean(ServletCompressionConfiguration.class)
            .orElse(null);
        if (compression == null || !compression.isEnabled()) {
            return handler;
        }
        GzipHandler gzipHandler = new GzipHandler();
        gzipHandler.setMinGzipSize(compression.getThreshold());
        compression.getContentTypes().forEach(gzipHandler::addIncludedMimeTypes);
        gzipHandler.setHandler(handler);
        // the tag of a response compressed on the fly is the weak tag of the resource, as on the other servers
        return new WeakCompressedEtagHandler(gzipHandler);
    }

    private void addCorsHandler(ContextHandler contextHandler) {
        CrossOriginHandler cors = new CrossOriginHandler();
        var configs = getServerConfiguration().getCors().getConfigurations().values();
        Duration preflight = null;
        // Derive allowed origins from Micronaut CORS config if present
        Set<String> originPatterns = new HashSet<>();
        for (var c : configs) {
            Long maxAge = c.getMaxAge();
            if (maxAge != null && maxAge > 0 && preflight == null) {
                preflight = Duration.ofSeconds(maxAge);
            }
            var regex = c.getAllowedOriginsRegex();
            if (regex.isPresent()) {
                originPatterns.add(regex.get());
            }
            var origins = c.getAllowedOrigins();
            if (origins != null && !origins.isEmpty()) {
                origins.forEach(origin -> originPatterns.add(getOriginPattern(origin)));
            }
        }
        if (preflight != null) {
            cors.setPreflightMaxAge(preflight);
        }
        if (originPatterns.isEmpty()) {
            originPatterns.add(".*");
        }
        cors.setAllowCredentials(false);
        cors.setAllowedOriginPatterns(originPatterns);
        cors.setAllowedMethods(java.util.Set.of("GET"));
        cors.setAllowedHeaders(java.util.Set.of("*"));
        cors.setHandler(contextHandler.getHandler());
        contextHandler.setHandler(cors);
    }

    /**
     * Builds the origin pattern for a configured allowed origin.
     *
     * <p>Anchored deliberately: an unanchored pattern for {@code https://example.com} also appears inside
     * {@code https://example.com.attacker.test}, so whether that origin is allowed would depend on the matcher
     * rather than on the configuration.</p>
     *
     * @param origin The configured origin
     * @return A regular expression matching exactly that origin
     */
    private static String getOriginPattern(String origin) {
        String p;
        if ("*".equals(origin)) {
            p = ".*";
        } else if (origin.startsWith("http://") || origin.startsWith("https://")) {
            String base = origin.replace(".", "\\.");
            p = "^" + base + "(:\\d+)?$";
        } else {
            String host = java.util.regex.Pattern.quote(origin);
            p = "^https?://" + host + "(:\\d+)?$";
        }
        return p;
    }

    private String resolveStorePath(String path, ResourceFactory resourceFactory) {
        if (path.startsWith(ServletStaticResourceConfiguration.CLASSPATH_PREFIX)) {
            String cp = path.substring(ServletStaticResourceConfiguration.CLASSPATH_PREFIX.length());
            return resourceFactory.newClassLoaderResource(cp).getURI().toString();
        } else {
            return path;
        }
    }
}
