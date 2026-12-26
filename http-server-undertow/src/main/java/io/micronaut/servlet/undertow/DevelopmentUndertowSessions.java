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

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.util.StringUtils;
import io.micronaut.servlet.http.server.DevelopmentRequestGate;
import io.micronaut.servlet.http.server.DevelopmentSessionStore;
import io.micronaut.servlet.http.server.DevelopmentSessionStore.SavedSession;
import io.undertow.server.HandlerWrapper;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.SecureRandomSessionIdGenerator;
import io.undertow.server.session.Session;
import io.undertow.server.session.SessionIdGenerator;
import io.undertow.server.session.SessionListener;
import io.undertow.servlet.api.DeploymentInfo;
import io.undertow.servlet.api.SessionPersistenceManager;
import io.undertow.servlet.handlers.ServletRequestContext;
import io.undertow.servlet.spec.HttpServletResponseImpl;
import io.undertow.servlet.spec.HttpSessionImpl;
import io.undertow.servlet.spec.ServletContextImpl;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSessionActivationListener;
import jakarta.servlet.http.HttpSessionEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the container sessions of a generation's deployment across the restarts of the application in development
 * mode. As the deployment stops, Undertow passivates its sessions and hands them to a {@link SessionPersistenceManager}
 * that saves them in the {@link DevelopmentSessionStore} kept across restarts, with the times and the maximum inactive
 * interval of each. The deployment of the next generation restores a session on the first request that asks for it,
 * under the same id, with the maximum inactive interval it was saved with and its attributes deserialized with the class
 * loader of the deployment, the new generation's; a session that expired is not restored.
 *
 * <p>Undertow's own restore, which runs when a persistence manager loads sessions, would give the session a new id,
 * since a servlet deployment does not create a session under an id a client asks for: here the persistence manager
 * loads none, and a handler of the deployment restores the session, creating it under the saved id through the
 * deployment's session id generator. The restored session is new to the request that restores it, and has a new
 * creation time; another request for the same session waits until it is restored, for at most ten seconds, and is
 * answered with a 503 past them, rather than served while attributes of the session are missing. A session that is not
 * requested before the next restart stays saved for the generation after. Undertow undeploys a deployment by destroying
 * its sessions, which tells their listeners and their attributes that they are unbound.</p>
 *
 * <p>Only a session that is live as the deployment stops is saved: one invalidated or timed out by then is not, and
 * one invalidated while it is saved is removed from the store again.</p>
 *
 * <p>Only for a deployment that has no persistence manager of its own, and unless
 * {@value DevelopmentSessionStore#PERSIST_PROPERTY} is false. Once no session saved for the deployment is left to
 * restore, its handler only checks a flag.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Singleton
@DevelopmentActive
@Requires(property = DevelopmentSessionStore.PERSIST_PROPERTY, notEquals = StringUtils.FALSE)
final class DevelopmentUndertowSessions implements BeanCreatedEventListener<DeploymentInfo> {

    /**
     * Logs a session that cannot be saved or restored by the type of the failure only, since the message of an
     * exception of the container may name the session id, which grants its holder the session.
     */
    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentUndertowSessions.class);
    /**
     * The id of the session a handler restores on this thread, which the deployment's generator hands the session.
     */
    private static final ThreadLocal<String> RESTORING = new ThreadLocal<>();
    /**
     * How long a request waits for another to restore the session they both ask for.
     */
    private static final Duration RESTORE_WAIT = Duration.ofSeconds(10);

    private final DevelopmentSessionStore store;
    private final Duration restoreWait;

    /**
     * @param store The container sessions kept across restarts
     */
    @Inject
    DevelopmentUndertowSessions(DevelopmentSessionStore store) {
        this(store, RESTORE_WAIT);
    }

    /**
     * @param store The container sessions kept across restarts
     * @param restoreWait How long a request waits for another to restore the session they both ask for
     */
    DevelopmentUndertowSessions(DevelopmentSessionStore store, Duration restoreWait) {
        this.store = store;
        this.restoreWait = restoreWait;
    }

    @Override
    public DeploymentInfo onCreated(BeanCreatedEvent<DeploymentInfo> event) {
        DeploymentInfo deployment = event.getBean();
        if (deployment.getSessionPersistenceManager() == null) {
            SessionIdGenerator generator = deployment.getSessionIdGenerator();
            Sessions sessions = new Sessions(store, deployment.getDeploymentName(), generator != null ? generator : new SecureRandomSessionIdGenerator(), restoreWait);
            deployment.setSessionPersistenceManager(sessions);
            deployment.addSessionListener(sessions);
            deployment.setSessionIdGenerator(sessions);
            deployment.addOuterHandlerChainWrapper(sessions);
        }
        return deployment;
    }

    /**
     * The sessions of a deployment: saved in the store as it stops, restored from it on the first request for each.
     */
    private static final class Sessions implements SessionPersistenceManager, SessionListener, SessionIdGenerator, HandlerWrapper {
        private final DevelopmentSessionStore store;
        private final String deploymentName;
        private final SessionIdGenerator generator;
        private final Duration restoreWait;
        /**
         * The live sessions of the deployment, whose times and maximum inactive intervals Undertow does not hand the
         * persistence manager.
         */
        private final Map<String, Session> live = new ConcurrentHashMap<>();
        /**
         * The sessions being restored, by id, each completed once its request restored it.
         */
        private final Map<String, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();
        /**
         * Whether a session saved for the deployment may be left to restore.
         */
        private volatile boolean restoring;
        private final AtomicReference<@Nullable ClassLoader> classLoader = new AtomicReference<>();

        Sessions(DevelopmentSessionStore store, String deploymentName, SessionIdGenerator generator, Duration restoreWait) {
            this.store = store;
            this.deploymentName = deploymentName;
            this.generator = generator;
            this.restoreWait = restoreWait;
        }

        @Override
        public void persistSessions(String name, Map<String, PersistentSession> sessionData) {
            sessionData.forEach((id, persistent) -> {
                try {
                    persist(name, id, persistent);
                } catch (RuntimeException | LinkageError e) {
                    LOG.debug("A session of {} cannot be saved: {}", name, e.getClass().getName());
                }
            });
        }

        private void persist(String name, String id, PersistentSession persistent) {
            Session session = live.get(id);
            if (session == null) {
                // invalidated meanwhile
                return;
            }
            SavedSession saved;
            try {
                saved = SavedSession.of(id, session.getCreationTime(), session.getLastAccessedTime(), session.getMaxInactiveInterval(),
                    DevelopmentSessionStore.serialize(persistent.getSessionData()));
            } catch (IllegalStateException e) {
                // invalidated meanwhile
                return;
            }
            store.save(name, saved);
            if (live.get(id) != session) {
                // invalidated while it was saved: its listener, which removes it from the live sessions before it
                // removes it from the store, may have run before it was saved
                store.remove(name, id);
            }
        }

        @Override
        public Map<String, PersistentSession> loadSessionAttributes(String name, ClassLoader loader) {
            // the deployment starts: its handler restores the sessions saved for it, under their ids
            classLoader.set(loader);
            restoring = !store.sessions(name).isEmpty();
            return Map.of();
        }

        @Override
        public void clear(String name) {
            // the sessions not restored yet stay saved for the next generation
        }

        @Override
        public HttpHandler wrap(HttpHandler next) {
            return exchange -> {
                if (restoring && !restore(exchange)) {
                    unavailable(exchange);
                    return;
                }
                next.handleRequest(exchange);
            };
        }

        @Override
        public String createSessionId() {
            String restored = RESTORING.get();
            return restored != null ? restored : generator.createSessionId();
        }

        @Override
        public void sessionCreated(Session session, HttpServerExchange exchange) {
            live.put(session.getId(), session);
        }

        @Override
        public void sessionDestroyed(Session session, HttpServerExchange exchange, SessionDestroyedReason reason) {
            live.remove(session.getId(), session);
            if (reason != SessionDestroyedReason.UNDEPLOY) {
                // invalidated or timed out: not to be restored, should it have been saved meanwhile
                store.remove(deploymentName, session.getId());
            }
        }

        @Override
        public void sessionIdChanged(Session session, String oldSessionId) {
            live.remove(oldSessionId);
            live.put(session.getId(), session);
            store.remove(deploymentName, oldSessionId);
        }

        /**
         * Restores the session the request asks for, if it was saved, or waits for the request that restores it.
         *
         * @return Whether the request may proceed: false when the session is still being restored
         */
        private boolean restore(HttpServerExchange exchange) {
            ServletRequestContext request = exchange.getAttachment(ServletRequestContext.ATTACHMENT_KEY);
            ClassLoader loader = classLoader.get();
            if (request == null || loader == null) {
                return true;
            }
            ServletContextImpl servletContext = request.getCurrentServletContext();
            String id = servletContext.getSessionConfig().findSessionId(exchange);
            if (id == null) {
                return true;
            }
            if (!store.contains(deploymentName, id)) {
                // a request that restores it registers it as pending before it removes it from the store
                CompletableFuture<Void> inProgress = pending.get(id);
                return inProgress == null || await(inProgress);
            }
            CompletableFuture<Void> restored = new CompletableFuture<>();
            CompletableFuture<Void> other = pending.putIfAbsent(id, restored);
            if (other != null) {
                return await(other);
            }
            try {
                SavedSession saved = store.remove(deploymentName, id);
                if (saved != null) {
                    restore(exchange, servletContext, id, saved, loader);
                }
            } finally {
                pending.remove(id, restored);
                restored.complete(null);
                // the store first: a restore is pending before it removes its session from the store, until it is done
                if (store.isEmpty(deploymentName) && pending.isEmpty()) {
                    restoring = false;
                }
            }
            return true;
        }

        /**
         * Waits for another request to restore the session this one asks for.
         *
         * @return Whether that request is done with it
         */
        private boolean await(CompletableFuture<Void> inProgress) {
            try {
                inProgress.get(restoreWait.toMillis(), TimeUnit.MILLISECONDS);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                LOG.debug("A session of {} was not restored in time for a request that asks for it", deploymentName);
            }
            return false;
        }

        /**
         * Answers a request with a 503: the session it asks for may still miss attributes.
         */
        private static void unavailable(HttpServerExchange exchange) throws IOException {
            HttpServletResponseImpl response = exchange.getAttachment(ServletRequestContext.ATTACHMENT_KEY).getOriginalResponse();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After", DevelopmentRequestGate.RETRY_AFTER_SECONDS);
            response.setContentType("text/plain;charset=utf-8");
            response.getWriter().write("The session is still being restored after a restart; retry shortly.");
        }

        private void restore(HttpServerExchange exchange, ServletContextImpl servletContext, String id, SavedSession saved, ClassLoader loader) {
            if (saved.isExpiredAt(System.currentTimeMillis()) || live.containsKey(id)) {
                return;
            }
            try {
                HttpSessionImpl session;
                RESTORING.set(id);
                try {
                    session = servletContext.getSession(exchange, true);
                } finally {
                    RESTORING.remove();
                }
                session.setMaxInactiveInterval(saved.maxInactiveInterval());
                Map<String, Object> attributes = DevelopmentSessionStore.deserialize(saved, loader);
                HttpSessionEvent event = new HttpSessionEvent(session);
                attributes.forEach((name, value) -> {
                    if (name.startsWith("io.undertow")) {
                        session.getSession().setAttribute(name, value);
                    } else {
                        session.setAttribute(name, value);
                    }
                });
                attributes.values().forEach(value -> {
                    if (value instanceof HttpSessionActivationListener listener) {
                        listener.sessionDidActivate(event);
                    }
                });
            } catch (RuntimeException | LinkageError e) {
                LOG.debug("A session of {} cannot be restored: {}", deploymentName, e.getClass().getName());
            }
        }
    }
}
