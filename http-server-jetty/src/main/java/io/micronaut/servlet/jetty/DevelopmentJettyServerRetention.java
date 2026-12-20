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
package io.micronaut.servlet.jetty;

import io.micronaut.context.BeanContext;
import io.micronaut.context.BeanProvider;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.order.Ordered;
import io.micronaut.web.router.Router;
import jakarta.inject.Singleton;
import org.eclipse.jetty.server.Server;

/**
 * Hands the Jetty server a generation built to {@link RetainedJettyServer}, once every other listener of the server bean
 * has seen it, and makes the server the generation runs the {@link Server} bean: the kept server, with the handlers of
 * this generation staged in it, when it can be kept, so that the bean and {@link JettyServer#getServer()} are the same
 * running server in every generation.
 *
 * <p>A listener of the server bean, such as a customizer of the application or the development LiveReload, sees the
 * server this generation built, with its own handlers, as it would without restarts, never the kept server another
 * generation started. Only the server {@link DevelopmentJettyFactory} builds is handed over: another server bean of
 * the application is left as it is.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Singleton
@Requires(beans = JettyFactory.class)
@DevelopmentActive
final class DevelopmentJettyServerRetention implements BeanCreatedEventListener<Server>, Ordered {

    private final RetainedJettyServer retained;
    private final BeanProvider<Router> router;
    private final BeanContext beanContext;

    /**
     * @param retained The server kept across restarts
     * @param router The router, looked up as the server is handed over
     * @param beanContext The bean context, which tells whether connector configurations exist
     */
    DevelopmentJettyServerRetention(RetainedJettyServer retained, BeanProvider<Router> router, BeanContext beanContext) {
        this.retained = retained;
        this.router = router;
        this.beanContext = beanContext;
    }

    @Override
    public Server onCreated(BeanCreatedEvent<Server> event) {
        if (!event.getBeanDefinition().getDeclaringType().filter(DevelopmentJettyFactory.class::equals).isPresent()) {
            // a server bean of the application's own, which is not the one the embedded server runs
            return event.getBean();
        }
        // the production server adds connectors for the ports the routes expose and for connector configurations
        // once built, which a kept, running server must not get again: a server with any is not kept. A connector
        // configuration is created with the server, so whether there is one is told by its definitions alone
        boolean retainable = router.get().getExposedPorts().isEmpty()
            && beanContext.getBeanDefinitions(JettyConfiguration.ConnectorConfiguration.class).isEmpty();
        return retained.serve(event.getBean(), retainable);
    }

    @Override
    public int getOrder() {
        // after every other listener of the server, which customizes the server this generation built
        return Ordered.LOWEST_PRECEDENCE;
    }
}
