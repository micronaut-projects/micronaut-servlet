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

import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.ConversionService;
import io.micronaut.core.convert.value.ConvertibleMultiValues;
import io.micronaut.core.io.buffer.ByteBufferFactory;
import io.micronaut.core.util.SupplierUtil;
import io.micronaut.http.uri.QueryStringDecoder;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.MediaType;
import io.micronaut.http.MutableHttpHeaders;
import io.micronaut.http.MutableHttpParameters;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.body.ByteBody;
import io.micronaut.http.body.ByteBodyFactory;
import io.micronaut.http.body.stream.InputStreamByteBody;
import io.micronaut.servlet.http.StreamingBodyRoutes;
import io.micronaut.http.body.MessageBodyHandlerRegistry;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.http.cookie.Cookies;
import io.micronaut.http.poja.PojaConnection;
import io.micronaut.http.poja.PojaHttpRequest;
import io.micronaut.http.server.exceptions.InternalServerException;
import io.micronaut.http.body.stream.BodySizeLimits;
import io.micronaut.http.exceptions.ContentLengthExceededException;
import reactor.core.publisher.Flux;
import io.micronaut.http.poja.apache.exception.ApacheServletBadRequestException;
import io.micronaut.http.poja.exception.NoPojaRequestException;
import io.micronaut.http.poja.util.MultiValueHeaders;
import io.micronaut.http.poja.util.MultiValuesQueryParameters;
import io.micronaut.http.simple.cookies.SimpleCookies;
import io.micronaut.servlet.http.ServletHttpResponse;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.impl.io.ChunkedInputStream;
import org.apache.hc.core5.http.impl.io.ContentLengthInputStream;
import org.apache.hc.core5.http.impl.io.DefaultHttpRequestParser;
import org.apache.hc.core5.http.io.SessionInputBuffer;
import org.apache.hc.core5.http.io.entity.EmptyInputStream;
import org.apache.hc.core5.net.URIBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import java.util.function.Supplier;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * An implementation of the POJA Http Request based on Apache.
 *
 * @param <B> Body type
 * @author Andriy Dmytruk
 * @since 4.10.0
 */
@Internal
public final class ApacheServletHttpRequest<B> extends PojaHttpRequest<B, ClassicHttpRequest, ClassicHttpResponse> {

    private static final String TRANSFER_ENCODING_CHUNKED = "chunked";
    private static final String CONNECTION_CLOSE = "close";

    private final ClassicHttpRequest request;
    private final ApacheResponseContext responseContext;

    private final HttpMethod method;
    private URI uri;
    private final MultiValueHeaders headers;
    private final MultiValuesQueryParameters queryParameters;
    /**
     * The parameters, resolved when first asked for: those of a form are read from the body.
     */
    private @Nullable MultiValuesQueryParameters parameters;
    private Supplier<MultiValuesQueryParameters> parametersSource;
    /**
     * The cookies of the {@code Cookie} headers they were parsed from, parsed again once the headers change, e.g.
     * when a filter adds a cookie to a request wrapper.
     */
    private SimpleCookies cookies;
    private List<String> cookieHeaders;
    /**
     * The cookies added with {@link #cookie(Cookie)}, which stay whatever the headers.
     */
    private final Map<String, Cookie> addedCookies = new LinkedHashMap<>();

    /**
     * The body, created when first asked for: a small body is then read whole, like on the servlet engine.
     */
    private final Supplier<ByteBody> byteBody;
    /**
     * The body as the framing delimits it, which has to be consumed before the next request on the connection.
     */
    private final FramedBodyStream framedBody;
    private final ByteBodyFactory byteBodyFactory;
    private @Nullable ContentLengthExceededException bodyTooLarge;

    private ApacheServletHttpResponse<?> primaryResponse;

    /**
     * Create an Apache-based request.
     *
     * @param inputStream The input stream
     * @param responseContext The response context
     * @param sessionInputBuffer Input buffer for parsing
     * @param conversionService The conversion service
     * @param messageBodyHandlerRegistry The message body handler registry
     * @param ioExecutor The executor service
     * @param byteBufferFactory The byte buffer factory
     */
    public ApacheServletHttpRequest(
        InputStream inputStream,
        ApacheResponseContext responseContext,
        SessionInputBuffer sessionInputBuffer,
        ConversionService conversionService,
        MessageBodyHandlerRegistry messageBodyHandlerRegistry,
        ExecutorService ioExecutor,
        ByteBufferFactory<?, ?> byteBufferFactory
    ) {
        this(inputStream, responseContext, sessionInputBuffer, conversionService, messageBodyHandlerRegistry, ioExecutor,
            byteBufferFactory, PojaConnection.UNKNOWN, BodySizeLimits.UNLIMITED);
    }

