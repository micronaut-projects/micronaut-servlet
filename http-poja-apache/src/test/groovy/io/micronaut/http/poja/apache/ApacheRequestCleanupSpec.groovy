package io.micronaut.http.poja.apache

import io.micronaut.context.ApplicationContext
import io.micronaut.core.convert.ConversionService
import io.micronaut.core.io.buffer.ByteArrayBufferFactory
import io.micronaut.http.body.ByteBody
import io.micronaut.http.body.MessageBodyHandlerRegistry
import org.apache.hc.core5.http.impl.io.SessionInputBufferImpl
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Timeout

import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The cleanup of a request releases its byte body.
 */
@Timeout(30)
class ApacheRequestCleanupSpec extends Specification {

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run(['spec.name': 'ApacheRequestCleanupSpec'], 'test')

    @Shared
    ExecutorService ioExecutor = Executors.newSingleThreadExecutor()

    void cleanupSpec() {
        ioExecutor.shutdownNow()
    }

    void "the byte body is closed by the cleanup of the request, also after a filter consumed a split of it"() {
        given:
        def request = request("POST /x HTTP/1.1\r\nHost: h\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")

        when: "a filter consumes a split"
        def copy = request.byteBody().split(ByteBody.SplitBackpressureMode.FASTEST).buffer().get()
        def text = copy.toString(StandardCharsets.UTF_8)
        copy.close()

        then:
        text == 'hello'

        when:
        request.close()
        request.byteBody().split(ByteBody.SplitBackpressureMode.FASTEST)

        then: "the body itself is closed"
        thrown(IllegalStateException)
    }

    void "a byte body first asked for after the cleanup is closed at once"() {
        given:
        def request = request("POST /x HTTP/1.1\r\nHost: h\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello")

        when:
        request.close()
        request.byteBody().split(ByteBody.SplitBackpressureMode.FASTEST)

        then:
        thrown(IllegalStateException)
    }

    private ApacheServletHttpRequest<Object> request(String raw) {
        def responseContext = new ApacheResponseContext(context.getBean(ApacheServletConfiguration), new ByteArrayOutputStream())
        new ApacheServletHttpRequest<>(
            new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)),
            responseContext,
            new SessionInputBufferImpl(8192),
            ConversionService.SHARED,
            context.getBean(MessageBodyHandlerRegistry),
            ioExecutor,
            ByteArrayBufferFactory.INSTANCE
        )
    }
}
