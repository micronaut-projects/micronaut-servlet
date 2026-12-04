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

import io.micronaut.core.annotation.Internal;
import io.micronaut.http.ssl.KeyExchangeGroups;
import io.micronaut.http.ssl.SslConfiguration;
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
import java.security.SecureRandom;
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
     * Resolve the groups for a server whose TLS engine is the JDK engine of the given context.
     *
     * @param ssl The SSL configuration
     * @param context The context the engines come from, or {@code null} for the default context
     * @return The groups in order of preference, or {@code null} to keep the engine defaults
     * @throws io.micronaut.http.ssl.SslConfigurationException If the configuration is invalid or not supported
     */
    public static String @Nullable [] resolve(SslConfiguration ssl, @Nullable SSLContext context) {
        return resolve(ssl, context, group -> true, "JDK");
    }

    /**
     * Resolve the groups for a server whose TLS engine is the JDK engine of the given context, and
     * that only accepts some of the groups the JDK supports.
     *
     * @param ssl The SSL configuration
     * @param context The context the engines come from, or {@code null} for the default context
     * @param server Whether the server itself accepts a group
     * @param name The name of the TLS implementation, for error messages
     * @return The groups in order of preference, or {@code null} to keep the engine defaults
     * @throws io.micronaut.http.ssl.SslConfigurationException If the configuration is invalid or not supported
     */
    public static String @Nullable [] resolve(SslConfiguration ssl, @Nullable SSLContext context, Predicate<String> server, String name) {
        if (!ssl.isEnabled() || !KeyExchangeGroups.isConfigured(ssl)) {
            return null;
        }
        SSLContext jdkContext = context != null ? context : ssl.getSslContext();
        List<String> groups = KeyExchangeGroups.resolve(ssl, server.and(KeyExchangeGroups.jdkSupport(jdkContext)), name);
        return groups == null ? null : groups.toArray(String[]::new);
    }

    /**
     * Set the groups on SSL parameters.
     *
     * @param parameters The parameters
     * @param groups The groups from {@link #resolve(SslConfiguration, SSLContext)}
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
     * {@link SSLEngine#getSSLParameters()} returns them.
     *
     * @param context The context
     * @param groups The groups from {@link #resolve(SslConfiguration, SSLContext)}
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

        private SSLParameters apply(SSLParameters parameters) {
            TlsKeyExchangeGroups.apply(parameters, groups);
            if (protocols != null) {
                parameters.setProtocols(protocols);
            }
            return parameters;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) {
            throw new UnsupportedOperationException("Already initialized");
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return delegate.getSocketFactory();
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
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
            engine.setSSLParameters(apply(engine.getSSLParameters()));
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
            return apply(delegate.getDefaultSSLParameters());
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            return delegate.getSupportedSSLParameters();
        }
    }
}
