package io.micronaut.http.poja

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.context.env.Environment
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.poja.apache.ApacheServerlessApplication
import org.opentest4j.TestAbortedException
import spock.lang.Specification
import spock.lang.Timeout

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The runtime serves a connection through the streams it builds for an inherited channel, for TCP and Unix-domain
 * sockets, including the discard of pending input before it closes the connection.
 */
@Timeout(30)
class InheritedChannelServingSpec extends Specification {

    ApplicationContext context
    ApacheServerlessApplication application
    ServerSocketChannel server
    UnixDomainSocketAddress unixAddress
    SocketChannel client
    SocketChannel channel
    Throwable servingFailure
    long servedBytes

    void setup() {
        context = ApplicationContext.run([
            'spec.name'                       : 'InheritedChannelServingSpec',
            'micronaut.server.max-request-size': '1024',
            'poja.apache.discard-timeout'     : '500ms'
        ], Environment.FUNCTION)
        application = context.getBean(ApacheServerlessApplication)
    }

    void cleanup() {
        channel?.close()
        client?.close()
        server?.close()
        if (unixAddress != null) {
            Files.deleteIfExists(unixAddress.path)
        }
        context.close()
    }

    void "a request is served through the stream of a #transport channel"() {
        given:
        connect(transport)

        when:
        String response = exchange("GET /inherited/hello HTTP/1.1\r\nHost: h\r\nConnection: close\r\n\r\n")

        then:
        servingFailure == null
        response.startsWith("HTTP/1.1 200")
        response.endsWith("hello")

        where:
        transport << ['TCP', 'Unix-domain']
    }

    void "the body of a rejected request on a #transport channel is discarded before the connection is closed"() {
        given: "a body larger than the request parser buffers, so part of it is still unread when the server rejects the request"
        connect(transport)
        String request = "POST /inherited/echo HTTP/1.1\r\nHost: h\r\nContent-Type: text/plain\r\nContent-Length: 32768\r\n\r\n" + ("a" * 32768)

        when:
        String response = exchange(request)

        then: "the server reads what the client has sent, so closing the connection does not reset it"
        servingFailure == null
        response.startsWith("HTTP/1.1 413")
        servedBytes == request.length()

        where:
        transport << ['TCP', 'Unix-domain']
    }

    private void connect(String transport) {
        if (transport == 'TCP') {
            server = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.loopbackAddress, 0))
        } else {
            try {
                server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            } catch (UnsupportedOperationException e) {
                throw new TestAbortedException("Unix-domain sockets are unavailable", e)
            }
            server.bind(null)
            unixAddress = (UnixDomainSocketAddress) server.localAddress
            // the socket file goes to jdk.net.unixdomain.tmpdir (/tmp by default); remove it even if cleanup does not run
            unixAddress.path.toFile().deleteOnExit()
        }
        client = SocketChannel.open(server.localAddress)
        channel = server.accept()
        // room for the whole request, so the client can send all of it before the server starts reading: without it
        // the request does not fit, for example in the 8 KiB macOS default for Unix-domain sockets
        client.setOption(StandardSocketOptions.SO_SNDBUF, 256 * 1024)
        channel.setOption(StandardSocketOptions.SO_RCVBUF, 256 * 1024)
    }

    // sends the whole request, serves the connection the way PojaHttpServerlessApplication#start() serves an
    // inherited channel, and reads the response once the server has closed the connection
    private String exchange(String request) {
        byte[] requestBytes = request.getBytes(StandardCharsets.ISO_8859_1)
        OutputStream clientOutput = Channels.newOutputStream(client)
        clientOutput.write(requestBytes)
        clientOutput.flush()
        CountingInputStream input = new CountingInputStream(PojaHttpServerlessApplication.channelInputStream(channel))
        // a completed write can still sit in the client's send buffer: wait until the server side can read all of it,
        // so that what the server reads does not depend on how fast the request arrives
        for (int i = 0; i < 250 && input.available() < requestBytes.length; i++) {
            sleep(20)
        }
        assert input.available() == requestBytes.length
        Thread serving = Thread.start {
            try {
                OutputStream output = Channels.newOutputStream(channel)
                try {
                    application.start(input, output)
                } finally {
                    servedBytes = input.count
                    input.close()
                    output.close()
                }
            } catch (Throwable e) {
                servingFailure = e
            } finally {
                channel.close()
            }
        }
        serving.join(TimeUnit.SECONDS.toMillis(10))
        if (serving.alive) {
            channel.close()
            throw new AssertionError("The connection was not served within 10 seconds")
        }
        // a connection reset fails the test: the client must read the response up to a clean end of stream
        ByteArrayOutputStream received = new ByteArrayOutputStream()
        Channels.newInputStream(client).transferTo(received)
        return received.toString(StandardCharsets.ISO_8859_1)
    }

    private static class CountingInputStream extends FilterInputStream {

        long count

        CountingInputStream(InputStream input) {
            super(input)
        }

        @Override
        int read() throws IOException {
            int b = super.read()
            if (b >= 0) {
                count++
            }
            return b
        }

        @Override
        int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len)
            if (n > 0) {
                count += n
            }
            return n
        }
    }

    @Requires(property = "spec.name", value = "InheritedChannelServingSpec")
    @Controller(value = "/inherited", produces = MediaType.TEXT_PLAIN)
    static class InheritedController {

        @Get("/hello")
        String hello() {
            return "hello"
        }

        @Post(value = "/echo", consumes = MediaType.TEXT_PLAIN)
        String echo(@Body String body) {
            return "echo=" + body
        }
    }
}
