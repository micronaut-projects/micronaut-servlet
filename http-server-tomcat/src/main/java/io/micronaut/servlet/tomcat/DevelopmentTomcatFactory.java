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
package io.micronaut.servlet.tomcat;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.core.annotation.Internal;
import io.micronaut.servlet.engine.MicronautServletConfiguration;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.servlet.ServletContainerInitializer;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.jspecify.annotations.Nullable;

import java.util.Collection;

/**
 * Produces the Tomcat server of a generation of the application in development mode, in place of the one of the
 * {@link TomcatFactory}: the server the factory builds, or, when it listens as the server kept by
 * {@link RetainedTomcatServer} does, the kept one, with the contexts of the generation staged in it. The {@link Tomcat}
 * bean of every generation is so the server that runs it.
 *
 * <p>Not a subclass of {@link TomcatFactory}: a subclass of a factory produces every bean of the factory again, its
 * connectors included.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Factory
@Requires(beans = TomcatFactory.class)
@DevelopmentActive
final class DevelopmentTomcatFactory {

    /**
     * The Tomcat server of the generation.
     *
     * @param factory The factory, which builds the server
     * @param connector The connector
     * @param httpsConnector The HTTPS connector, if any
     * @param configuration The servlet configuration
     * @param servletInitializers The servlet container initializers
     * @param retained The server kept across restarts
     * @return The server the generation runs: the kept one, possibly running already, or the one built, not started
     */
    @Singleton
    @Primary
    @Replaces(bean = Tomcat.class, factory = TomcatFactory.class)
    Tomcat developmentTomcatServer(TomcatFactory factory,
                                   Connector connector,
                                   @Named("HTTPS") @Nullable Connector httpsConnector,
                                   MicronautServletConfiguration configuration,
                                   Collection<ServletContainerInitializer> servletInitializers,
                                   RetainedTomcatServer retained) {
        return retained.serve(factory.tomcatServer(connector, httpsConnector, configuration, servletInitializers));
    }
}
