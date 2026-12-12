package io.micronaut.http.poja

import io.micronaut.core.convert.ArgumentConversionContext
import io.micronaut.core.convert.ConversionService
import io.micronaut.core.convert.value.ConvertibleValues
import io.micronaut.core.io.buffer.ByteArrayBufferFactory
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpMethod
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpHeaders
import io.micronaut.http.MutableHttpParameters
import io.micronaut.http.MutableHttpRequest
import io.micronaut.http.body.ByteBody
import io.micronaut.http.body.ByteBodyFactory
import io.micronaut.http.cookie.Cookie
import io.micronaut.http.cookie.Cookies
import io.micronaut.http.poja.util.MultiValueHeaders
import io.micronaut.http.poja.util.MultiValuesQueryParameters
import io.micronaut.http.simple.cookies.SimpleCookies
import io.micronaut.servlet.http.ServletHttpResponse
import io.micronaut.context.ApplicationContext
import io.micronaut.http.HttpStatus
import io.micronaut.http.exceptions.HttpStatusException
import io.micronaut.runtime.ApplicationConfiguration
import io.micronaut.servlet.http.ServletHttpHandler
import reactor.core.publisher.Flux
import spock.lang.Specification

import java.nio.charset.StandardCharsets

class PojaHttpRequestSpec extends Specification {

    void "form submission bodies are exposed as convertible values"() {
        given:
        def request = new TestPojaHttpRequest("first=one&empty=&second=two", MediaType.APPLICATION_FORM_URLENCODED_TYPE)

        when:
        Optional<ConvertibleValues> body = request.getBody(ConvertibleValues)

        then:
        body.present
        body.get().get("first", String).get() == "one"
        body.get().get("second", String).get() == "two"
        body.get().get("empty", String).empty
        request.formSubmission
    }

    void "a multipart body is decoded as multipart, its files left out"() {
        given:
        def body = "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"title\"\r\n\r\n" +
            "hello world\r\n" +
            "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n" +
            "Content-Type: text/plain\r\n\r\n" +
            "content\r\n" +
            "--XYZ--\r\n"
        def request = new TestPojaHttpRequest(body, MediaType.of("multipart/form-data; boundary=XYZ"))

        when:
        Optional<ConvertibleValues> values = request.getBody(ConvertibleValues)

        then:
        values.present
        values.get().get("title", String).get() == "hello world"
        !values.get().contains("file")
    }

    void "a text part of a multipart form is decoded with the charset of its own Content-Type"() {
        given:
        def out = new ByteArrayOutputStream()
        out.write(("--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"title\"\r\n" +
            "Content-Type: text/plain; charset=ISO-8859-1\r\n\r\n").getBytes(StandardCharsets.US_ASCII))
        out.write("héllo".getBytes(StandardCharsets.ISO_8859_1))
        out.write("\r\n--XYZ--\r\n".getBytes(StandardCharsets.US_ASCII))
        // the request itself is UTF-8
        def request = new TestPojaHttpRequest(out.toByteArray(), MediaType.of("multipart/form-data; boundary=XYZ; charset=UTF-8"))

        expect:
        request.getBody(ConvertibleValues).get().get("title", String).get() == "héllo"
        request.getFormValues("title") == ["héllo"]
    }

    void "an empty first value of a multipart field keeps the values of the same name that follow"() {
        given:
        def body = "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"tag\"\r\n\r\n" +
            "\r\n" +
            "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"tag\"\r\n\r\n" +
            "later\r\n" +
            "--XYZ--\r\n"
        def request = new TestPojaHttpRequest(body, MediaType.of("multipart/form-data; boundary=XYZ"))

        expect:
        request.getBody(ConvertibleValues).get().get("tag", String).get() == "later"
        request.getFormValues("tag") == ["later"]
    }

    void "the field limit applies to the form body"() {
        given:
        def request = new TestPojaHttpRequest("a=1&b=2&c=3", MediaType.APPLICATION_FORM_URLENCODED_TYPE)
        request.setFormLimits(2, Long.MAX_VALUE)

        when:
        request.getBody(ConvertibleValues)

        then:
        HttpStatusException e = thrown()
        e.status == HttpStatus.REQUEST_ENTITY_TOO_LARGE
    }

