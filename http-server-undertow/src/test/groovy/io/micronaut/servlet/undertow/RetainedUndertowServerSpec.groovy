package io.micronaut.servlet.undertow

import io.micronaut.core.io.socket.SocketUtils
import io.undertow.Undertow
import io.undertow.server.HttpHandler
import io.undertow.server.HttpServerExchange
import org.xnio.OptionMap
import org.xnio.Xnio
import org.xnio.XnioWorker
import spock.lang.Specification

/**
 * The server kept across the restarts of development mode starts once, and only a server that started is kept.
 */
class RetainedUndertowServerSpec extends Specification {

    private static final HttpHandler SERVED = { HttpServerExchange exchange -> exchange.responseSender.send("served") } as HttpHandler

    void "a builder with a worker of its own starts the kept server, which serves the generation"() {
        given: 'a worker, which the builder has before its server starts'
        XnioWorker worker = Xnio.getInstance(Undertow.classLoader).createWorker(OptionMap.EMPTY)
        int port = SocketUtils.findAvailableTcpPort()
        RetainedUndertowServer retained = new RetainedUndertowServer()

        when:
        Undertow server = retained.serve(Undertow.builder().setWorker(worker).addHttpListener(port, "localhost"),
            new RetainedUndertowServer.Served(SERVED, null), "exposed []")

        then:
        server.worker != null
        !retained.listening(server)

        when:
        retained.start()

        then:
        retained.listening(server)
        new URL("http://localhost:$port/").text == "served"

        cleanup:
        retained.close()
        worker.shutdownNow()
    }

    void "a server that fails to start is not kept, and the next generation builds and starts its own"() {
        given:
        ServerSocket busy = new ServerSocket(0, 50, InetAddress.getByName("localhost"))
        int port = SocketUtils.findAvailableTcpPort()
        RetainedUndertowServer retained = new RetainedUndertowServer()

        when: 'the first generation listens on a port in use'
        Undertow failed = retained.serve(Undertow.builder().addHttpListener(busy.localPort, "localhost"),
            new RetainedUndertowServer.Served(SERVED, null), "exposed []")
        retained.start()

        then:
        thrown(RuntimeException)
        !retained.holds(failed)

        when: 'the next generation, with the same signature, listens on a free one'
        Undertow next = retained.serve(Undertow.builder().addHttpListener(port, "localhost"),
            new RetainedUndertowServer.Served(SERVED, null), "exposed []")
        retained.start()

        then:
        !next.is(failed)
        retained.listening(next)
        new URL("http://localhost:$port/").text == "served"

        cleanup:
        retained.close()
        busy.close()
    }
}
