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
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.order.Ordered;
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
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Singleton
@Requires(beans = TomcatFactory.class)
@DevelopmentActive
final class DevelopmentTomcatServerRetention implements BeanCreatedEventListener<Tomcat>, Ordered {

    private final RetainedTomcatServer retained;
    private final DevelopmentSessionStore sessions;
    private final boolean persistSessions;
    private final ClassLoader classLoader;

    /**
     * @param retained The server kept across restarts
     * @param sessions The container sessions kept across restarts
     * @param persistSessions Whether the sessions are kept across restarts
     * @param applicationContext The application context, whose class loader restores the sessions
     */
    DevelopmentTomcatServerRetention(RetainedTomcatServer retained,
                                     DevelopmentSessionStore sessions,
                                     @Value("${" + DevelopmentSessionStore.PERSIST_PROPERTY + ":true}") boolean persistSessions,
                                     ApplicationContext applicationContext) {
        this.retained = retained;
        this.sessions = sessions;
        this.persistSessions = persistSessions;
        this.classLoader = applicationContext.getClassLoader();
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
        return retained.serve(built);
    }

    @Override
    public int getOrder() {
        // after every other listener of the server, which customizes the server this generation built
        return Ordered.LOWEST_PRECEDENCE;
    }
}
