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
package io.micronaut.servlet.engine;

import io.micronaut.core.annotation.Internal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.List;

/**
 * Drops the connection of a response whose body failed after it was committed, so that the client sees a
 * truncated response rather than one that looks complete, like the Netty server does: the Servlet API has no
 * way to do so, completing the response writes the end of its body. Each embedded server registers one for its
 * container as a bean; with none, e.g. in a WAR deployment, the response completes as usual.
 *
 * @author Denis Stepanov
 * @since 6.3.0
 */
@Internal
public interface ServletConnectionAborter {

    /**
     * @param request  The request of the container
     * @param response The response of the container
     * @param failure  The failure of the body
     * @return Whether the connection was dropped: {@code false} if the request is not of this container
     */
    boolean abort(HttpServletRequest request, HttpServletResponse response, Throwable failure);

    /**
     * Whether the container already ended the input of the request and drops what is left of its body itself, e.g.
     * Tomcat once the response wrote its whole declared length: the unread body is then left to the container,
     * whose own blocking reads a read listener would make non-blocking.
     *
     * @param request  The request of the container
     * @param response The response of the container
     * @return Whether the container drops the rest of the body: {@code false} by default, or if the request is not
     * of this container
     */
    default boolean dropsUnreadBody(HttpServletRequest request, HttpServletResponse response) {
        return false;
    }

    /**
     * @param aborters The aborters of the embedded servers, none in a WAR deployment
     * @param request  The request of the container
     * @param response The response of the container
     * @return Whether the container of the request drops what is left of its body itself
     */
    static boolean dropsUnreadBody(List<ServletConnectionAborter> aborters, HttpServletRequest request, HttpServletResponse response) {
        for (ServletConnectionAborter aborter : aborters) {
            try {
                if (aborter.dropsUnreadBody(request, response)) {
                    return true;
                }
            } catch (RuntimeException e) {
                // e.g. the request is no longer active: the body is dropped as for any other container
            }
        }
        return false;
    }
}
