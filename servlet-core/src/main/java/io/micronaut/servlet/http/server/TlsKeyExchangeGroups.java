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
package io.micronaut.servlet.http.server;

import io.micronaut.context.ApplicationContext;
import io.micronaut.core.annotation.Internal;
import io.micronaut.http.ssl.KeyExchangeGroups;
import io.micronaut.http.ssl.ServerSslConfiguration;
import io.micronaut.http.ssl.SslConfiguration;
import io.micronaut.http.ssl.SslConfigurationException;
import org.jspecify.annotations.Nullable;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Applies the TLS key exchange groups of {@link SslConfiguration#getKeyExchangeGroups()} and
 * {@link SslConfiguration#getPqcPolicy()} to the JDK TLS engines of the servlet servers.
 *
 * @since 6.3.0
 */
@Internal
public final class TlsKeyExchangeGroups {

    private TlsKeyExchangeGroups() {
    }

    /**
     * The configuration the key exchange settings and protocols are read from: the server SSL
     * configuration ({@code micronaut.server.ssl}, which inherits {@code micronaut.ssl}), as on the
     * Netty server.
     *
     * @param ssl The SSL configuration the server was given
     * @param applicationContext The application context
     * @return The server SSL configuration, or the given one if there is none
     */
    public static SslConfiguration serverConfiguration(SslConfiguration ssl, ApplicationContext applicationContext) {
        if (ssl instanceof ServerSslConfiguration) {
            return ssl;
        }
        return applicationContext.findBean(ServerSslConfiguration.class).<SslConfiguration>map(s -> s).orElse(ssl);
    }

    /**
     * Resolve the groups for a server whose TLS engines come from the given context.
     *
     * @param ssl The SSL configuration
     * @param context The context the engines come from
     * @param defaultProtocols Whether the server enables the default protocols of the context
     * ({@link SSLContext#getDefaultSSLParameters()}) when none are configured
     * @return The groups in order of preference, or {@code null} to keep the engine defaults
     * @throws SslConfigurationException If the configuration is invalid or not supported
     */
    public static String @Nullable [] resolve(SslConfiguration ssl, SSLContext context, boolean defaultProtocols) {
        return resolve(ssl, context, defaultProtocols, group -> true, "JDK");
    }

    /**
     * Resolve the groups for a server whose TLS engines come from the given context, and that only
     * accepts some of the groups the JDK supports.
     *
     * @param ssl The SSL configuration
     * @param context The context the engines come from, or {@code null} for a server that builds
     * its own context of {@link SslConfiguration#getProtocol()} from the default provider
     * @param defaultProtocols Whether the server enables the default protocols of the context
     * ({@link SSLContext#getDefaultSSLParameters()}) when none are configured
     * @param server Whether the server itself accepts a group
     * @param name The name of the TLS implementation, for error messages
     * @return The groups in order of preference, or {@code null} to keep the engine defaults
     * @throws SslConfigurationException If the configuration is invalid or not supported
     */
    public static String @Nullable [] resolve(SslConfiguration ssl, @Nullable SSLContext context, boolean defaultProtocols,
                                              Predicate<String> server, String name) {
        if (!ssl.isEnabled() || !KeyExchangeGroups.isConfigured(ssl)) {
            return null;
        }
        SSLContext serving = context != null ? context : probeContext(ssl);
        List<String> groups = KeyExchangeGroups.resolve(ssl, server.and(KeyExchangeGroups.jdkSupport(serving)), name);
        validateProtocols(ssl, serving, defaultProtocols, groups);
        return groups == null ? null : groups.toArray(String[]::new);
    }

    /**
     * A context of the configured protocol from the default provider, without keys. The servers
     * that build their own context get it from there, and unlike the default context it does not
     * depend on the key and trust store system properties.
     */
    private static SSLContext probeContext(SslConfiguration ssl) {
        String protocol = ssl.getProtocol().orElse("TLS");
        try {
            SSLContext context = SSLContext.getInstance(protocol);
            context.init(new KeyManager[0], new TrustManager[0], null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new SslConfigurationException("Failed to create an SSL context for protocol " + protocol
                + " to determine the supported TLS key exchange groups", e);
        }
    }

    private static void validateProtocols(SslConfiguration ssl, SSLContext context, boolean defaultProtocols, @Nullable List<String> groups) {
        String[] configured = ssl.getProtocols().orElse(null);
        if (configured != null) {
            // the servers drop protocol names they do not know, or fail each connection, rather than fail to start
            List<String> supported = Arrays.asList(context.getSupportedSSLParameters().getProtocols());
            List<String> unknown = Arrays.stream(configured).filter(p -> !supported.contains(p)).toList();
            if (!unknown.isEmpty()) {
                throw new SslConfigurationException("Unsupported TLS protocols " + unknown + ", the TLS implementation supports " + supported);
            }
        } else if (defaultProtocols && groups != null && groups.stream().anyMatch(KeyExchangeGroups::isPostQuantum)) {
            List<String> enabled = Arrays.asList(context.getDefaultSSLParameters().getProtocols());
            if (!enabled.contains(KeyExchangeGroups.TLS_13)) {
                throw new SslConfigurationException("The post-quantum key exchange groups need " + KeyExchangeGroups.TLS_13
                    + ", but the protocols enabled by default for protocol " + ssl.getProtocol().orElse("TLS") + " are " + enabled
                    + ". Configure the protocols to enable");
            }
        }
    }

    /**
     * Set the groups on SSL parameters.
     *
     * @param parameters The parameters
     * @param groups The groups from {@link #resolve}
     * @return The parameters
     */
    public static SSLParameters apply(SSLParameters parameters, String @Nullable [] groups) {
        if (groups != null) {
            parameters.setNamedGroups(groups);
        }
        return parameters;
    }

    /**
     * Wrap a context so that every engine it creates starts with the given groups, and with the
     * given protocols, as a post-quantum policy relies on TLS 1.3. The engines are the engines of
     * the context, not wrappers, so that servers that look for engine features such as ALPN keep
     * finding them. Servers that replace the SSL parameters of an engine must keep its groups, as
     * {@link SSLEngine#getSSLParameters()} returns them. The socket factories of the context are
     * not available, as they would not apply the groups.
     *
     * @param context The context
     * @param groups The groups from {@link #resolve}
     * @param protocols The protocols to enable, or {@code null} to keep the engine defaults
     * @return A context applying the groups, or the given context if there are none
     */
    public static SSLContext withGroups(SSLContext context, String @Nullable [] groups, String @Nullable [] protocols) {
        if (groups == null) {
            return context;
        }
        return new GroupsContext(context, groups.clone(), protocols == null ? null : protocols.clone());
    }

    private static final class GroupsContext extends SSLContext {
        GroupsContext(SSLContext delegate, String[] groups, String @Nullable [] protocols) {
            super(new Spi(delegate, groups, protocols), delegate.getProvider(), delegate.getProtocol());
        }
    }

    private static final class Spi extends SSLContextSpi {
        private final SSLContext delegate;
        private final String[] groups;
        private final String @Nullable [] protocols;

        Spi(SSLContext delegate, String[] groups, String @Nullable [] protocols) {
            this.delegate = delegate;
            this.groups = groups;
            this.protocols = protocols;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) {
            throw new UnsupportedOperationException("Already initialized");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            throw new UnsupportedOperationException("The TLS key exchange groups are only applied to SSL engines");
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            throw new UnsupportedOperationException("The TLS key exchange groups are only applied to SSL engines");
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return withGroups(delegate.createSSLEngine());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return withGroups(delegate.createSSLEngine(host, port));
        }

        private SSLEngine withGroups(SSLEngine engine) {
            SSLParameters parameters = engine.getSSLParameters();
            // null keeps the cipher suites (and protocols, unless configured) as they are: some providers pick
            // them by the client or server mode, which is only set later, unless they were replaced by a copy
            parameters.setCipherSuites(null);
            parameters.setProtocols(protocols);
            parameters.setNamedGroups(groups);
            engine.setSSLParameters(parameters);
            return engine;
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetDefaultSSLParameters() {
            SSLParameters parameters = delegate.getDefaultSSLParameters();
            if (protocols != null) {
                parameters.setProtocols(protocols);
            }
            return apply(parameters, groups);
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }
    }
}
