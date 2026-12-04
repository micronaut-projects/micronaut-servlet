/*
 * Copyright 2017-2025 original authors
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

import io.micronaut.core.annotation.Internal;
import io.micronaut.servlet.http.server.TlsKeyExchangeGroups;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.jspecify.annotations.Nullable;

import javax.net.ssl.SSLParameters;

/**
 * A server {@link SslContextFactory} that applies the TLS key exchange groups of the SSL
 * configuration to its engines, which Jetty has no setting for. With the groups it also applies
 * the configured protocols, as a post-quantum policy relies on TLS 1.3: Jetty itself does not
 * while its context reloads. Both can change on an SSL context reload.
 *
 * @since 6.3.0
 */
@Internal
final class KeyExchangeGroupsSslContextFactory extends SslContextFactory.Server {

    private volatile KeyExchange keyExchange = new KeyExchange(null, null);

    /**
     * @param groups The groups to apply, or {@code null} to keep the engine defaults
     * @param protocols The protocols to apply with the groups, or {@code null} to keep those of Jetty
     */
    void setKeyExchange(String @Nullable [] groups, String @Nullable [] protocols) {
        this.keyExchange = new KeyExchange(groups, protocols);
    }

    @Override
    public SSLParameters customize(SSLParameters sslParams) {
        SSLParameters parameters = super.customize(sslParams);
        KeyExchange current = keyExchange;
        if (current.groups != null) {
            if (current.protocols != null) {
                parameters.setProtocols(current.protocols);
            }
            TlsKeyExchangeGroups.apply(parameters, current.groups);
        }
        return parameters;
    }

    private record KeyExchange(String @Nullable [] groups, String @Nullable [] protocols) {
    }
}