    /**
     * Create an Apache-based request, on a connection whose addresses are known, applying the server's body size limits.
     *
     * @param inputStream The input stream
     * @param responseContext The response context
     * @param sessionInputBuffer Input buffer for parsing
     * @param conversionService The conversion service
     * @param messageBodyHandlerRegistry The message body handler registry
     * @param ioExecutor The executor service
     * @param byteBufferFactory The byte buffer factory
     * @param connection The addresses of the connection
     * @param bodySizeLimits The limits from {@code micronaut.server.max-request-size} and
     *                       {@code micronaut.server.max-request-buffer-size}
     * @since 6.2.0
     */
    @SuppressWarnings("java:S107")
    public ApacheServletHttpRequest(
        InputStream inputStream,
        ApacheResponseContext responseContext,
        SessionInputBuffer sessionInputBuffer,
        ConversionService conversionService,
        MessageBodyHandlerRegistry messageBodyHandlerRegistry,
        ExecutorService ioExecutor,
        ByteBufferFactory<?, ?> byteBufferFactory,
        PojaConnection connection,
        BodySizeLimits bodySizeLimits
    ) {
        super(conversionService, messageBodyHandlerRegistry, connection);
        this.responseContext = responseContext;
        DefaultHttpRequestParser parser = new DefaultHttpRequestParser();

        try {
            request = parser.parse(sessionInputBuffer, inputStream);
        } catch (HttpException | IOException e) {
            throw new ApacheServletBadRequestException("HTTP request could not be parsed", e);
        }
        if (request == null) {
            throw new NoPojaRequestException();
        }

        method = HttpMethod.parse(request.getMethod());
        responseContext.headRequest = method == HttpMethod.HEAD;
        try {
            uri = request.getUri();
        } catch (URISyntaxException e) {
            throw new ApacheServletBadRequestException("Could not get request URI", e);
        }
        headers = createHeaders(request.getHeaders(), conversionService);
        queryParameters = parseQueryParameters(uri, conversionService);
        cookieHeaders = new ArrayList<>(headers.getAll(HttpHeaders.COOKIE));
        cookies = parseCookies(cookieHeaders, conversionService);
        parametersSource = this::resolveParameters;

        Header connectionHeader = request.getFirstHeader(HttpHeaders.CONNECTION);
        if (connectionHeader != null && connectionHeader.getValue().equalsIgnoreCase(CONNECTION_CLOSE)) {
            responseContext.connectionClose = true;
        }

        // the framing delimits the body whatever the method (RFC 9112 6): a body of a GET is consumed as well, so
        // that it cannot be read as another request
        long contentLength = framedContentLength(request);
        OptionalLong optionalContentLength = contentLength >= 0 ? OptionalLong.of(contentLength) : OptionalLong.empty();
        long maxBodySize = bodySizeLimits.maxBodySize();
        FramedBodyStream bodyStream = new FramedBodyStream(createBodyStream(inputStream, contentLength, sessionInputBuffer), maxBodySize);
        this.framedBody = bodyStream;
        byteBodyFactory = ByteBodyFactory.createDefault(byteBufferFactory);
        // a chunked transfer coding wins over a Content-Length, which the body must not be checked against either
        MultiValueHeaders bodyHeaders = contentLength < 0 && headers.contains(HttpHeaders.CONTENT_LENGTH)
            ? createHeaders(Arrays.stream(request.getHeaders())
                .filter(header -> !HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(header.getName()))
                .toArray(Header[]::new), conversionService)
            : headers;
        if (contentLength > maxBodySize) {
            // refused without reading a byte: every read of the body fails, so a route that binds it answers 413
            // as on the Netty server, and the unread bytes close the connection
            ContentLengthExceededException tooLarge = new ContentLengthExceededException(maxBodySize, contentLength);
            bodyTooLarge = tooLarge;
            responseContext.connectionClose = true;
            byteBody = SupplierUtil.memoized(() -> byteBodyFactory.adapt(Flux.error(tooLarge), optionalContentLength));
        } else if (!method.permitsRequestBody()) {
            // the body has no meaning for the method: the route sees none, and it is consumed after the response
            byteBody = SupplierUtil.memoized(byteBodyFactory::createEmpty);
        } else {
            // the framed stream keeps a chunked body within the limit too
            InputStream limitedBody = bodyStream;
            long length = contentLength;
            byteBody = SupplierUtil.memoized(() -> {
                if (length == 0) {
                    // no body by the framing rules: an empty body, as on the servlet engine, which a required body
                    // argument refuses
                    return byteBodyFactory.createEmpty();
                }
                if (length > 0 && length <= bodySizeLimits.maxBufferSize() && !StreamingBodyRoutes.readsBodyAsStream(this)) {
                    // a body that fits the buffer is read whole on the request thread, like on the servlet engine,
                    // unless the route takes it as a stream, which only claims it until the route reads it
                    try {
                        return byteBodyFactory.copyOf(limitedBody);
                    } catch (IOException e) {
                        throw new InternalServerException("Error reading request body: " + e.getMessage(), e);
                    }
                }
                // read through the size limits, like on the servlet engine: what is buffered to decode the body in
                // memory is bounded by micronaut.server.max-request-buffer-size
                return byteBodyFactory.adapt(
                    InputStreamByteBody.create(limitedBody, optionalContentLength, ioExecutor, byteBodyFactory).toReadBufferPublisher(),
                    bodySizeLimits, bodyHeaders, null);
            });
        }
        primaryResponse = new ApacheServletHttpResponse<>(responseContext, conversionService);
    }

