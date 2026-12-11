package io.micronaut.http.poja

import org.opentest4j.TestAbortedException
import spock.lang.Specification

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.IllegalBlockingModeException
import java.nio.channels.Pipe
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files

class InheritedChannelStreamSpec extends Specification {

    void "the input of an inherited socket channel reports the data the client has sent"() {
        given:
        ServerSocketChannel server = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.loopbackAddress, 0))
        Socket client = new Socket(InetAddress.loopbackAddress, server.socket().localPort)
        SocketChannel channel = server.accept()
        client.outputStream.write(new byte[100])
        client.outputStream.flush()

        when:
        InputStream input = PojaHttpServerlessApplication.channelInputStream(channel)
        int available = 0
        for (int i = 0; i < 50 && available == 0; i++) {
            Thread.sleep(20)
            available = input.available()
        }

        then: "so the runtime can discard it before closing the connection"
        available == 100

        cleanup:
        client.close()
        channel.close()
        server.close()
    }

    void "the input of a blocking Unix-domain socket channel reads the data sent by its peer"() {
        given:
        ServerSocketChannel server
        try {
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        } catch (UnsupportedOperationException e) {
            throw new TestAbortedException("Unix-domain sockets are unavailable", e)
        }
        server.bind(null)
        def address = (UnixDomainSocketAddress) server.localAddress
        SocketChannel client = SocketChannel.open(address)
        SocketChannel channel = server.accept()
        Channels.newOutputStream(client).write(42)

        expect:
        PojaHttpServerlessApplication.channelInputStream(channel).read() == 42

        cleanup:
        channel?.close()
        client?.close()
        server?.close()
        if (address != null) {
            Files.deleteIfExists(address.path)
        }
    }

    void "the input of a Unix-domain socket channel reports the data its peer has sent"() {
        given:
        ServerSocketChannel server
        try {
            server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        } catch (UnsupportedOperationException e) {
            throw new TestAbortedException("Unix-domain sockets are unavailable", e)
        }
        server.bind(null)
        def address = (UnixDomainSocketAddress) server.localAddress
        // the socket file goes to jdk.net.unixdomain.tmpdir (/tmp by default); remove it even if cleanup does not run
        address.path.toFile().deleteOnExit()
        SocketChannel client = SocketChannel.open(address)
        SocketChannel channel = server.accept()
        Channels.newOutputStream(client).write(new byte[100])

        when:
        InputStream input = PojaHttpServerlessApplication.channelInputStream(channel)
        int available = 0
        for (int i = 0; i < 50 && available == 0; i++) {
            Thread.sleep(20)
            available = input.available()
        }

        then: "so the runtime can discard it before closing the connection"
        available == 100
        input.read(new byte[100], 0, 100) == 100
        input.available() == 0

        cleanup:
        channel?.close()
        client?.close()
        server?.close()
        if (address != null) {
            Files.deleteIfExists(address.path)
        }
    }

    void "the input of a pipe reads the data written to its sink"() {
        given:
        Pipe pipe = Pipe.open()
        Channels.newOutputStream(pipe.sink()).write(42)

        expect:
        PojaHttpServerlessApplication.channelInputStream(pipe.source()).read() == 42

        cleanup:
        pipe?.source()?.close()
        pipe?.sink()?.close()
    }

    void "a nonblocking TCP channel rejects blocking stream reads"() {
        given:
        ServerSocketChannel server = ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.loopbackAddress, 0))
        SocketChannel client = SocketChannel.open(server.localAddress)
        SocketChannel channel = server.accept()
        channel.configureBlocking(false)
        InputStream input = PojaHttpServerlessApplication.channelInputStream(channel)

        when:
        input.read()

        then:
        thrown(IllegalBlockingModeException)

        cleanup:
        channel?.close()
        client?.close()
        server?.close()
    }
}
