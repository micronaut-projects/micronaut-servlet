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
package io.micronaut.servlet.websocket;

import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.context.ServerHttpRequestContext;
import io.micronaut.websocket.CloseReason;
import io.micronaut.websocket.event.WebSocketSessionClosedEvent;
import io.micronaut.websocket.event.WebSocketSessionOpenEvent;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpointConfig;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link jakarta.websocket.Endpoint} that adapts a connection the server accepted onto a
 * Micronaut {@code @ServerWebSocket} bean, or onto a Jakarta {@code @ServerEndpoint} the
 * annotation processor mapped onto one.
 *
 * <p>One instance exists per connection. All per-connection state arrives through the
 * {@link EndpointConfig} user properties, so the class also works on containers that
 * instantiate endpoints reflectively rather than through the configurator. The dispatch itself
 * is {@link AbstractMicronautEndpoint}'s; this class adds what only a server connection has: the
 * upgrade request the handlers are bound against, the route's path variables, the session
 * registry and the open and close events.</p>
 *
 * @author graemerocher
 * @since 6.2.0
 */
@Internal
public class MicronautServerEndpoint extends AbstractMicronautEndpoint {

    /**
     * The user property under which the {@link WebSocketUpgradeContext} is passed.
     */
    public static final String CONTEXT_PROPERTY = "io.micronaut.servlet.websocket.CONTEXT";

    /**
     * The user property of a Tomcat session giving how long the close frame of a close other than a normal one may
     * take to be sent, see {@code org.apache.tomcat.websocket.Constants}.
     */
    private static final String TOMCAT_ABNORMAL_CLOSE_SEND_TIMEOUT = "org.apache.tomcat.websocket.ABNORMAL_SESSION_CLOSE_SEND_TIMEOUT";

    /**
     * Long enough for the write of a message in progress to end, short enough not to hold the connection for a
     * client that stopped reading.
     */
    private static final Long ABNORMAL_CLOSE_SEND_TIMEOUT_MILLIS = 1000L;

    private static final Logger LOG = LoggerFactory.getLogger(MicronautServerEndpoint.class);

    private @Nullable WebSocketUpgradeContext context;
    /**
     * The configuration the session was opened with, whose user properties carry the context until the close.
     */
    private @Nullable EndpointConfig config;

    /**
     * Public no-argument constructor, required by containers that create endpoint
     * instances reflectively rather than through the configurator. The context is then
     * read from the {@link EndpointConfig} user properties instead.
     */
    public MicronautServerEndpoint() {
    }

    /**
     * Constructor used by {@link MicronautEndpointConfigurator}.
     *
     * @param context The per-upgrade context
     */
    MicronautServerEndpoint(WebSocketUpgradeContext context) {
        this.context = context;
    }

    @Override
    public void onOpen(Session session, EndpointConfig config) {
        WebSocketUpgradeContext ctx = context != null
            ? context
            : (WebSocketUpgradeContext) config.getUserProperties().get(CONTEXT_PROPERTY);
        if (ctx == null) {
            LOG.error("No Micronaut WebSocket context available for session [{}], closing", session.getId());
            closeQuietly(session, CloseReason.INTERNAL_ERROR);
            return;
        }
        this.context = ctx;
        this.config = config;
        if (config instanceof ServerEndpointConfig serverConfig
            && serverConfig.getConfigurator() instanceof MicronautEndpointConfigurator configurator) {
            // the handshake is over and the endpoint holds the context: the container keeps the configuration, and
            // with it the configurator, as long as it keeps the session, even after the close
            configurator.handedOff();
        }
        ServletWebSocketSupport support = ctx.support();
        if (ctx.jakartaEndpoint() != null) {
            // The context is an implementation detail; user code sees the user properties
            // through Session.getUserProperties() and EndpointConfig.getUserProperties().
            config.getUserProperties().remove(CONTEXT_PROPERTY);
            session.getUserProperties().remove(CONTEXT_PROPERTY);
        }

        ConvertibleValues<Object> uriVariables = ConvertibleValues.of(ctx.routeMatch().getVariableValues());
        ServletWebSocketSession micronautSession = new ServletWebSocketSession(
            session,
            ctx.originatingRequest(),
            uriVariables,
            support.sessionRegistry(),
            support.encoder(),
            support.configuration().getMaxPendingSends()
        );
        if (open(session, config, support, ctx.webSocketBean(), ctx.jakartaEndpoint(), ctx.originatingRequest(), micronautSession)) {
            support.applicationContext().publishEvent(new WebSocketSessionOpenEvent(micronautSession));
        }
    }