    void "the field and file limits apply to the raw fields"() {
        given:
        def body = "--XYZ\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n\r\n" +
            "0123456789\r\n" +
            "--XYZ--\r\n"
        def request = new TestPojaHttpRequest(body, MediaType.of("multipart/form-data; boundary=XYZ"))
        request.setFormLimits(10, 5)

        when:
        Flux.from(request.getRawFormFields()).collectList().block()

        then:
        HttpStatusException e = thrown()
        e.status == HttpStatus.REQUEST_ENTITY_TOO_LARGE

        when:
        def urlEncoded = new TestPojaHttpRequest("a=1&b=2", MediaType.APPLICATION_FORM_URLENCODED_TYPE)
        urlEncoded.setFormLimits(1, Long.MAX_VALUE)
        Flux.from(urlEncoded.getRawFormFields()).collectList().block()

        then:
        HttpStatusException tooMany = thrown()
        tooMany.status == HttpStatus.REQUEST_ENTITY_TOO_LARGE
    }

    void "start without a connection runs the hook a runtime written before the connection overrides"() {
        given:
        def context = ApplicationContext.run()
        def application = new LegacyApplication(context)

        when:
        application.start(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())

        then:
        application.legacyHookCalled

        cleanup:
        context.close()
    }

    void "start on a known connection, like an inherited socket, still runs the hook a runtime written before the connection overrides"() {
        given:
        def context = ApplicationContext.run()
        def application = new LegacyApplication(context)
        def connection = new PojaConnection(new InetSocketAddress(InetAddress.loopbackAddress, 8080),
            new InetSocketAddress(InetAddress.loopbackAddress, 54321))

        when:
        application.start(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), connection)

        then:
        application.legacyHookCalled

