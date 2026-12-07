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
import io.micronaut.http.HttpStatus;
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
import org.apache.hc.core5.http.HttpVersion;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.ProtocolVersion;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.impl.io.ChunkedInputStream;
import org.apache.hc.core5.http.impl.io.ContentLengthInputStream;
import org.apache.hc.core5.http.impl.io.DefaultHttpRequestParser;
import org.apache.hc.core5.http.io.SessionInputBuffer;
import org.apache.hc.core5.net.URIBuilder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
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
    private static final String EXPECT_CONTINUE = "100-continue";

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
     * The body as its framing delimits it, which has to be consumed before the next request on the connection, or
     * {@code null} for a request without a body.
     */
    private final @Nullable ApacheRequestBodyInputStream bodyStream;
    private final ByteBodyFactory byteBodyFactory;
    private @Nullable ContentLengthExceededException bodyTooLarge;

    private ApacheServletHttpResponse<?> primaryResponse;

    /**
     * Create an Apache-based request with the default line and header limits and no body size limit.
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
            byteBufferFactory, PojaConnection.UNKNOWN, BodySizeLimits.UNLIMITED, Http1Config.DEFAULT);
    }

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
     * @param http1Config The HTTP/1.1 parsing limits
     * @param maxBodySize The maximum body size ({@code micronaut.server.max-request-size}), negative for no limit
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
        Http1Config http1Config,
        long maxBodySize
    ) {
        this(inputStream, responseContext, sessionInputBuffer, conversionService, messageBodyHandlerRegistry, ioExecutor,
            byteBufferFactory, PojaConnection.UNKNOWN,
            new BodySizeLimits(maxBodySize < 0 ? Long.MAX_VALUE : maxBodySize, BodySizeLimits.UNLIMITED.maxBufferSize()),
            http1Config);
    }

    /**
     * Create an Apache-based request, on a connection whose addresses are known, applying the server's body size
     * limits and the default line and header limits.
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
     * @since 6.3.0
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
        this(inputStream, responseContext, sessionInputBuffer, conversionService, messageBodyHandlerRegistry, ioExecutor,
            byteBufferFactory, connection, bodySizeLimits, Http1Config.DEFAULT);
    }

    /**
     * Create an Apache-based request, on a connection whose addresses are known, applying the server's body size
     * limits and the given line and header limits.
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
     * @param http1Config The HTTP/1.1 parsing limits
     * @since 6.3.0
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
        BodySizeLimits bodySizeLimits,
        Http1Config http1Config
    ) {
        super(conversionService, messageBodyHandlerRegistry, connection);
        this.responseContext = responseContext;
        DefaultHttpRequestParser parser = new DefaultHttpRequestParser(http1Config);

        try {
            request = parser.parse(sessionInputBuffer, inputStream);
        } catch (HttpException | IOException e) {
            throw new ApacheServletBadRequestException("HTTP request could not be parsed", e);
        }
        if (request == null) {
            throw new NoPojaRequestException();
        }
        if (isHttp10(request)) {
            // An HTTP/1.0 connection is not persistent (the response does not announce keep-alive), and a response
            // body without a length is delimited by closing it. Set before anything can fail, so a rejection is
            // framed the same way.
            responseContext.connectionClose = true;
            responseContext.closeDelimited = true;
        }

        // Frame the body before anything else can fail, following RFC 9112 section 6.3. A request whose framing is
        // ambiguous is rejected (and the connection closed by the caller), because where its body ends, and so
        // where the next request starts, cannot be known.
        // an unsupported expectation is rejected whether or not the request has a body
        boolean expectsContinue = expectsContinue(request);
        boolean chunked = isChunked(request);
        // a request with neither a chunked transfer coding nor a Content-Length has no body
        long contentLength = chunked ? -1 : Math.max(parseContentLength(request), 0);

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
        long maxBodySize = bodySizeLimits.maxBodySize();
        InputStream framedStream;
        if (chunked) {
            framedStream = new ChunkedInputStream(sessionInputBuffer, inputStream, http1Config);
        } else if (contentLength > 0) {
            framedStream = new ContentLengthInputStream(sessionInputBuffer, inputStream, contentLength);
        } else {
            framedStream = null;
        }
        ApacheRequestBodyInputStream body = framedStream == null ? null : new ApacheRequestBodyInputStream(
            framedStream, maxBodySize, expectsContinue ? responseContext::sendContinue : null);
        this.bodyStream = body;
        OptionalLong optionalContentLength = contentLength >= 0 ? OptionalLong.of(contentLength) : OptionalLong.empty();
        byteBodyFactory = ByteBodyFactory.createDefault(byteBufferFactory);
        if (contentLength > maxBodySize) {
            // refused without reading a byte: every read of the body fails, so a route that binds it answers 413
            // as on the Netty server, and the unread bytes close the connection
            ContentLengthExceededException tooLarge = new ContentLengthExceededException(maxBodySize, contentLength);
            bodyTooLarge = tooLarge;
            responseContext.connectionClose = true;
            byteBody = SupplierUtil.memoized(() -> byteBodyFactory.adapt(Flux.error(tooLarge), optionalContentLength));
        } else if (!method.permitsRequestBody() || body == null) {
            // no body by the framing rules, or one that has no meaning for the method: the route sees an empty body,
            // as on the servlet engine, which a required body argument refuses; a body is consumed after the response
            byteBody = SupplierUtil.memoized(byteBodyFactory::createEmpty);
        } else {
            // the body stream keeps a chunked body within the limit too
            long length = contentLength;
            byteBody = SupplierUtil.memoized(() -> {
                InputStream rest = body;
                if (length > 0 && length <= bodySizeLimits.maxBufferSize() && !StreamingBodyRoutes.readsBodyAsStream(this)) {
                    // a body that fits the buffer is read whole on the request thread, like on the servlet engine,
                    // unless the route takes it as a stream, which only claims it until the route reads it
                    byte[] bytes = new byte[(int) length];
                    int read;
                    try {
                        read = readArrived(body, bytes);
                    } catch (IOException e) {
                        throw new InternalServerException("Error reading request body: " + e.getMessage(), e);
                    }
                    if (read == bytes.length) {
                        return byteBodyFactory.adapt(bytes);
                    }
                    // the rest has not arrived yet: it is streamed rather than waited for on the request thread, which
                    // a client that stops sending would otherwise hold
                    rest = new SequenceInputStream(new ByteArrayInputStream(bytes, 0, read), body);
                }
                // read through the size limits, like on the servlet engine: what is buffered to decode the body in
                // memory is bounded by micronaut.server.max-request-buffer-size
                return byteBodyFactory.adapt(
                    InputStreamByteBody.create(rest, optionalContentLength, ioExecutor, byteBodyFactory).toReadBufferPublisher(),
                    bodySizeLimits, headers, null);
            });
        }
        primaryResponse = new ApacheServletHttpResponse<>(responseContext, conversionService);
    }

    /**
     * Reads the part of the body that has arrived, without waiting for the rest.
     *
     * @param body The body
     * @param bytes Where the body is read to, as long as the body
     * @return How many bytes were read
     * @throws IOException If the body cannot be read
     */
    private static int readArrived(InputStream body, byte[] bytes) throws IOException {
        int read = 0;
        while (read < bytes.length) {
            int available = body.available();
            if (available <= 0) {
                break;
            }
            int n = body.read(bytes, read, Math.min(available, bytes.length - read));
            if (n < 0) {
                throw new IOException("The body ended before its declared length");
            }
            read += n;
        }
        if (read == bytes.length && body.read() >= 0) {
            // the declared length ends the body: the read only marks its end, without waiting
            throw new IOException("The body is longer than its declared length");
        }
        return read;
    }

    private static boolean isHttp10(ClassicHttpRequest request) {
        ProtocolVersion version = request.getVersion();
        return version != null && !version.greaterEquals(HttpVersion.HTTP_1_1);
    }

    private static boolean expectsContinue(ClassicHttpRequest request) {
        if (isHttp10(request)) {
            // RFC 9110 section 10.1.1: the expectation is ignored on an HTTP/1.0 request
            return false;
        }
        Header[] expectations = request.getHeaders(HttpHeaders.EXPECT);
        if (expectations.length == 0) {
            return false;
        }
        for (String expectation : headerTokens(expectations)) {
            if (!EXPECT_CONTINUE.equalsIgnoreCase(expectation)) {
                throw new ApacheServletBadRequestException("Unsupported expectation", null, HttpStatus.EXPECTATION_FAILED);
            }
        }
        return true;
    }

    private static boolean isChunked(ClassicHttpRequest request) {
        Header[] transferEncodings = request.getHeaders(HttpHeaders.TRANSFER_ENCODING);
        if (transferEncodings.length == 0) {
            return false;
        }
        if (request.getHeaders(HttpHeaders.CONTENT_LENGTH).length > 0) {
            // a request with both may be an attempt to smuggle another one
            throw new ApacheServletBadRequestException("Request must not carry both Content-Length and Transfer-Encoding");
        }
        // chunked has to be the final coding, and no other coding is supported, so it has to be the only one
        List<String> codings = headerTokens(transferEncodings);
        if (codings.size() != 1 || !TRANSFER_ENCODING_CHUNKED.equalsIgnoreCase(codings.get(0))) {
            throw new ApacheServletBadRequestException("Unsupported Transfer-Encoding");
        }
        return true;
    }

    private static long parseContentLength(ClassicHttpRequest request) {
        Header[] contentLengths = request.getHeaders(HttpHeaders.CONTENT_LENGTH);
        if (contentLengths.length == 0) {
            return -1;
        }
        List<String> values = headerTokens(contentLengths);
        if (values.size() != 1) {
            throw new ApacheServletBadRequestException("Invalid Content-Length");
        }
        String value = values.get(0);
        // digits only (RFC 9110 8.6): no sign, which Long.parseLong would accept
        if (value.isEmpty()) {
            throw new ApacheServletBadRequestException("Invalid Content-Length");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw new ApacheServletBadRequestException("Invalid Content-Length");
            }
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ApacheServletBadRequestException("Invalid Content-Length", e);
        }
    }

    private static List<String> headerTokens(Header[] headers) {
        List<String> tokens = new ArrayList<>(headers.length);
        for (Header header : headers) {
            String value = header.getValue();
            if (value == null) {
                tokens.add("");
                continue;
            }
            for (String token : value.split(",", -1)) {
                tokens.add(token.trim());
            }
        }
        return tokens;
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
     * Consume what the application left unread of the body, within the size limit, so that the next request on the
     * session stream is parsed from where this body ends. A body over the size limit is not read.
     *
     * @return {@code true} if the body was consumed and another request can follow, {@code false} if the
     * connection has to be closed
     */
    boolean discardBody() {
        if (bodyTooLarge != null) {
            return false;
        }
        return bodyStream == null || bodyStream.discardRemaining();
    }

    /**
     * Take the body away from the application when the connection is closed rather than reused.
     *
     * @return Whether the connection input may be read directly, because no application read is in progress
     */
    boolean detachBody() {
        return bodyStream == null || bodyStream.tryDetach();
    }

    /**
     * @return Whether the body is over the size limit, whether declared so or found to be when read
     */
    boolean isBodyOverLimit() {
        return bodyTooLarge != null || (bodyStream != null && bodyStream.isLimitExceeded());
    }

    /**
     * Read up to {@code limit} more bytes of a body the connection is closed for, see
     * {@link ApacheRequestBodyInputStream#linger(long)}.
     *
     * @param limit The most bytes to read
     */
    void lingerBody(long limit) {
        if (bodyStream != null) {
            bodyStream.linger(limit);
        }
    }

    /**
     * @return Whether part of the body has not been read yet
     */
    boolean hasUnreadBody() {
        return bodyStream != null && !bodyStream.isFinished();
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
}