    /**
     * The length of the body as its framing gives it (RFC 9112 6.3): a chunked transfer coding wins over a
     * Content-Length, which then cannot be trusted for the connection either, a Content-Length that is not a single
     * non-negative number is refused, and a request with neither has no body.
     *
     * @param request The request
     * @return The length, or -1 for a chunked body
     */
    private long framedContentLength(ClassicHttpRequest request) {
        Header[] contentLengths = request.getHeaders(HttpHeaders.CONTENT_LENGTH);
        long contentLength = 0;
        for (Header header : contentLengths) {
            String text = header.getValue().trim();
            // digits only (RFC 9110 8.6): no sign, which Long.parseLong would accept
            if (text.isEmpty() || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw new ApacheServletBadRequestException("Invalid Content-Length header: " + header.getValue(), null);
            }
            long value;
            try {
                value = Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw new ApacheServletBadRequestException("Invalid Content-Length header: " + header.getValue(), e);
            }
            if (contentLength != value && header != contentLengths[0]) {
                throw new ApacheServletBadRequestException("Invalid Content-Length header: " + header.getValue(), null);
            }
            contentLength = value;
        }
        Header[] transferEncodings = request.getHeaders(HttpHeaders.TRANSFER_ENCODING);
        if (transferEncodings.length > 0) {
            String last = transferEncodings[transferEncodings.length - 1].getValue();
            int comma = last.lastIndexOf(',');
            if (!TRANSFER_ENCODING_CHUNKED.equalsIgnoreCase(last.substring(comma + 1).trim())) {
                throw new ApacheServletBadRequestException("The final transfer coding of the request is not chunked: " + last, null);
            }
            if (contentLengths.length > 0) {
                // a request with both may be an attempt to smuggle another one: the connection is not reused
                responseContext.connectionClose = true;
            }
            return -1;
        }
        return contentLength;
    }

    /**
     * Create body stream.
     * Based on org.apache.hc.core5.http.impl.io.BHttpConnectionBase#createContentOutputStream.
     *
     * @param inputStream The input stream
     * @param contentLength The content length
     * @param sessionInputBuffer The input buffer
     * @return The body stream
     */
    private InputStream createBodyStream(InputStream inputStream, long contentLength, SessionInputBuffer sessionInputBuffer) {
        InputStream bodyStream;
        if (contentLength > 0) {
            bodyStream = new ContentLengthInputStream(sessionInputBuffer, inputStream, contentLength);
        } else if (contentLength == 0) {
            bodyStream = EmptyInputStream.INSTANCE;
        } else {
            bodyStream = new ChunkedInputStream(sessionInputBuffer, inputStream);
        }
        return bodyStream;
    }

    @Override
    public ServletHttpResponse<ClassicHttpResponse, ?> getResponse() {
        return primaryResponse;
    }

    @Override
    public ServletHttpResponse<ClassicHttpResponse, ?> createResponse() {
        ApacheServletHttpResponse<Object> r = new ApacheServletHttpResponse<>(responseContext, conversionService);
        primaryResponse = r;
        return r;
    }

    @Override
    public ClassicHttpRequest getNativeRequest() {
        return request;
    }

    @Override
    public @NonNull Cookies getCookies() {
        List<String> current = headers.getAll(HttpHeaders.COOKIE);
        if (!current.equals(cookieHeaders)) {
            cookieHeaders = new ArrayList<>(current);
            cookies = parseCookies(current, conversionService);
            addedCookies.values().forEach(cookie -> cookies.put(cookie.getName(), cookie));
        }
        return cookies;
    }

