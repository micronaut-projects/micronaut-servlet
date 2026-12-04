package io.micronaut.servlet.jetty

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.context.env.PropertySource
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.ssl.KeyExchangeGroups
import io.micronaut.http.ssl.SslConfigurationException
import io.micronaut.runtime.context.scope.refresh.RefreshEvent
import io.micronaut.runtime.server.EmbeddedServer
import io.netty.handler.ssl.util.InsecureTrustManagerFactory
import io.netty.handler.ssl.util.SelfSignedCertificate
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.Certificate

/**
 * The server negotiates only the configured TLS key exchange groups. Settings are under
 * {@code micronaut.ssl}, or under {@code micronaut.server.ssl} for keys starting with {@code server.}.
 */
// the JDK supports X25519MLKEM768 from JDK 25.0.5 (and 26) on
@spock.lang.Requires({ KeyExchangeGroups.jdkSupport(null).test(KeyExchangeGroups.X25519_MLKEM768) })
class JettyKeyExchangeGroupsSpec extends Specification {

    private static final String SPEC_NAME = 'JettyKeyExchangeGroupsSpec'
    private static final String MLKEM = 'X25519MLKEM768'

    @Shared
    Path keyStorePath

    @AutoCleanup
    ApplicationContext context

    EmbeddedServer server

    def setupSpec() {
        def certificate = new SelfSignedCertificate()
        keyStorePath = Files.createTempFile("micronaut-test-key-store", ".p12")
        KeyStore ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("key", certificate.key(), "".toCharArray(), new Certificate[]{certificate.cert()})
        try (OutputStream os = Files.newOutputStream(keyStorePath)) {
            ks.store(os, "".toCharArray())
        }
    }

    def cleanup() {
        if (server?.running) {
            server.stop()
        }
    }

    def cleanupSpec() {
        Files.deleteIfExists(keyStorePath)
    }

    @Unroll
    void "server #serverConfig with client groups #clientGroups and protocols #clientProtocols: handshake #expectSuccess"() {
        given:
        start(serverConfig)

        expect:
        connects(clientGroups, clientProtocols) == expectSuccess

        where:
        serverConfig                                                   | clientGroups            | clientProtocols | expectSuccess
        [:]                                                            | ['x25519']              | ['TLSv1.3']     | true
        ['key-exchange-groups': [MLKEM]]                               | [MLKEM]                 | ['TLSv1.3']     | true
        ['key-exchange-groups': [MLKEM]]                               | ['x25519', 'secp256r1'] | ['TLSv1.3']     | false
        ['key-exchange-groups': ['x25519mlkem768']]                    | [MLKEM]                 | ['TLSv1.3']     | true
        ['key-exchange-groups': ['x25519mlkem768']]                    | ['x25519']              | ['TLSv1.3']     | false
        ['key-exchange-groups': ['x25519']]                            | ['x25519']              | ['TLSv1.3']     | true
        ['key-exchange-groups': ['x25519']]                            | [MLKEM]                 | ['TLSv1.3']     | false
        ['pqc-policy': 'strict']                                       | [MLKEM]                 | ['TLSv1.3']     | true
        ['pqc-policy': 'strict']                                       | ['x25519', 'secp256r1'] | ['TLSv1.3']     | false
        ['pqc-policy': 'strict']                                       | null                    | ['TLSv1.2']     | false
        ['pqc-policy': 'relaxed']                                      | [MLKEM]                 | ['TLSv1.3']     | true
        ['pqc-policy': 'relaxed']                                      | ['x25519']              | ['TLSv1.3']     | true
        // secp521r1 is enabled by default, but not by the relaxed policy
        ['pqc-policy': 'relaxed']                                      | ['secp521r1']           | ['TLSv1.3']     | false
        ['server.pqc-policy': 'strict']                                | [MLKEM]                 | ['TLSv1.3']     | true
        ['server.pqc-policy': 'strict']                                | ['x25519']              | ['TLSv1.3']     | false
        ['server.pqc-policy': 'strict']                                | null                    | ['TLSv1.2']     | false
        ['server.key-exchange-groups': ['x25519']]                     | [MLKEM]                 | ['TLSv1.3']     | false
        ['pqc-policy': 'strict', 'server.pqc-policy': 'relaxed']       | ['x25519']              | ['TLSv1.3']     | true
    }

