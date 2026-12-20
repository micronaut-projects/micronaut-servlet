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
import io.micronaut.http.HttpStatus;
import io.micronaut.http.exceptions.ContentLengthExceededException;
import io.micronaut.http.exceptions.HttpStatusException;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.Locale;

/**
 * Reads the parts of a multipart request from the container, which enforces the limits of its
 * {@code MultipartConfigElement}: the Servlet specification has {@link HttpServletRequest#getParts()}
 * and {@link HttpServletRequest#getPart(String)} throw an {@link IllegalStateException} when the
 * request or one of its parts is larger than they allow, which is answered with
 * {@code 413 Request Entity Too Large} like a body over the size limit of the server, and not with
 * {@code 500}.
 *
 * @author Denis Stepanov
 * @since 6.3.0
 */
@Internal
public final class ServletParts {

    /**
     * The most bytes after the closing boundary that are read along with the parts.
     */
    private static final int MAX_EPILOGUE = 8192;

    /**
     * The request attribute set once the container refused the parts for their size, see {@link #closesConnection}.
     */
    private static final String CLOSES_CONNECTION = ServletParts.class.getName() + ".closesConnection";

    private ServletParts() {
    }

    /**
     * @param request  The request
     * @param response The response
     * @return Its parts
     * @throws IOException      If the parts cannot be read
     * @throws ServletException If the request is not a multipart request
     */
    public static Collection<Part> parts(HttpServletRequest request, HttpServletResponse response) throws IOException, ServletException {
        try {
            return parts(request);
        } catch (ContentLengthExceededException e) {
            closeAfterResponse(request, response);
            throw e;
        }
    }

    /**
     * @param request  The request
     * @param response The response
     * @param name     The name of the part
     * @return The part, or {@code null} if the request has none of that name
     * @throws IOException      If the parts cannot be read
     * @throws ServletException If the request is not a multipart request
     */
    public static @Nullable Part part(HttpServletRequest request, @Nullable HttpServletResponse response, String name) throws IOException, ServletException {
        try {
            return part(request, name);
        } catch (ContentLengthExceededException e) {
            closeAfterResponse(request, response);
            throw e;
        }
    }

    /**
     * @param request The request
     * @return Whether the container refused the parts of the request for their size: the connection is then closed
     * by the container once the response went out, and what is left of the body is not drained
     */
    public static boolean closesConnection(HttpServletRequest request) {
        return request.getAttribute(CLOSES_CONNECTION) != null;
    }

    /**
     * A container that refused the parts stopped reading the body somewhere in the middle, and what it does with
     * the rest differs: Jetty fails the content of the request and drops the connection once the response
     * completes, which, without {@code Connection: close}, a client may already reuse for its next request. The
     * response, which is not committed yet, says the connection closes, so the container closes it after the
     * response, and the client does not reuse it.
     */
    private static void closeAfterResponse(HttpServletRequest request, @Nullable HttpServletResponse response) {
        request.setAttribute(CLOSES_CONNECTION, Boolean.TRUE);
        if (response != null && !response.isCommitted() && !"HTTP/2.0".equals(request.getProtocol())) {
            response.setHeader("Connection", "close");
        }
    }

    private static Collection<Part> parts(HttpServletRequest request) throws IOException, ServletException {
        requireBoundary(request);
        try {
            Collection<Part> parts = request.getParts();
            dropEpilogue(request);
            return parts;
        } catch (IllegalStateException e) {
            throw tooLarge(e);
        } catch (IOException e) {
            throw tooLargeOr(e);
        } catch (ServletException e) {
            throw tooLargeOr(e);
        }
    }

    private static @Nullable Part part(HttpServletRequest request, String name) throws IOException, ServletException {
        requireBoundary(request);
        try {
            Part part = request.getPart(name);
            dropEpilogue(request);
            return part;
        } catch (IllegalStateException e) {
            throw tooLarge(e);
        } catch (IOException e) {
            throw tooLargeOr(e);
        } catch (ServletException e) {
            throw tooLargeOr(e);
        }
    }

    /**
     * The container stops parsing at the closing boundary: what follows it, e.g. the last chunk of a chunked body
     * that may still be on its way, is read here, on the thread that parsed the parts, rather than once the
     * response is written. Tomcat closes the body of the request with a response of a declared length that is
     * written, and what is left of it can then no longer be read: the container only drops what it has already
     * received when the response completes, and takes the rest for the start of the next request.
     */
    private static void dropEpilogue(HttpServletRequest request) {
        try {
            InputStream in = request.getInputStream();
            byte[] buffer = new byte[256];
            long dropped = 0;
            int n;
            // past the limit, what is left is dropped once the response is written
            while (dropped < MAX_EPILOGUE && (n = in.read(buffer)) > 0) {
                dropped += n;
            }
        } catch (IOException | RuntimeException e) {
            // e.g. a container that does not expose the stream once it parsed the parts: it drops the rest itself
        }
    }

    /**
     * A multipart request without a boundary cannot be parsed: it is a bad request, which the containers answer
     * each in their own way, with 500, 413 or no parts at all.
     */
    private static void requireBoundary(HttpServletRequest request) {
        String contentType = request.getContentType();
        if (contentType != null
            && contentType.regionMatches(true, 0, "multipart/", 0, "multipart/".length())
            && !contentType.toLowerCase(Locale.ROOT).contains("boundary=")) {
            throw new HttpStatusException(HttpStatus.BAD_REQUEST, "The multipart request has no boundary");
        }
    }

    private static ContentLengthExceededException tooLarge(Throwable e) {
        return new ContentLengthExceededException("The multipart request exceeds the size the server allows: " + e.getMessage(), e);
    }

    /**
     * Jetty reports a part over its limit as a bad multipart message, with the
     * {@link IllegalStateException} of the limit as its cause.
     */
    private static <E extends Exception> E tooLargeOr(E e) {
        for (Throwable cause = e.getCause(); cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof IllegalStateException) {
                throw tooLarge(cause);
            }
        }
        return e;
    }
}