    @Override
    public @NonNull MutableHttpParameters getParameters() {
        MultiValuesQueryParameters current = parameters;
        if (current == null) {
            current = parametersSource.get();
            parameters = current;
        }
        return current;
    }

    @Override
    public @NonNull HttpMethod getMethod() {
        return method;
    }

    @Override
    protected String getNativeMethodName() {
        return request.getMethod();
    }

    @Override
    public void close() {
        runDisposalResources();
    }

    @Override
    public boolean abortResponse(Throwable failure) {
        responseContext.abort();
        return true;
    }

    /**
     * Consumes what the route left of the body, so that the next request on the connection starts at its own
     * request line; a body over the size limit is not read, and the connection is closed instead.
     */
    void discardUnreadBody() {
        if (bodyTooLarge != null) {
            // not a byte of it was read: some is read once the response is sent, before the connection is closed
            responseContext.connectionClose = true;
            responseContext.beforeClose = framedBody::linger;
            return;
        }
        if (responseContext.connectionClose) {
            return;
        }
        // read to its end, the declared length or the last chunk, but not past the size limit: a body that does not
        // end within it closes the connection
        if (!framedBody.drain()) {
            responseContext.connectionClose = true;
            if (framedBody.limitExceeded) {
                responseContext.beforeClose = framedBody::linger;
            }
        }
    }

    @Override
    public @NonNull URI getUri() {
        return uri;
    }

    @Override
    public MutableHttpRequest<B> cookie(Cookie cookie) {
        addedCookies.put(cookie.getName(), cookie);
        // brought up to date with the headers first
        getCookies();
        cookies.put(cookie.getName(), cookie);
        return this;
    }

    @Override
    public MutableHttpRequest<B> uri(URI uri) {
        // the query parameters follow the URI: those of the previous URI are replaced, the fields of a form kept.
        // Applied when the parameters are first read, so that the form is not read for a change of the URI
        Map<String, List<String>> previousQuery = new QueryStringDecoder(getUri()).parameters();
        Map<String, List<String>> newQuery = new QueryStringDecoder(uri).parameters();
        MultiValuesQueryParameters current = parameters;
        Supplier<MultiValuesQueryParameters> base = current != null ? () -> current : parametersSource;
        this.parametersSource = () -> {
            Map<CharSequence, List<String>> values = new LinkedHashMap<>();
            newQuery.forEach((name, list) -> values.put(name, new ArrayList<>(list)));
            MultiValuesQueryParameters previous = base.get();
            for (String name : previous.names()) {
                List<String> rest = new ArrayList<>(previous.getAll(name));
                previousQuery.getOrDefault(name, List.of()).forEach(rest::remove);
                if (!rest.isEmpty()) {
                    values.computeIfAbsent(name, k -> new ArrayList<>()).addAll(rest);
                }
            }
            return new MultiValuesQueryParameters(values, conversionService);
        };
        this.parameters = null;
        this.uri = uri;
        return this;
    }

    @Override
    public @NonNull MutableHttpHeaders getHeaders() {
        return headers;
    }

    @Override
    public @NonNull ByteBody byteBody() {
        return byteBody.get();
    }

    @Override
    public @NonNull ByteBodyFactory byteBodyFactory() {
        return byteBodyFactory;
    }

    @Override
    public void setConversionService(@NonNull ConversionService conversionService) {
        // Not implemented
    }

    private static SimpleCookies parseCookies(List<String> cookieHeaders, ConversionService conversionService) {
        SimpleCookies cookies = new SimpleCookies(conversionService);

        // Manually parse cookies from the response headers
        for (String cookie : cookieHeaders) {

            String name = null;
            int start = 0;
            for (int i = 0; i < cookie.length(); ++i) {
                if (i < cookie.length() - 1 && cookie.charAt(i) == ';' && cookie.charAt(i + 1) == ' ') {
                    if (name != null) {
                        cookies.put(name, Cookie.of(name, cookie.substring(start, i)));
                        name = null;
                        start = i + 2;
                        ++i;
                    }
                } else if (cookie.charAt(i) == '=') {
                    name = cookie.substring(start, i);
                    start = i + 1;
                }
            }
            if (name != null) {
                cookies.put(name, Cookie.of(name, cookie.substring(start)));
            }
        }
        return cookies;
    }

