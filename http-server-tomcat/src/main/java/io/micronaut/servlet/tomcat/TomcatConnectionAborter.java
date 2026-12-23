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

import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.TypeHint;
import io.micronaut.servlet.engine.ServletConnectionAborter;
import jakarta.inject.Singleton;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Response;
import org.apache.catalina.connector.ResponseFacade;
import org.apache.coyote.ActionCode;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;

/**
 * Drops the connection of a Tomcat response whose body failed, by closing it at once through its connector
 * response, which the facade the application sees keeps to itself.
 *
 * @author Denis Stepanov
 * @since 6.3.0
 */
@Internal
@Singleton
// the field of the facade is read reflectively, which a native image has to know of
@TypeHint(value = ResponseFacade.class, accessType = TypeHint.AccessType.ALL_DECLARED_FIELDS)
final class TomcatConnectionAborter implements ServletConnectionAborter {

    private static final @Nullable Field RESPONSE = responseField();

    @Override
    public boolean abort(HttpServletRequest request, HttpServletResponse response, Throwable failure) {
        Response connectorResponse = connectorResponse(response);
        if (connectorResponse == null) {
            return false;
        }
        org.apache.coyote.Response coyoteResponse = connectorResponse.getCoyoteResponse();
        if (coyoteResponse == null) {
            return false;
        }
        coyoteResponse.action(ActionCode.CLOSE_NOW, failure);
        return true;
    }

    /**
     * Tomcat closes the response once it wrote its whole declared length, and the input of the request with it:
     * it then drops the rest of the body itself, up to its {@code maxSwallowSize}. Not for a status after which
     * Tomcat closes the connection, e.g. a 500: it then closes it as soon as the response is written, without
     * reading the rest of the body, and a client still sending it sees the connection reset instead of the
     * response. That body is drained as for any other container, so that the connection closes only once read.
     */
    @Override
    public boolean dropsUnreadBody(HttpServletRequest request, HttpServletResponse response) {
        Response connectorResponse = connectorResponse(response);
        return connectorResponse != null && connectorResponse.isClosed() && !statusDropsConnection(connectorResponse.getStatus());
    }

    /**
     * @param status The status of the response
     * @return Whether Tomcat closes the connection after a response of this status without reading the rest of the
     * body of the request: the statuses of {@code Http11Processor.statusDropsConnection}
     */
    static boolean statusDropsConnection(int status) {
        return switch (status) {
            case HttpServletResponse.SC_BAD_REQUEST,
                 HttpServletResponse.SC_REQUEST_TIMEOUT,
                 HttpServletResponse.SC_LENGTH_REQUIRED,
                 HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                 HttpServletResponse.SC_REQUEST_URI_TOO_LONG,
                 HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                 HttpServletResponse.SC_NOT_IMPLEMENTED,
                 HttpServletResponse.SC_SERVICE_UNAVAILABLE -> true;
            default -> false;
        };
    }

    /**
     * @param response The response, which a servlet filter may have wrapped
     * @return The response of the connector, or {@code null} if it is not one of Tomcat
     */
    static @Nullable Response connectorResponse(HttpServletResponse response) {
        Field field = RESPONSE;
        ServletResponse unwrapped = response;
        while (unwrapped instanceof ServletResponseWrapper wrapper) {
            unwrapped = wrapper.getResponse();
        }
        if (unwrapped instanceof Response connectorResponse) {
            return connectorResponse;
        }
        if (field == null || !(unwrapped instanceof ResponseFacade facade)) {
            return null;
        }
        try {
            return (Response) field.get(facade);
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static @Nullable Field responseField() {
        try {
            Field field = ResponseFacade.class.getDeclaredField("response");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