        when:
        application.legacyHookCalled = false
        application.serve(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), connection)

        then:
        application.legacyHookCalled

        cleanup:
        context.close()
    }

    void "a runtime that overrides the hook with the connection runs it on a known connection, and its subclass too"() {
        given:
        def context = ApplicationContext.run()
        def application = new ConnectionAwareSubclass(context)
        def connection = new PojaConnection(new InetSocketAddress(InetAddress.loopbackAddress, 8080), null)

        when:
        application.start(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), connection)

        then:
        application.connection == connection

        when:
        def legacy = new LegacySubclass(context)
        legacy.serve(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), connection)

        then:
        legacy.legacyHookCalled

        cleanup:
        context.close()
    }

    void "the default hooks run the requests of a known connection with its addresses"() {
        given:
        def context = ApplicationContext.run()
        def application = new SingleRequestApplication(context)
        def connection = new PojaConnection(new InetSocketAddress(InetAddress.loopbackAddress, 8080), null)

        when:
        application.serve(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), connection)

        then:
        application.connections == [connection]

        when:
        application.start(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())

        then:
        application.connections == [connection, PojaConnection.UNKNOWN]

        cleanup:
        context.close()
    }

    static final class SingleRequestApplication extends PojaHttpServerlessApplication<Object, Object> {
        List<PojaConnection> connections = []

        SingleRequestApplication(ApplicationContext context) {
            super(context, context.getBean(ApplicationConfiguration))
        }

        @Override
        protected boolean handleSingleRequest(ServletHttpHandler<Object, Object> servletHttpHandler, InputStream input, OutputStream output, PojaConnection connection) throws IOException {
            connections << connection
            return false
        }
    }

    static class LegacyApplication extends PojaHttpServerlessApplication<Object, Object> {
        boolean legacyHookCalled

        LegacyApplication(ApplicationContext context) {
            super(context, context.getBean(ApplicationConfiguration))
        }

        @Override
        protected void runIndefinitely(ServletHttpHandler<Object, Object> servletHttpHandler, InputStream input, OutputStream output) throws IOException {
            legacyHookCalled = true
        }
    }

    static final class LegacySubclass extends LegacyApplication {
        LegacySubclass(ApplicationContext context) {
            super(context)
        }
    }

    static class ConnectionAwareApplication extends PojaHttpServerlessApplication<Object, Object> {
        PojaConnection connection

        ConnectionAwareApplication(ApplicationContext context) {
            super(context, context.getBean(ApplicationConfiguration))
        }

        @Override
        protected void runIndefinitely(ServletHttpHandler<Object, Object> servletHttpHandler, InputStream input, OutputStream output) throws IOException {
            throw new AssertionError("the hook with the connection is overridden")
        }

        @Override
        protected void runIndefinitely(ServletHttpHandler<Object, Object> servletHttpHandler, InputStream input, OutputStream output, PojaConnection connection) throws IOException {
            this.connection = connection
        }
    }

    static final class ConnectionAwareSubclass extends ConnectionAwareApplication {
        ConnectionAwareSubclass(ApplicationContext context) {
            super(context)
        }
    }

    void "the reader decodes the body with the charset of the request"() {
        given:
        def text = "héllo à börk"
        def request = new TestPojaHttpRequest(text.getBytes(StandardCharsets.ISO_8859_1),
            MediaType.of("text/plain;charset=ISO-8859-1"))

        expect:
        request.reader.text == text
    }

    void "the reader decodes the body as UTF-8 without a charset"() {
        given:
        def text = "héllo à börk"
        def request = new TestPojaHttpRequest(text.getBytes(StandardCharsets.UTF_8), MediaType.TEXT_PLAIN_TYPE)

        expect:
        request.reader.text == text
    }

    void "multi value headers standardize names and mutate values"() {
        given:
        def headers = new MultiValueHeaders(["content-TYPE": ["text/plain"]], ConversionService.SHARED)

        expect:
        headers.get(HttpHeaders.CONTENT_TYPE) == "text/plain"
        headers.names().contains(HttpHeaders.CONTENT_TYPE)

        when:
        headers.add("x-test-header", "one")
        headers.add("X-Test-Header", "two")

        then:
        headers.getAll("X-Test-Header") == ["one", "two"]

        when:
        headers.remove("x-test-header")

        then:
        headers.getAll("X-Test-Header").empty

        when:
        headers.get(null)

        then:
        thrown(NullPointerException)
    }

    void "multi value query parameters add character sequence values"() {
        given:
        Map<CharSequence, List<String>> values = new LinkedHashMap<>()
        values.put("existing", ["1"])
        def parameters = new MultiValuesQueryParameters(values, ConversionService.SHARED)

        when:
        parameters.add("added", ["2", "3"])

        then:
        parameters.get("existing") == "1"
        parameters.getAll("added") == ["2", "3"]
        parameters.names().containsAll(["existing", "added"])
    }

    private static final class TestPojaHttpRequest extends PojaHttpRequest<Object, Object, Object> {
        private final ByteBody byteBody
        private final MutableHttpHeaders headers
        private final MutableHttpParameters parameters =
            new MultiValuesQueryParameters(Collections.emptyMap(), ConversionService.SHARED)
        private final Cookies cookies = new SimpleCookies(ConversionService.SHARED)

        TestPojaHttpRequest(String body, MediaType contentType) {
            this(body.getBytes(StandardCharsets.UTF_8), contentType)
        }

        TestPojaHttpRequest(byte[] body, MediaType contentType) {
            super(ConversionService.SHARED, null)
            this.byteBody = ByteBodyFactory.createDefault(ByteArrayBufferFactory.INSTANCE).adapt(body)
            this.headers = new MultiValueHeaders([(HttpHeaders.CONTENT_TYPE): [contentType.toString()]], ConversionService.SHARED)
        }

        @Override
        ByteBody byteBody() {
            byteBody
        }

        @Override
        ServletHttpResponse<Object, ?> getResponse() {
            throw new UnsupportedOperationException()
        }

        @Override
        ServletHttpResponse<Object, ?> createResponse() {
            throw new UnsupportedOperationException()
        }

        @Override
        Object getNativeRequest() {
            new Object()
        }

        @Override
        MutableHttpParameters getParameters() {
            parameters
        }

        @Override
        HttpMethod getMethod() {
            HttpMethod.POST
        }

        @Override
        URI getUri() {
            URI.create("/")
        }

        @Override
        Cookies getCookies() {
            cookies
        }

        @Override
        MutableHttpRequest<Object> cookie(Cookie cookie) {
            cookies.put(cookie.name, cookie)
            this
        }

        @Override
        MutableHttpRequest<Object> uri(URI uri) {
            this
        }

        @Override
        <T> MutableHttpRequest<T> body(T body) {
            throw new UnsupportedOperationException()
        }

        @Override
        MutableHttpHeaders getHeaders() {
            headers
        }

        @Override
        Optional<Object> getBody() {
            getBody(Object)
        }

        @Override
        void setConversionService(ConversionService conversionService) {
        }
    }
}
