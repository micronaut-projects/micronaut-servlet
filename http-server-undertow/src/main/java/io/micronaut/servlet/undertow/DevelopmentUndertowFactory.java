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
package io.micronaut.servlet.undertow;

import io.micronaut.context.BeanContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Primary;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.type.Argument;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.web.router.Router;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.TreeSet;

/**
 * Builds the Undertow server of a generation of the application in development mode, in place of
 * {@link UndertowFactory#undertowServer(Undertow.Builder)}: the server kept across restarts by
 * {@link RetainedUndertowServer}, with the generation's deployment staged behind its gate, or, when none is kept or the
 * generation listens otherwise, one built from the generation's builder with the gate as its root handler, kept from
 * then on.
 *
 * <p>A generation whose builder a {@code BeanCreatedEventListener<Undertow.Builder>} customises runs a server of its
 * own instead, built from its builder as in production and stopped with it: such a listener may replace the root
 * handler, add listeners with handlers of their own or change options, none of which the gate of a kept server would
 * follow from one generation to the next.</p>
 *
 * <p>Not a subclass of {@link UndertowFactory}: a subclass of a factory produces every bean of the factory again.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Factory
@Requires(beans = UndertowFactory.class)
@DevelopmentActive
final class DevelopmentUndertowFactory {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentUndertowFactory.class);

    /**
     * The Undertow server the generation runs.
     *
     * @param beanContext The bean context, whose listeners of the builder are looked for
     * @param factory The factory, which built the generation's handler and deployment
     * @param builder The generation's builder
     * @param router The router, whose exposed ports the server listens on
     * @param retained The server kept across restarts
     * @param webSockets The worker of the JSR-356 container of the deployment, if any
     * @return The server, not started for the first generation
     */
    @Singleton
    @Primary
    @Replaces(bean = Undertow.class, factory = UndertowFactory.class)
    Undertow developmentUndertowServer(BeanContext beanContext,
                                       UndertowFactory factory,
                                       Undertow.Builder builder,
                                       @Nullable Router router,
                                       RetainedUndertowServer retained,
                                       @Nullable DevelopmentUndertowWebSockets webSockets) {
        HttpHandler handler = factory.getRootHandler();
        if (handler == null) {
            throw new IllegalStateException("The Undertow factory built no handler");
        }
        if (customisesBuilder(beanContext)) {
            LOG.debug("A listener customises the Undertow builder: the generation runs a server of its own");
            // the ports of a kept server are released for the generation's own
            retained.release();
            Undertow own = builder.build();
            if (webSockets != null) {
                // the JSR-356 container of the deployment uses the worker of the generation's server
                webSockets.own(own);
            }
            return own;
        }
        // the listeners are configured under the prefixes that release the kept server, but for the exposed ports
        String signature = "exposed " + (router == null ? "[]" : new TreeSet<>(router.getExposedPorts()).toString());
        // the deployment the factory added to the static container, rather than the one found there under its name,
        // which another context deploying the same name may have replaced meanwhile
        return retained.serve(builder, new RetainedUndertowServer.Served(handler, factory.getDeploymentManager()), signature);
    }

    /**
     * Whether a listener of the application customises the builder once it is created.
     *
     * @param beanContext The bean context
     * @return True if a listener of the builder, or of a type the builder is, exists: a listener of every bean, of
     * {@code Object}, is not one, as it is no customiser of the builder
     */
    @SuppressWarnings("rawtypes")
    private static boolean customisesBuilder(BeanContext beanContext) {
        for (BeanDefinition<BeanCreatedEventListener> definition : beanContext.getBeanDefinitions(BeanCreatedEventListener.class)) {
            List<Argument<?>> arguments = definition.getTypeArguments(BeanCreatedEventListener.class);
            Class<?> type = arguments.isEmpty() ? Object.class : arguments.get(0).getType();
            if (type != Object.class && type.isAssignableFrom(Undertow.Builder.class)) {
                return true;
            }
        }
        return false;
    }
}
