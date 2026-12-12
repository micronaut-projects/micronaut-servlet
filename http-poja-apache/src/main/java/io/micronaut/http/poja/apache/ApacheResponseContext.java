/*
 * Copyright 2017-2024 original authors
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
package io.micronaut.http.poja.apache;

import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.server.exceptions.HttpServerException;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.impl.io.ChunkedOutputStream;
import org.apache.hc.core5.http.impl.io.ContentLengthOutputStream;
import org.apache.hc.core5.http.impl.io.DefaultHttpResponseWriter;
import org.apache.hc.core5.http.impl.io.IdentityOutputStream;
import org.apache.hc.core5.http.impl.io.SessionOutputBufferImpl;
import org.apache.hc.core5.http.io.SessionOutputBuffer;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.jspecify.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;

final class ApacheResponseContext implements Closeable {
    boolean connectionClose = false;
    /**
     * Whether the request was a {@code HEAD} request, whose response has the headers of a {@code GET} but no body.
     */
    boolean headRequest = false;
    // the request is HTTP/1.0, so a body without a length is delimited by closing the connection, never chunked
    boolean closeDelimited = false;
    @Nullable
    ApacheServletHttpResponse<?> primaryResponse;

    private final SessionOutputBuffer outputBuffer;
    private final OutputStream out;
    @Nullable
    private OutputStream bodyStream;
    /**
     * Whether the body failed after the response was committed: the connection is then dropped without ending
     * the body, so that the client sees a truncated response rather than one that looks complete.
     */
    private boolean aborted;
    /**
     * Whether the response was ended and sent, see {@link #finish()}.
     */
    private boolean sent;

    ApacheResponseContext(ApacheServletConfiguration configuration, OutputStream out) {
        this.out = out;
        outputBuffer = new SessionOutputBufferImpl(configuration.outputBufferSize());
    }

    synchronized boolean isCommitted() {
        return bodyStream != null;
    }

    /**
     * Send the interim {@code 100 Continue} response a client sending {@code Expect: 100-continue} waits for
     * before it sends the body, unless the final response has already been committed.
     *
     * @return Whether the interim response was sent
     * @throws IOException If the response could not be written
     */
    synchronized boolean sendContinue() throws IOException {
        if (isCommitted()) {
            return false;
        }
        try {
            new DefaultHttpResponseWriter().write(new BasicClassicHttpResponse(HttpStatus.CONTINUE.getCode(), "Continue"), outputBuffer, out);
        } catch (HttpException e) {
            throw new HttpServerException("Could not write the 100 Continue response", e);
        }
        outputBuffer.flush(out);
        return true;
    }

    synchronized OutputStream commit(ClassicHttpResponse headers) throws IOException {
        if (isCommitted()) {
            throw new IllegalStateException("Response has already been committed");
        }

        headers.removeHeaders(HttpHeaders.TRANSFER_ENCODING);
        int code = headers.getCode();
        // no body follows the headers of these: a chunked terminator would be read as the start of the next response
        boolean bodiless = headRequest || code < 200 || code == 204 || code == 304;
        if (code < 200 || code == 204) {
            // not even a length of zero is allowed for these (RFC 9110 8.6), unlike for HEAD and 304
            headers.removeHeaders(HttpHeaders.CONTENT_LENGTH);
        }
        Header contentLengthStr = headers.getFirstHeader(HttpHeaders.CONTENT_LENGTH);
        long contentLength = contentLengthStr == null ? -1 : Long.parseLong(contentLengthStr.getValue());
        if (contentLength < 0 && !bodiless) {
            delimitBody(headers);
        }

        if (hasCloseToken(headers.getHeaders(HttpHeaders.CONNECTION))) {
            connectionClose = true;
        } else if (connectionClose && code >= 200) {
            // the server closes the connection after this response, e.g. after refusing a body that is too large: the
            // client is told so (RFC 9112 9.6), and stops sending rather than waiting for the rest of the exchange
            headers.addHeader(HttpHeaders.CONNECTION, "close");
        }

        DefaultHttpResponseWriter responseWriter = new DefaultHttpResponseWriter();
        try {
            responseWriter.write(headers, outputBuffer, out);
        } catch (HttpException e) {
            throw new HttpServerException("Could not write response headers", e);
        }

        OutputStream s = bodyStream(bodiless, contentLength);
        bodyStream = s;
        return s;
    }

    /**
     * Whether {@code Connection} headers carry the {@code close} option, in any of them and among other options.
     *
     * @param connection The values of the headers
     * @return Whether the connection is to be closed
     */
    static boolean hasCloseToken(Header[] connection) {
        for (Header header : connection) {
            String value = header.getValue();
            if (value == null) {
                continue;
            }
            for (String token : value.split(",")) {
                if (token.trim().equalsIgnoreCase("close")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Delimits a body of no declared length: chunked, or by the close of the connection.
     *
     * @param headers The headers of the response
     */
    private void delimitBody(ClassicHttpResponse headers) {
        headers.removeHeaders(HttpHeaders.CONTENT_LENGTH);
        if (closeDelimited) {
            // RFC 9112 section 6.1: no Transfer-Encoding in a response to an HTTP/1.0 request
            connectionClose = true;
        } else {
            headers.addHeader(HttpHeaders.TRANSFER_ENCODING, "chunked");
        }
    }

    private OutputStream bodyStream(boolean bodiless, long contentLength) {
        if (bodiless) {
            // what the route writes is dropped, the headers stay those of the body it would have had
            return OutputStream.nullOutputStream();
        } else if (contentLength >= 0) {
            return new ContentLengthOutputStream(outputBuffer, out, contentLength);
        } else if (closeDelimited) {
            return new IdentityOutputStream(outputBuffer, out);
        } else {
            return new ChunkedOutputStream(outputBuffer, out, 0);
        }
    }

    /**
     * Complete the response body and send what is buffered of it, leaving the connection open, e.g. before the rest
     * of an unread request body is read: the client may wait for the response before it sends that rest. Only the
     * first call has an effect.
     *
     * @throws IOException If the response could not be written
     */
    void finish() throws IOException {
        if (sent) {
            return;
        }
        sent = true;
        if (bodyStream != null) {
            if (aborted) {
                // the chunks written so far, but not the last chunk that would end the body
                bodyStream.flush();
            } else {
                bodyStream.close();
            }
        }
        outputBuffer.flush(out);
        out.flush();
    }

    /**
     * Give up on the response: the connection is closed without completing it, so that a client sees a response
     * that failed part way as truncated rather than as complete.
     */
    void abort() {
        aborted = true;
        connectionClose = true;
    }

    private void flushQuietly() {
        // what was written so far is sent, without the end of the body
        try {
            if (bodyStream != null) {
                bodyStream.flush();
            }
            outputBuffer.flush(out);
        } catch (IOException e) {
            // the connection is gone already
        }
    }

    @Override
    public void close() throws IOException {
        if (aborted) {
            flushQuietly();
        } else {
            finish();
        }
        if (connectionClose) {
            try {
                out.close();
            } catch (IOException e) {
                // the connection is gone already
            }
        }
    }
}
