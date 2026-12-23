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
package io.micronaut.servlet.engine.dev;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.core.annotation.Internal;
import io.micronaut.dev.DevRuntime;
import jakarta.inject.Inject;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Adds the LiveReload client script to the HTML pages of the servlet container in development mode, as
 * {@code micronaut-dev}'s {@code LiveReloadScriptFilter} does for the responses of Micronaut's own routes: a page a
 * servlet or a filter that is not Micronaut's writes to the response gets the same script tag before its closing body
 * tag and a {@code Cache-Control: no-store}. Its {@code Content-Length} counts the tag, unless the page is flushed
 * after its closing body tag without a length of its own: more may be written then, so the header is left out.
 *
 * <p>The response of every request is wrapped; it holds the body back only once the first bytes are written to a
 * {@code 200} uncompressed {@code text/html} response without a {@code Content-Security-Policy}, a
 * {@code Transfer-Encoding} or a write listener, and sends it as soon as the request completes, the page grows past
 * {@value LiveReloadScript#MAX_BUFFERED} bytes, or is flushed. A page flushed before its closing body tag is written
 * was streamed: it is sent as written, without the script. A page that carries the tag already, because Micronaut's
 * filter added it, is sent as it is. A response that is not HTML is passed through untouched, its writer and stream the
 * container's own.</p>
 *
 * <p>A response whose status or headers change so that it no longer qualifies is sent as written, and so is one
 * committed before the page is sent, whose length cannot change any more. So is the page of an
 * asynchronous request the application dispatches, or the container completes on a timeout or an error, rather than
 * completing it through its context.</p>
 *
 * <p>The filter exists only in development mode, when the development launcher runs the application, and does nothing
 * when it runs no LiveReload server or the manifest turns the injection off.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
@WebFilter(filterName = DevelopmentLiveReloadFilter.NAME, urlPatterns = "/*", asyncSupported = true)
@DevelopmentActive
@Requires(classes = DevRuntime.class)
@Requires(beans = DevRuntime.class)
public final class DevelopmentLiveReloadFilter implements Filter {

    /**
     * The name of the filter.
     */
    static final String NAME = "micronautDevLiveReload";
    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentLiveReloadFilter.class);
    private static final String APPLIED = DevelopmentLiveReloadFilter.class.getName() + ".applied";
    private static final String CONTENT_LENGTH = "Content-Length";

    private final Supplier<byte @Nullable []> tags;

    /**
     * @param runtime The development runtime
     */
    @Inject
    DevelopmentLiveReloadFilter(DevRuntime runtime) {
        this(() -> LiveReloadScript.tag(runtime));
    }

    /**
     * @param tags The tag the pages get, or null when none does, asked for on each request
     */
    DevelopmentLiveReloadFilter(Supplier<byte @Nullable []> tags) {
        this.tags = tags;
    }

    /**
     * Resolves the location of a redirect as {@link HttpServletResponse#sendRedirect(String)} does: a location relative
     * to the request goes from the path of the request, and one that is only a fragment, or empty, from its path and query,
     * while one with a scheme, an authority or an absolute path is kept as it is.
     *
     * @param location The location the redirect was sent to
     * @param requestUri The path of the request
     * @param query The query of the request, if any
     * @return The location to send
     */
    static String resolve(String location, String requestUri, @Nullable String query) {
        if (location.startsWith("/")) {
            return location;
        }
        if (location.isEmpty() || location.startsWith("#")) {
            // the same resource, which the query is part of
            return (query == null ? requestUri : requestUri + '?' + query) + location;
        }
        if (location.startsWith("?")) {
            // the path of the request, which URI#resolve would drop the last segment of
            return requestUri + location;
        }
        try {
            URI uri = URI.create(location);
            return uri.isAbsolute() ? location : URI.create(requestUri).resolve(uri).toString();
        } catch (IllegalArgumentException e) {
            // not a URI the request can be resolved against: sent as it is, as a client resolves it
            return location;
        }
    }

    private static boolean isWebSocketUpgrade(HttpServletRequest request) {
        // an h2c upgrade, which clients such as the JDK's offer on any request, is the connector's and leaves the
        // response as it is
        String upgrade = request.getHeader("Upgrade");
        return upgrade != null && upgrade.toLowerCase(Locale.ROOT).contains("websocket");
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        byte[] tag = tags.get();
        if (tag == null
            || !(req instanceof HttpServletRequest request)
            || !(res instanceof HttpServletResponse response)
            || req.getAttribute(APPLIED) != null
            || "HEAD".equalsIgnoreCase(request.getMethod())
            || isWebSocketUpgrade(request)) {
            chain.doFilter(req, res);
            return;
        }
        request.setAttribute(APPLIED, Boolean.TRUE);
        InjectingResponse injecting = new InjectingResponse(response, tag, request.getRequestURI(), request.getQueryString());
        InjectingRequest wrapped = new InjectingRequest(request, injecting);
        chain.doFilter(wrapped, injecting);
        if (!wrapped.async) {
            injecting.finish();
        }
    }

    /**
     * The request, which hands the asynchronous context it starts a hook that sends the page before it completes.
     */
    private static final class InjectingRequest extends HttpServletRequestWrapper {
        private final InjectingResponse response;
        private volatile boolean async;
        private final AtomicReference<@Nullable AsyncContext> context = new AtomicReference<>();

        InjectingRequest(HttpServletRequest request, InjectingResponse response) {
            super(request);
            this.response = response;
        }

        @Override
        public AsyncContext startAsync() {
            return startAsync(this, response);
        }

        @Override
        public AsyncContext startAsync(ServletRequest servletRequest, ServletResponse servletResponse) {
            AsyncContext started = super.startAsync(servletRequest, servletResponse);
            async = true;
            // a request that times out or fails is completed by the container, not through this context
            started.addListener(new ReleasingListener(response));
            AsyncContext finishing = new FinishingAsyncContext(started, response);
            context.set(finishing);
            return finishing;
        }

        @Override
        public AsyncContext getAsyncContext() {
            AsyncContext finishing = context.get();
            return finishing != null ? finishing : super.getAsyncContext();
        }
    }

    /**
     * Sends the page held back as it was written when the container completes an asynchronous request itself, on a
     * timeout or an error, so that it does not go missing.
     *
     * @param response The response that holds the page back
     */
    private record ReleasingListener(InjectingResponse response) implements AsyncListener {

        @Override
        public void onComplete(AsyncEvent event) {
            // completed through the context, which sent the page
        }

        @Override
        public void onTimeout(AsyncEvent event) {
            response.release();
        }

        @Override
        public void onError(AsyncEvent event) {
            response.release();
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            // a new asynchronous cycle drops the listeners of the previous one
            event.getAsyncContext().addListener(this);
        }
    }

    /**
     * Sends the page held back before the asynchronous request completes.
     *
     * @param delegate The context the container started
     * @param response The response that holds the page back
     */
    private record FinishingAsyncContext(AsyncContext delegate, InjectingResponse response) implements AsyncContext {

        @Override
        public ServletRequest getRequest() {
            return delegate.getRequest();
        }

        @Override
        public ServletResponse getResponse() {
            return delegate.getResponse();
        }

        @Override
        public boolean hasOriginalRequestAndResponse() {
            return delegate.hasOriginalRequestAndResponse();
        }

        @Override
        public void dispatch() {
            // the dispatch target finishes the response, and the container completes it without this context
            response.release();
            delegate.dispatch();
        }

        @Override
        public void dispatch(String path) {
            response.release();
            delegate.dispatch(path);
        }

        @Override
        public void dispatch(ServletContext context, String path) {
            response.release();
            delegate.dispatch(context, path);
        }

        @Override
        public void complete() {
            try {
                response.finish();
            } catch (IOException | RuntimeException e) {
                LOG.debug("Cannot send the page of an asynchronous request", e);
            }
            delegate.complete();
        }

        @Override
        public void start(Runnable run) {
            delegate.start(run);
        }

        @Override
        public void addListener(AsyncListener listener) {
            delegate.addListener(listener);
        }

        @Override
        public void addListener(AsyncListener listener, ServletRequest servletRequest, ServletResponse servletResponse) {
            delegate.addListener(listener, servletRequest, servletResponse);
        }

        @Override
        public <T extends AsyncListener> T createListener(Class<T> clazz) throws ServletException {
            return delegate.createListener(clazz);
        }

        @Override
        public void setTimeout(long timeout) {
            delegate.setTimeout(timeout);
        }

        @Override
        public long getTimeout() {
            return delegate.getTimeout();
        }
    }

    /**
     * Encodes what is written to it into the stream at once, so that no character waits in an encoder's buffer for a
     * flush that a container completing the response would not make; a high surrogate waits for its low one. One
     * encoder serves every write, so that a charset that starts with a byte-order mark, as UTF-16 does, writes it once.
     */
    private static final class EncodingWriter extends Writer {
        private static final int CHUNK = 8192;
        private final ServletOutputStream stream;
        private final Charset charset;
        private final CharsetEncoder encoder;
        private char pendingHighSurrogate;
        private boolean ended;

        EncodingWriter(ServletOutputStream stream, Charset charset) {
            this.stream = stream;
            this.charset = charset;
            // as String.getBytes does, a character the charset cannot encode becomes its replacement
            this.encoder = charset.newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        }

        /**
         * @return The charset the writer encodes with
         */
        Charset charset() {
            return charset;
        }

        @Override
        public void write(char[] cbuf, int off, int len) throws IOException {
            if (len == 0 || ended) {
                return;
            }
            CharBuffer chars;
            if (pendingHighSurrogate != 0) {
                chars = CharBuffer.allocate(len + 1);
                chars.put(pendingHighSurrogate).put(cbuf, off, len).flip();
                pendingHighSurrogate = 0;
            } else {
                chars = CharBuffer.wrap(cbuf, off, len);
            }
            encode(chars, false);
            // the encoder leaves a high surrogate at the end of the input for the low one the next write brings
            if (chars.hasRemaining()) {
                pendingHighSurrogate = chars.get();
            }
        }

        /**
         * Hands the stream the encoder's last bytes, without flushing it: the response completes as the container
         * completes it.
         *
         * @throws IOException If the stream cannot take them
         */
        void end() throws IOException {
            if (ended) {
                return;
            }
            ended = true;
            CharBuffer chars = pendingHighSurrogate != 0 ? CharBuffer.wrap(new char[] {pendingHighSurrogate}) : CharBuffer.allocate(0);
            pendingHighSurrogate = 0;
            encode(chars, true);
        }

        /**
         * Drops what the encoder still waits on, and anything written after: the body it belongs to was dropped.
         */
        void abandon() {
            ended = true;
            pendingHighSurrogate = 0;
        }

        /**
         * Starts a new body: the bytes written so far were dropped, so the encoder goes back to its initial state, which
         * writes the byte-order mark of a charset that has one again, and a character still waiting is dropped.
         */
        void restart() {
            pendingHighSurrogate = 0;
            encoder.reset();
        }

        private void encode(CharBuffer chars, boolean endOfInput) throws IOException {
            int estimate = (int) Math.min(CHUNK, (long) Math.ceil(chars.remaining() * (double) encoder.maxBytesPerChar()) + 8);
            ByteBuffer bytes = ByteBuffer.allocate(estimate);
            CoderResult result = encoder.encode(chars, bytes, endOfInput);
            while (result.isOverflow()) {
                drain(bytes);
                result = encoder.encode(chars, bytes, endOfInput);
            }
            if (result.isError()) {
                result.throwException();
            }
            if (endOfInput) {
                while (encoder.flush(bytes).isOverflow()) {
                    drain(bytes);
                }
            }
            drain(bytes);
        }

        private void drain(ByteBuffer bytes) throws IOException {
            if (bytes.position() > 0) {
                stream.write(bytes.array(), 0, bytes.position());
                bytes.clear();
            }
        }

        @Override
        public void flush() throws IOException {
            stream.flush();
        }

        @Override
        public void close() throws IOException {
            end();
            stream.close();
        }
    }

    /**
     * The response, which holds back an HTML page until it can add the tag, and passes anything else through.
     */
    private static final class InjectingResponse extends HttpServletResponseWrapper {
        private final byte[] tag;
        private final String requestUri;
        private final @Nullable String query;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Mode mode = Mode.UNDECIDED;
        /**
         * The length set while the body is held back or not decided upon, or -1.
         */
        private long contentLength;
        private @Nullable HoldingStream stream;
        private @Nullable PrintWriter writer;
        private @Nullable EncodingWriter encoding;
        private boolean finishing;
        /**
         * Whether the application writes the response without blocking, which a reset does not undo.
         */
        private boolean nonBlocking;

        InjectingResponse(HttpServletResponse response, byte[] tag, String requestUri, @Nullable String query) {
            super(response);
            this.tag = tag;
            this.requestUri = requestUri;
            this.query = query;
            // a length set before the response was wrapped is held back as one set after
            this.contentLength = parseLength(response.getHeader(CONTENT_LENGTH));
        }

        @Override
        public void setCharacterEncoding(String charset) {
            // as the container's writer does, the writer keeps the charset it was handed until the response is reset
            if (encoding == null) {
                super.setCharacterEncoding(charset);
            }
        }

        @Override
        public void setCharacterEncoding(Charset charset) {
            if (encoding == null) {
                super.setCharacterEncoding(charset);
            }
        }

        @Override
        public void setContentType(String type) {
            super.setContentType(type);
            EncodingWriter e = encoding;
            if (e != null) {
                // the type may change, the charset not
                super.setCharacterEncoding(e.charset().name());
            }
        }

        @Override
        public void setLocale(Locale loc) {
            super.setLocale(loc);
            EncodingWriter e = encoding;
            if (e != null) {
                super.setCharacterEncoding(e.charset().name());
            }
        }

        @Override
        public void setContentLength(int len) {
            setContentLengthLong(len);
        }

        @Override
        public void setContentLengthLong(long len) {
            if (mode == Mode.PASSTHROUGH) {
                super.setContentLengthLong(len);
            } else {
                contentLength = len;
            }
        }

        @Override
        public void setHeader(String name, @Nullable String value) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                contentLength = parseLength(value);
                return;
            }
            super.setHeader(name, value);
            headerSet(name);
        }

        @Override
        public void addHeader(String name, String value) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                contentLength = parseLength(value);
                return;
            }
            super.addHeader(name, value);
            headerSet(name);
        }

        @Override
        public void setIntHeader(String name, int value) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                contentLength = value;
                return;
            }
            super.setIntHeader(name, value);
        }

        @Override
        public void addIntHeader(String name, int value) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                contentLength = value;
                return;
            }
            super.addIntHeader(name, value);
        }

        @Override
        public boolean containsHeader(String name) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                return contentLength >= 0;
            }
            return super.containsHeader(name);
        }

        @Override
        public @Nullable String getHeader(String name) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                return contentLength >= 0 ? String.valueOf(contentLength) : null;
            }
            return super.getHeader(name);
        }

        @Override
        public Collection<String> getHeaders(String name) {
            if (CONTENT_LENGTH.equalsIgnoreCase(name) && mode != Mode.PASSTHROUGH) {
                return contentLength >= 0 ? List.of(String.valueOf(contentLength)) : List.of();
            }
            return super.getHeaders(name);
        }

        @Override
        public Collection<String> getHeaderNames() {
            Collection<String> names = super.getHeaderNames();
            if (mode == Mode.PASSTHROUGH) {
                return names;
            }
            Set<String> held = new LinkedHashSet<>();
            for (String name : names) {
                if (!CONTENT_LENGTH.equalsIgnoreCase(name)) {
                    held.add(name);
                }
            }
            if (contentLength >= 0) {
                held.add(CONTENT_LENGTH);
            }
            return held;
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (writer != null) {
                throw new IllegalStateException("getWriter() has already been called for this response");
            }
            if (stream != null) {
                return stream;
            }
            if (mode == Mode.PASSTHROUGH || knownNotHtml()) {
                passthrough();
                return super.getOutputStream();
            }
            stream = new HoldingStream();
            return stream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer != null) {
                return writer;
            }
            if (stream != null) {
                throw new IllegalStateException("getOutputStream() has already been called for this response");
            }
            if (mode == Mode.PASSTHROUGH || knownNotHtml()) {
                passthrough();
                return super.getWriter();
            }
            // as the container's writer would, the content type declares the charset the writer encodes with
            String declared = getCharacterEncoding();
            String charset = declared != null ? declared : StandardCharsets.ISO_8859_1.name();
            super.setCharacterEncoding(charset);
            HoldingStream holding = new HoldingStream();
            EncodingWriter e = new EncodingWriter(holding, Charset.forName(charset));
            stream = holding;
            encoding = e;
            writer = new PrintWriter(e);
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            PrintWriter w = writer;
            if (w != null) {
                w.flush();
            }
            HoldingStream s = stream;
            if (s != null) {
                s.flush();
            } else {
                passthrough();
                super.flushBuffer();
            }
        }

        @Override
        public void reset() {
            // throws if the response is committed, leaving it as it is
            super.reset();
            buffer.reset();
            contentLength = -1;
            // the application may pick the writer or the stream, and the charset, again
            stream = null;
            writer = null;
            encoding = null;
            if (!nonBlocking) {
                mode = Mode.UNDECIDED;
            }
        }

        @Override
        public void resetBuffer() {
            // throws if the response is committed, leaving it as it is
            super.resetBuffer();
            buffer.reset();
            EncodingWriter e = encoding;
            if (e != null) {
                // the writer stays, but what its encoder held belongs to the body dropped: a character waiting for the
                // rest of its pair, and the byte-order mark it wrote, which the next body starts with again
                e.restart();
            }
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            discard();
            super.sendError(sc, msg);
        }

        @Override
        public void sendError(int sc) throws IOException {
            discard();
            super.sendError(sc);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            discard();
            super.sendRedirect(location);
        }

        @Override
        public void sendRedirect(String location, int sc) throws IOException {
            discard();
            super.sendRedirect(location, sc);
        }

        @Override
        public void sendRedirect(String location, boolean clearBuffer) throws IOException {
            if (beforeRedirect(location, HttpServletResponse.SC_FOUND, clearBuffer)) {
                super.sendRedirect(location, clearBuffer);
            }
        }

        @Override
        public void sendRedirect(String location, int sc, boolean clearBuffer) throws IOException {
            if (beforeRedirect(location, sc, clearBuffer)) {
                super.sendRedirect(location, sc, clearBuffer);
            }
        }

        /**
         * Sends what is held back, with the tag if it can go in, once the request completes.
         *
         * @throws IOException If the page cannot be sent
         */
        void finish() throws IOException {
            if (finishing) {
                return;
            }
            finishing = true;
            EncodingWriter e = encoding;
            if (e != null) {
                // the writer's encoder hands its last bytes to the stream without flushing it: a response the
                // application did not flush is left for the container, or an enclosing filter, to complete
                e.end();
            }
            if (mode == Mode.BUFFERING) {
                send(true);
            } else {
                passthrough();
            }
        }

        private void discard() {
            EncodingWriter e = encoding;
            if (e != null) {
                // a character the encoder still waits on goes with the page
                e.abandon();
            }
            buffer.reset();
            contentLength = -1;
            mode = Mode.PASSTHROUGH;
        }

        /**
         * Drops what is held back for a redirect that replaces the body, or sends it for one that keeps it.
         *
         * @return Whether the container sends the redirect: not when it was sent here, with the page it keeps
         */
        private boolean beforeRedirect(String location, int sc, boolean clearBuffer) throws IOException {
            if (clearBuffer) {
                discard();
            } else {
                EncodingWriter e = encoding;
                if (e != null) {
                    // the body kept is complete: the encoder hands over its last bytes before the redirect commits
                    e.end();
                }
                if (mode == Mode.BUFFERING && buffer.size() >= getBufferSize()) {
                    // the container commits its buffer once it is full, with the status it has then, a 200: the page
                    // held back, which nothing of reached the container yet, goes into its buffer whole with room to
                    // spare, so that the redirect sets its status and location before anything is sent
                    try {
                        super.setBufferSize(buffer.size() + 1);
                    } catch (IllegalStateException ex) {
                        if (isCommitted()) {
                            // too late for a redirect, which fails as it would without the page held back
                            throw ex;
                        }
                        // the container would send the page with a 200 before the redirect: the redirect is sent here, its
                        // status and location ahead of the page it keeps, which commits the response as a redirect does
                        LOG.debug("Cannot grow the buffer of the response to hold the page a redirect keeps: the redirect is sent with it", ex);
                        super.setStatus(sc);
                        super.setHeader("Location", resolve(location, requestUri, query));
                        passthrough();
                        super.flushBuffer();
                        return false;
                    }
                }
                passthrough();
            }
            return true;
        }

        private void headerSet(String name) {
            if (mode == Mode.BUFFERING
                && ("Transfer-Encoding".equalsIgnoreCase(name) || ("Content-Encoding".equalsIgnoreCase(name) && !isIdentity()))) {
                // encoded or streamed after all; a policy set late is checked as the page is sent
                release();
            }
        }

        /**
         * Whether every content coding the response declares leaves the page as it is.
         */
        private boolean isIdentity() {
            for (String coding : super.getHeaders("Content-Encoding")) {
                if (!LiveReloadScript.isIdentity(coding)) {
                    return false;
                }
            }
            return true;
        }

        private boolean knownNotHtml() {
            String contentType = getContentType();
            return contentType != null && !LiveReloadScript.isHtml(contentType);
        }

        /**
         * Decides, as the first bytes are written, whether the page is held back.
         */
        private void decide() throws IOException {
            if (eligible()) {
                mode = Mode.BUFFERING;
            } else {
                passthrough();
            }
        }

        /**
         * Whether the response is a complete, uncompressed HTML page the script may go into: asked as the first bytes
         * are written and again before the page is sent, since its headers or status may change meanwhile. The length of a
         * response committed already, as by a filter ahead of this one, was sent and cannot count the tag.
         */
        private boolean eligible() {
            return !isCommitted()
                && getStatus() == HttpServletResponse.SC_OK
                && LiveReloadScript.isHtml(getContentType())
                && isIdentity()
                && !super.containsHeader("Content-Security-Policy")
                && !super.containsHeader("Transfer-Encoding");
        }

        /**
         * Sends what is held back as it was written, from a path that cannot throw.
         */
        void release() {
            try {
                passthrough();
            } catch (IOException | RuntimeException e) {
                LOG.debug("Cannot send the page held back", e);
            }
        }

        /**
         * Sends what is held back as it was written, with the length set meanwhile, and everything after it.
         */
        private void passthrough() throws IOException {
            if (mode == Mode.PASSTHROUGH) {
                return;
            }
            mode = Mode.PASSTHROUGH;
            if (!isCommitted()) {
                applyLength(contentLength);
            }
            if (buffer.size() > 0) {
                buffer.writeTo(super.getOutputStream());
                buffer.reset();
            }
        }

        /**
         * Sets the length held back on the response, or removes one set before it was wrapped that the application
         * removed meanwhile.
         */
        private void applyLength(long length) {
            if (length >= 0) {
                super.setContentLengthLong(length);
            } else if (super.containsHeader(CONTENT_LENGTH)) {
                super.setContentLengthLong(-1);
            }
        }

        /**
         * Sends the page held back with the tag, if it can go in.
         *
         * @param complete Whether the page is complete, so that its length is known
         */
        private void send(boolean complete) throws IOException {
            byte[] injected = eligible() ? LiveReloadScript.inject(buffer.toByteArray(), tag) : null;
            if (injected == null) {
                passthrough();
                return;
            }
            buffer.reset();
            mode = Mode.PASSTHROUGH;
            if (contentLength >= 0) {
                super.setContentLengthLong(contentLength + tag.length);
            } else {
                applyLength(complete ? injected.length : -1);
            }
            super.setHeader("Cache-Control", "no-store");
            super.getOutputStream().write(injected);
        }

        private static long parseLength(@Nullable String value) {
            if (value == null) {
                return -1;
            }
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }

        private enum Mode {
            /**
             * Nothing written yet.
             */
            UNDECIDED,
            /**
             * An HTML page held back.
             */
            BUFFERING,
            /**
             * Written through to the container.
             */
            PASSTHROUGH
        }

        /**
         * The stream of a response that may be an HTML page: holds it back, or writes through.
         */
        private final class HoldingStream extends ServletOutputStream {

            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (mode == Mode.UNDECIDED) {
                    decide();
                }
                if (mode == Mode.BUFFERING) {
                    if (buffer.size() + (long) len <= LiveReloadScript.MAX_BUFFERED) {
                        buffer.write(b, off, len);
                        return;
                    }
                    // too large to hold back: what is held goes first, then the bytes written, without a copy
                    passthrough();
                }
                InjectingResponse.super.getOutputStream().write(b, off, len);
            }

            @Override
            public void flush() throws IOException {
                if (finishing && mode != Mode.PASSTHROUGH) {
                    return;
                }
                if (mode == Mode.BUFFERING) {
                    if (LiveReloadScript.hasBodyEnd(buffer.toByteArray(), buffer.size())) {
                        send(false);
                    } else {
                        // streamed: what is written goes out as it is
                        passthrough();
                    }
                } else if (mode == Mode.UNDECIDED) {
                    passthrough();
                }
                InjectingResponse.super.getOutputStream().flush();
            }

            @Override
            public void close() throws IOException {
                finish();
                InjectingResponse.super.getOutputStream().close();
            }

            @Override
            public boolean isReady() {
                if (mode == Mode.PASSTHROUGH) {
                    try {
                        return InjectingResponse.super.getOutputStream().isReady();
                    } catch (IOException e) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public void setWriteListener(WriteListener writeListener) {
                try {
                    // a response written asynchronously is streamed
                    nonBlocking = true;
                    passthrough();
                    InjectingResponse.super.getOutputStream().setWriteListener(writeListener);
                } catch (IOException e) {
                    writeListener.onError(e);
                }
            }
        }
    }
}
