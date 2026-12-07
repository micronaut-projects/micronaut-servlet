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
package io.micronaut.servlet.http;

import io.micronaut.core.annotation.Internal;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.http.HttpRequest;
import io.micronaut.web.router.RouteAttributes;
import io.micronaut.web.router.RouteInfo;

import java.io.InputStream;

/**
 * Whether the route of a request takes its body as a stream.
 *
 * <p>The servlet runtimes read a small body with a declared length whole, with a blocking read, the first time it is
 * used, which is cheaper than streaming it. A body argument that is a stream, an {@code InputStream} or a
 * {@code Publisher}, only claims the body when it is bound, as on the Netty server: read whole at that point, a route
 * that then fails before it reads the stream, e.g. because another argument does not bind, would wait for the body
 * before it answers, and a client that only sends the rest of the body once it has the response would wait for the
 * response in turn. Such a body is streamed as it arrives instead.</p>
 *
 * @since 6.3.0
 */
@Internal
public final class StreamingBodyRoutes {

    private StreamingBodyRoutes() {
    }

    /**
     * @param request The request, once it was matched to a route
     * @return Whether the body argument of the route of the request is a stream
     */
    public static boolean readsBodyAsStream(HttpRequest<?> request) {
        return RouteAttributes.getRouteInfo(request)
            .flatMap(RouteInfo::getRequestBodyType)
            .map(type -> InputStream.class == type.getType() || Publishers.isConvertibleToPublisher(type.getType()))
            .orElse(false);
    }
}