    /**
     * Handlers run with the upgrade request propagated, so that
     * {@code ServerRequestContext.currentRequest()} resolves inside them.
     */
    @Override
    protected PropagatedContext propagatedContext() {
        WebSocketUpgradeContext ctx = context;
        if (ctx == null) {
            // the session closed and the context was dropped
            return PropagatedContext.getOrEmpty();
        }
        return PropagatedContext.getOrEmpty().plus(new ServerHttpRequestContext(ctx.originatingRequest()));
    }

    @Override
    protected @Nullable Executor routeExecutor() {
        return context == null ? null : context.routeExecutor();
    }

    @Override
    protected void sessionOpened(ServletWebSocketSession session) {
        support().sessionRegistry().register(session);
    }

    @Override
    protected void sessionClosed(ServletWebSocketSession session, boolean opened) {
        support().sessionRegistry().deregister(session);
        if (opened) {
            // A session that never reached the open event must not produce a close event,
            // or listeners see a close with no matching open.
            support().applicationContext().publishEvent(new WebSocketSessionClosedEvent(session));
        }
    }

    /**
     * Removes the upgrade context from the user properties it was passed in, which the container may keep after the
     * close, before the close is handled: the container's session is only valid while this runs, and a close handler
     * may complete later, on another thread.
     */
    @Override
    public void onClose(Session session, jakarta.websocket.CloseReason closeReason) {
        WebSocketUpgradeContext ctx = context;
        if (ctx != null) {
            EndpointConfig endpointConfig = config;
            if (endpointConfig != null) {
                endpointConfig.getUserProperties().remove(CONTEXT_PROPERTY, ctx);
            }
            try {
                session.getUserProperties().remove(CONTEXT_PROPERTY, ctx);
            } catch (IllegalStateException e) {
                // a container that already invalidated the session no longer reaches the context through it; the session
                // may refuse its id as well, so it is not named
                LOG.debug("Cannot remove the WebSocket context from the closed session", e);
            }
        }
        super.onClose(session, closeReason);
    }

    /**
     * Drops the upgrade context once the session closed and its close handler ran: it holds the application's
     * support, the bean and the upgrade request.
     */
    @Override
    protected void released(@Nullable Session session, @Nullable EndpointConfig config) {
        context = null;
        this.config = null;
    }

    /**
     * Applies the payload limits. A Micronaut endpoint's one handler limits text and binary
     * alike; a Jakarta endpoint declares {@code maxMessageSize} per handler. A limit no handler
     * declares is the configured one.
     */
    @Override
    protected void applyLimits(Session session, @Nullable Integer declaredTextMax, @Nullable Integer declaredBinaryMax) {
        ServletWebSocketConfiguration configuration = support().configuration();
        session.setMaxTextMessageBufferSize(declaredTextMax != null ? declaredTextMax : configuration.getMaxTextMessageSize());
        session.setMaxBinaryMessageBufferSize(declaredBinaryMax != null ? declaredBinaryMax : configuration.getMaxBinaryMessageSize());
        session.setMaxIdleTimeout(support().idleTimeout().toMillis());
        // Tomcat sends the close frame of a close other than a normal one, e.g. 1009 for a message over the limit,
        // within 50ms by default, a wait for the write of a message still in progress included: past it the
        // connection is closed without the close frame, and the client sees 1006 instead of the code
        session.getUserProperties().putIfAbsent(TOMCAT_ABNORMAL_CLOSE_SEND_TIMEOUT, ABNORMAL_CLOSE_SEND_TIMEOUT_MILLIS);
    }
}
