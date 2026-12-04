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
 * configuration to its engines. Jetty has no setting for them. The groups can change on an SSL
 * context reload.
 *
 * @since 6.3.0
 */
@Internal
final class KeyExchangeGroupsSslContextFactory extends SslContextFactory.Server {

    private volatile String @Nullable [] keyExchangeGroups;

    /**
     * @param keyExchangeGroups The groups to apply, or {@code null} to keep the engine defaults
     */
    void setKeyExchangeGroups(String @Nullable [] keyExchangeGroups) {
        this.keyExchangeGroups = keyExchangeGroups;
    }

    @Override
    public SSLParameters customize(SSLParameters sslParams) {
        return TlsKeyExchangeGroups.apply(super.customize(sslParams), keyExchangeGroups);
    }
}