    private static MultiValueHeaders createHeaders(
        Header[] headers, ConversionService conversionService
    ) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (Header header: headers) {
            if (!map.containsKey(header.getName())) {
                map.put(header.getName(), new ArrayList<>(1));
            }
            map.get(header.getName()).add(header.getValue());
        }
        return new MultiValueHeaders(map, conversionService);
    }

    private static MultiValuesQueryParameters parseQueryParameters(URI uri, ConversionService conversionService) {
        Map<CharSequence, List<String>> map = new URIBuilder(uri).getQueryParams().stream()
            .collect(Collectors.groupingBy(
                    NameValuePair::getName,
                    Collectors.mapping(NameValuePair::getValue, Collectors.toList())
            ));
        return new MultiValuesQueryParameters(map, conversionService);
    }

    /**
     * The parameters of the request: the query parameters, and the fields of a URL encoded form.
     */
    private MultiValuesQueryParameters resolveParameters() {
        Map<CharSequence, List<String>> merged = new LinkedHashMap<>();
        for (String name : queryParameters.names()) {
            List<String> values = queryParameters.getAll(name);
            if (!values.isEmpty()) {
                merged.put(name, new ArrayList<>(values));
            }
        }
        MediaType contentType = getContentType().orElse(null);
        if (contentType == null || !contentType.matches(MediaType.APPLICATION_FORM_URLENCODED_TYPE) || isBodySet()) {
            return new MultiValuesQueryParameters(merged, conversionService);
        }
        if (bodyTooLarge != null) {
            // the fields are read from the body, which is over the limit
            throw bodyTooLarge;
        }
        ConvertibleMultiValues<CharSequence> formData = getFormData();
        for (String name : formData.names()) {
            List<CharSequence> values = formData.getAll(name);
            if (values == null || values.isEmpty()) {
                merged.computeIfAbsent(name, key -> new ArrayList<>());
                continue;
            }
            List<String> target = merged.computeIfAbsent(name, key -> new ArrayList<>());
            for (CharSequence value : values) {
                target.add(Objects.requireNonNull(value, "form value").toString());
            }
        }
        return new MultiValuesQueryParameters(merged, conversionService);
    }

    /**
     * The body as its framing delimits it. Closing it does not read the rest of the body, e.g. when a route or a
     * publisher cancels: what is left is consumed by {@link #drain()} once the response is sent, bounded by
     * {@code micronaut.server.max-request-size}.
     */
    private static final class FramedBodyStream extends InputStream {

        private static final int DRAIN_BUFFER_SIZE = 8192;
        /**
         * How much of a body over the limit is read before the connection is closed, as Tomcat's
         * {@code maxSwallowSize}: enough for a client to read the response while it is still sending.
         */
        private static final long LINGER_SIZE = 2 * 1024 * 1024L;

        private final InputStream framed;
        private final long maxBodySize;
        private long consumed;
        private boolean limitExceeded;

        FramedBodyStream(InputStream framed, long maxBodySize) {
            this.framed = framed;
            this.maxBodySize = maxBodySize;
        }

        @Override
        public int read() throws IOException {
            int b = framed.read();
            if (b >= 0) {
                consumed(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = framed.read(b, off, len);
            if (n > 0) {
                consumed(n);
            }
            return n;
        }

        @Override
        public int available() throws IOException {
            return framed.available();
        }

        @Override
        public void close() {
            // the rest of the body is not read here: see drain()
        }

        private void consumed(long n) {
            consumed += n;
            if (consumed > maxBodySize) {
                limitExceeded = true;
                throw new ContentLengthExceededException(maxBodySize, consumed);
            }
        }

        /**
         * Reads the rest of the body, but no more than the size limit allows.
         *
         * @return Whether the body was read to its end, so that the connection can carry another request
         */
        boolean drain() {
            byte[] buffer = new byte[DRAIN_BUFFER_SIZE];
            if (limitExceeded) {
                return false;
            }
            try {
                while (true) {
                    long remaining = maxBodySize - consumed;
                    int len = remaining >= DRAIN_BUFFER_SIZE ? DRAIN_BUFFER_SIZE : (int) remaining + 1;
                    int n = framed.read(buffer, 0, len);
                    if (n < 0) {
                        return true;
                    }
                    consumed += n;
                    if (consumed > maxBodySize) {
                        limitExceeded = true;
                        return false;
                    }
                }
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        /**
         * Reads a little more of a body over the limit once the response is sent, before the connection is closed:
         * closing it with unread input resets it, which can discard the response before the client reads it.
         */
        void linger() {
            byte[] buffer = new byte[DRAIN_BUFFER_SIZE];
            try {
                long read = 0;
                while (read < LINGER_SIZE) {
                    int n = framed.read(buffer, 0, buffer.length);
                    if (n < 0) {
                        return;
                    }
                    read += n;
                }
            } catch (IOException | RuntimeException e) {
                // the connection is closed anyway
            }
        }
    }

}
