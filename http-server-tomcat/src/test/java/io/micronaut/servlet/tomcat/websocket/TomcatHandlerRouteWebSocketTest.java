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
package io.micronaut.servlet.tomcat.websocket;

import io.micronaut.servlet.websocket.routes.AbstractHandlerRouteWebSocketTest;

/**
 * The WebSocket routes of the route builder on Tomcat.
 */
class TomcatHandlerRouteWebSocketTest extends AbstractHandlerRouteWebSocketTest {

    @Override
    protected int droppedConnectionCloseCode() {
        // Tomcat reports the failed read of a dropped connection as an unexpected condition
        return 1011;
    }
}
