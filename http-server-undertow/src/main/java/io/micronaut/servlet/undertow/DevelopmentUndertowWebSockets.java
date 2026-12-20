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
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.undertow.Undertow;
import io.undertow.servlet.api.DeploymentInfo;
import io.undertow.websockets.jsr.WebSocketDeploymentInfo;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.xnio.XnioWorker;

import java.util.function.Supplier;

/**
 * Gives the JSR-356 container of a generation's deployment, which the WebSocket support of the servlet module
 * configures, the worker of the Undertow server kept across restarts and a buffer pool of it. Without them, Undertow
 * uses its static default container, whose worker threads start with the context class loader of the generation that
 * first needs it, and keep it, and that generation, from then on. A generation that runs a server of its own gives
 * its container the worker of that server instead. A worker or buffer pool chosen otherwise is kept.
 *
 * <p>Asynchronous sends of a generation get no timeout unless {@code micronaut.servlet.websocket.async-send-timeout}
 * sets one: for a send it cannot write at once, Undertow schedules a task on the kept worker that would time it out,
 * which it does not cancel once the frame is written and which keeps the connection, its session and the generation's
 * WebSocket container, and with it the generation, until it is due, by default 30 seconds after the session closed.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@Singleton
@Requires(classes = WebSocketDeploymentInfo.class)
@DevelopmentActive
// after the WebSocket support of the servlet module, which adds the WebSocket deployment
@Order(Ordered.LOWEST_PRECEDENCE)
final class DevelopmentUndertowWebSockets implements BeanCreatedEventListener<DeploymentInfo> {

    /**
     * Undertow's own default for the timeout of an asynchronous send, which is replaced; a timeout chosen otherwise is kept.
     */
    private static final long UNDERTOW_DEFAULT_SEND_TIMEOUT = new WebSocketDeploymentInfo().getDefaultAsyncSendTimeout();
    /**
     * The class of the supplier a new {@link WebSocketDeploymentInfo} has, which supplies the worker of Undertow's static
     * default container: it is replaced, while a supplier set otherwise is kept.
     */
    private static final Class<?> UNDERTOW_DEFAULT_WORKER = new WebSocketDeploymentInfo().getWorker().getClass();

    private final RetainedUndertowServer retained;
    /**
     * The server of the generation, when it runs one of its own rather than the kept one.
     */
    private volatile @Nullable Undertow own;

    /**
     * @param retained The server kept across restarts
     */
    DevelopmentUndertowWebSockets(RetainedUndertowServer retained) {
        this.retained = retained;
    }

    @Override
    public DeploymentInfo onCreated(BeanCreatedEvent<DeploymentInfo> event) {
        DeploymentInfo deploymentInfo = event.getBean();
        if (deploymentInfo.getServletContextAttributes().get(WebSocketDeploymentInfo.ATTRIBUTE_NAME) instanceof WebSocketDeploymentInfo webSockets) {
            Supplier<XnioWorker> worker = webSockets.getWorker();
            if (worker == null || worker.getClass() == UNDERTOW_DEFAULT_WORKER) {
                // looked up as a container needs it: the kept server starts after the first generation deploys
                webSockets.setWorker(this::worker);
            }
            if (webSockets.getBuffers() == null) {
                webSockets.setBuffers(retained.webSocketBuffers());
            }
            if (webSockets.getDefaultAsyncSendTimeout() == UNDERTOW_DEFAULT_SEND_TIMEOUT) {
                // no timeout, so that no task is scheduled; the configured one, if any, is applied as the container is ready
                webSockets.setDefaultAsyncSendTimeout(0);
            }
        }
        return deploymentInfo;
    }

    /**
     * The generation runs a server of its own: its containers use the worker of that server.
     *
     * @param server The server of the generation
     */
    void own(Undertow server) {
        this.own = server;
    }

    /**
     * @return The worker of the generation's own server, if it runs one, else of the kept server, once started
     */
    private @Nullable XnioWorker worker() {
        Undertow server = own;
        return server != null ? server.getWorker() : retained.worker();
    }
}