    @Unroll
    void "startup fails for #serverConfig"() {
        when:
        start(serverConfig)

        then:
        def e = thrown(Exception)
        causes(e).any { it instanceof SslConfigurationException }

        where:
        serverConfig << [
            ['key-exchange-groups': ['no-such-group']],
            ['key-exchange-groups': ['x25519:secp256r1']],
            ['pqc-policy': 'relaxed', 'key-exchange-groups': ['x25519']],
            ['pqc-policy': 'strict', 'key-exchange-groups': [MLKEM, 'x25519']],
            ['pqc-policy': 'strict', 'protocols': ['TLSv1.2', 'TLSv1.3']],
            ['pqc-policy': 'strict', 'protocols': ['tlsv1.3']],
            ['pqc-policy': 'relaxed', 'protocols': ['TLSv1.3', 'TLSv1.4']],
            ['server.pqc-policy': 'strict', 'server.protocols': ['TLSv1.2', 'TLSv1.3']],
            // Jetty enables the default protocols of its context, which are TLS 1.2 only for TLSv1.2
            ['pqc-policy': 'relaxed', 'protocol': 'TLSv1.2'],
        ]
    }

    void "an SSL refresh applies new key exchange groups, keeps them when it fails or disables SSL"() {
        given:
        start(['pqc-policy': 'strict'])
        def environment = context.environment

        expect:
        !connects(['x25519'], ['TLSv1.3'])
        connects([MLKEM], ['TLSv1.3'])

        when: 'an invalid policy'
        environment.addPropertySource(PropertySource.of('refresh-1', ['micronaut.server.ssl.pqc-policy': 'relaxed', 'micronaut.server.ssl.key-exchange-groups': ['x25519']], 1000))
        refresh(['micronaut.server.ssl.pqc-policy', 'micronaut.server.ssl.key-exchange-groups'])

        then: 'the strict policy stays'
        !connects(['x25519'], ['TLSv1.3'])
        connects([MLKEM], ['TLSv1.3'])

        when: 'groups that allow x25519'
        environment.addPropertySource(PropertySource.of('refresh-2', ['micronaut.server.ssl.pqc-policy': 'none', 'micronaut.server.ssl.key-exchange-groups': ['x25519']], 2000))
        refresh(['micronaut.server.ssl.pqc-policy', 'micronaut.server.ssl.key-exchange-groups'])

        then:
        connects(['x25519'], ['TLSv1.3'])
        !connects([MLKEM], ['TLSv1.3'])

        when: 'SSL is disabled, which does not stop the HTTPS connector'
        environment.addPropertySource(PropertySource.of('refresh-3', ['micronaut.server.ssl.enabled': false], 3000))
        refresh(['micronaut.server.ssl.enabled'])

        then: 'its groups stay'
        connects(['x25519'], ['TLSv1.3'])
        !connects([MLKEM], ['TLSv1.3'])
    }

    private void refresh(List<String> keys) {
        context.publishEvent(new RefreshEvent(keys.collectEntries { [(it): null] }))
    }

    private void start(Map<String, Object> ssl) {
        Map<String, Object> config = [
            'spec.name'                             : SPEC_NAME,
            'micronaut.ssl.enabled'                 : true,
            'micronaut.server.ssl.build-self-signed': false,
            'micronaut.ssl.key-store.path'          : "file://${keyStorePath}".toString(),
            'micronaut.ssl.key-store.type'          : 'PKCS12',
            'micronaut.ssl.key-store.password'      : '',
            // Jetty requires a client certificate unless told otherwise
            'micronaut.ssl.client-authentication'   : 'want',
        ]
        ssl.each { k, v ->
            config.put(k.startsWith('micronaut.') ? k : k.startsWith('server.') ? "micronaut.server.ssl.${k.substring(7)}".toString() : "micronaut.ssl.$k".toString(), v)
        }
        // closed by the cleanup also when the server fails to start
        context = ApplicationContext.builder().properties(config).build()
        context.start()
        server = context.getBean(EmbeddedServer)
        server.start()
    }

    private boolean connects(List<String> groups, List<String> protocols) {
        SSLContext sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, InsecureTrustManagerFactory.INSTANCE.trustManagers, null)
        try (SSLSocket socket = (SSLSocket) sslContext.socketFactory.createSocket("localhost", server.port)) {
            socket.soTimeout = 10_000
            SSLParameters parameters = socket.SSLParameters
            parameters.protocols = protocols as String[]
            if (groups != null) {
                parameters.namedGroups = groups as String[]
            }
            socket.SSLParameters = parameters
            try {
                socket.startHandshake()
            } catch (SSLException ignored) {
                return false
            }
            socket.outputStream.write("GET /key-exchange-groups HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII))
            socket.outputStream.flush()
            String response = new String(socket.inputStream.readAllBytes(), StandardCharsets.UTF_8)
            assert response.startsWith("HTTP/1.1 200")
            return true
        }
    }

    private static List<Throwable> causes(Throwable e) {
        List<Throwable> causes = []
        while (e != null && !causes.contains(e)) {
            causes << e
            e = e.cause
        }
        return causes
    }

    @Controller
    @Requires(property = "spec.name", value = SPEC_NAME)
    static class TestController {

        @Get('/key-exchange-groups')
        String index() {
            return "ok"
        }
    }
}
