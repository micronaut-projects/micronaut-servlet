package io.micronaut.http.poja.apache

import io.micronaut.context.ApplicationContext
import io.micronaut.http.poja.PojaConnection
import io.micronaut.runtime.ApplicationConfiguration
import io.micronaut.servlet.http.ServletHttpHandler
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Timeout

import java.nio.charset.StandardCharsets

/**
 * A subclass of the Apache runtime written before the connection was passed, which overrides the run hook without
 * it, still runs every connection; without the override, the runtime serves the connection itself.
 */
@Timeout(30)
class ApacheLegacyRunHookSpec extends Specification {

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run(['spec.name': 'ApacheLegacyRunHookSpec'], 'test')

    void "a subclass overriding only the hook without the connection runs through #entry"() {
        given:
        def application = new LegacyApacheApplication(context)

        when:
        run(application)

        then:
        application.legacyHookCalled

        where:
        entry                  | run
        'start(input, output)' | { LegacyApacheApplication a -> a.start(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()) }
        'a known connection'   | { LegacyApacheApplication a -> a.serve(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), knownConnection()) }
    }

    void "the runtime itself still serves a known connection"() {
        given:
        def application = new ApacheServerlessApplication(context, context.getBean(ApplicationConfiguration))
        def output = new ByteArrayOutputStream()

        when:
        application.serve(new ByteArrayInputStream("GET /missing HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
            output, knownConnection())

        then:
        output.toString(StandardCharsets.US_ASCII).startsWith("HTTP/1.1 404")
    }

    private static PojaConnection knownConnection() {
        new PojaConnection(new InetSocketAddress(InetAddress.loopbackAddress, 8080), new InetSocketAddress(InetAddress.loopbackAddress, 54321))
    }

    static final class LegacyApacheApplication extends ApacheServerlessApplication {
        boolean legacyHookCalled

        LegacyApacheApplication(ApplicationContext context) {
            super(context, context.getBean(ApplicationConfiguration))
        }

        @Override
        protected void runIndefinitely(ServletHttpHandler<ApacheServletHttpRequest<?>, ApacheServletHttpResponse<?>> servletHttpHandler,
                                       InputStream input, OutputStream output) throws IOException {
            legacyHookCalled = true
        }
    }
}
