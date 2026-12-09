package io.micronaut.http.poja

import spock.lang.Specification

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files

class UnixDomainChannelStreamSpec extends Specification {

    // https://github.com/micronaut-projects/micronaut-servlet/issues/1194
    void "the input stream reads from a connected blocking Unix-domain socket"() {
        given:
        def directory = Files.createTempDirectory("poja-")
        def socketPath = directory.resolve("socket")
        def address = UnixDomainSocketAddress.of(socketPath)
        def server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(address)
        def client = SocketChannel.open(address)
        def channel = server.accept()
        Channels.newOutputStream(client).write(42)
        client.shutdownOutput()

        when:
        InputStream input = PojaHttpServerlessApplication.channelInputStream(channel)

        then:
        input.read() == 42

        cleanup:
        input?.close()
        channel?.close()
        client?.close()
        server?.close()
        if (socketPath != null) {
            Files.deleteIfExists(socketPath)
        }
        if (directory != null) {
            Files.deleteIfExists(directory)
        }
    }
}
