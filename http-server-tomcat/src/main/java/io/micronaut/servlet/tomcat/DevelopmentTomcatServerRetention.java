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

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.BeanContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.order.Ordered;
import io.micronaut.core.type.Argument;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.servlet.http.server.DevelopmentSessionStore;
import jakarta.inject.Singleton;
import org.apache.catalina.Container;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;

import java.util.ArrayList;
import java.util.List;

/**
 * Hands the Tomcat server a generation built to {@link RetainedTomcatServer}, once every other listener of the server
 * bean has seen it, and makes the server the generation runs the {@link Tomcat} bean: the kept server, with the contexts
 * of this generation staged in it, when it can be kept, so that the bean and {@link TomcatServer#getServer()} are the
 * same running server in every generation.
 *
 * <p>A listener of the server bean, such as a customizer of the application, sees the server this generation built, as
 * it would without restarts, never the kept server another generation started. Only the server a {@link TomcatFactory}
 * builds is handed over: another server bean of the application is left as it is. Before it is, the contexts the
 * generation built that have no session manager of their own get a {@link DevelopmentSessionManager}, unless
 * {@value DevelopmentSessionStore#PERSIST_PROPERTY} is false.</p>
 *
 * <p>The kept server takes only the contexts of the server each generation builds: what a listener of the application
 * changes on the server itself, such as its connectors, engine or host, would not reach it. While the application has
 * such a listener, each generation runs the server it built, as it would without restarts, and no server is kept.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Singleton
@Requires(beans = TomcatFactory.class)
@DevelopmentActive
final class DevelopmentTomcatServerRetention implements BeanCreatedEventListener<Tomcat>, Ordered {

    /**
     * The listeners of the server this module registers, which customize no server.
     */
    private static final List<Class<?>> OWN_LISTENERS = List.of(DevelopmentTomcatServerRetention.class);

    private final RetainedTomcatServer retained;
    private final DevelopmentSessionStore sessions;
    private final boolean persistSessions;
    private final ClassLoader classLoader;
    private final ApplicationContext applicationContext;

    /**
     * @param retained The server kept across restarts
     * @param sessions The container sessions kept across restarts
     * @param persistSessions Whether the sessions are kept across restarts
     * @param applicationContext The application context, whose class loader restores the sessions, and whose listeners
     *                           of the server decide whether it is kept
     */
    DevelopmentTomcatServerRetention(RetainedTomcatServer retained,
                                     DevelopmentSessionStore sessions,
                                     @Value("${" + DevelopmentSessionStore.PERSIST_PROPERTY + ":true}") boolean persistSessions,
                                     ApplicationContext applicationContext) {
        this.retained = retained;
        this.sessions = sessions;
        this.persistSessions = persistSessions;
        this.classLoader = applicationContext.getClassLoader();
        this.applicationContext = applicationContext;
    }

    @Override
    public Tomcat onCreated(BeanCreatedEvent<Tomcat> event) {
        if (!event.getBeanDefinition().getDeclaringType().filter(TomcatFactory.class::isAssignableFrom).isPresent()) {
            // a server bean of the application's own, which is not the one the embedded server runs
            return event.getBean();
        }
        Tomcat built = event.getBean();
        if (persistSessions) {
            List<Context> contexts = new ArrayList<>();
            for (Container child : built.getHost().findChildren()) {
                if (child instanceof Context context) {
                    contexts.add(context);
                }
            }
            DevelopmentSessionManager.install(contexts, sessions, classLoader);
        }
        return retained.serve(built, !customisesServer(applicationContext));
    }

    @Override
    public int getOrder() {
        // after every other listener of the server, which customizes the server this generation built
        return Ordered.LOWEST_PRECEDENCE;
    }

    /**
     * Whether a listener of the application customizes the server: one of the {@link Tomcat} bean, or of a supertype of
     * it other than {@link Object}, which a generic listener of every bean is not counted as.
     */
    @SuppressWarnings("rawtypes")
    private static boolean customisesServer(BeanContext beanContext) {
        for (BeanDefinition<BeanCreatedEventListener> definition : beanContext.getBeanDefinitions(BeanCreatedEventListener.class)) {
            if (OWN_LISTENERS.contains(definition.getBeanType())) {
                continue;
            }
            List<Argument<?>> arguments = definition.getTypeArguments(BeanCreatedEventListener.class);
            Class<?> type = arguments.isEmpty() ? Object.class : arguments.get(0).getType();
            if (type != Object.class && type.isAssignableFrom(Tomcat.class)) {
                return true;
            }
        }
        return false;
    }
}
