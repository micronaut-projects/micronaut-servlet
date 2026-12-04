/*
 * Copyright 2017-2026 original authors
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
package io.micronaut.servlet.http.server.jdk;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.ssl.KeyExchangeGroups;
import io.micronaut.http.ssl.SslConfigurationException;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.security.annotation.Secured;
import io.micronaut.security.rules.SecurityRule;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * The HTTPS server negotiates only the configured TLS key exchange groups.
 */
class HttpsKeyExchangeGroupsTest {

    private static final String SPEC_NAME = "HttpsKeyExchangeGroupsTest";
    private static final String KEY_STORE = "jdk-server-test.p12";
    private static final String PASSWORD = "changeit";
    private static final String MLKEM = "X25519MLKEM768";
    private static final List<String> TLS13 = List.of("TLSv1.3");

    static Stream<Object[]> handshakes() {
        return Stream.of(
            row(Map.of(), List.of("x25519"), TLS13, true),
            row(Map.of("key-exchange-groups", List.of(MLKEM)), List.of(MLKEM), TLS13, true),
            row(Map.of("key-exchange-groups", List.of(MLKEM)), List.of("x25519", "secp256r1"), TLS13, false),
            row(Map.of("key-exchange-groups", List.of("x25519mlkem768")), List.of(MLKEM), TLS13, true),
            row(Map.of("key-exchange-groups", List.of("x25519mlkem768")), List.of("x25519"), TLS13, false),
            row(Map.of("key-exchange-groups", List.of("x25519")), List.of("x25519"), TLS13, true),
            row(Map.of("key-exchange-groups", List.of("x25519")), List.of(MLKEM), TLS13, false),
            row(Map.of("pqc-policy", "strict"), List.of(MLKEM), TLS13, true),
            row(Map.of("pqc-policy", "strict"), List.of("x25519", "secp256r1"), TLS13, false),
            row(Map.of("pqc-policy", "strict"), null, List.of("TLSv1.2"), false),
            row(Map.of("pqc-policy", "relaxed"), List.of(MLKEM), TLS13, true),
            row(Map.of("pqc-policy", "relaxed"), List.of("x25519"), TLS13, true),
            // secp521r1 is enabled by default, but not by the relaxed policy
            row(Map.of("pqc-policy", "relaxed"), List.of("secp521r1"), TLS13, false),
            row(Map.of("server.pqc-policy", "strict"), List.of(MLKEM), TLS13, true),
            row(Map.of("server.pqc-policy", "strict"), List.of("x25519"), TLS13, false),
            row(Map.of("server.pqc-policy", "strict"), null, List.of("TLSv1.2"), false),
            row(Map.of("server.key-exchange-groups", List.of("x25519")), List.of(MLKEM), TLS13, false),
            row(Map.of("pqc-policy", "strict", "server.pqc-policy", "relaxed"), List.of("x25519"), TLS13, true)
        );
    }

    private static Object[] row(Object... values) {
        return values;
    }

    @TestFactory
    @SuppressWarnings("unchecked")
    Stream<DynamicTest> handshake() {
        assumePostQuantumSupported();
        return handshakes().map(row -> dynamicTest(Arrays.toString(row), () -> {
            try (ApplicationContext context = context((Map<String, Object>) row[0])) {
                EmbeddedServer server = context.getBean(EmbeddedServer.class).start();
                try {
                    assertEquals(row[3], connects(server, (List<String>) row[1], (List<String>) row[2]));
                } finally {
                    server.stop();
                }
            }
        }));
    }

    static Stream<Map<String, Object>> invalid() {
        return Stream.of(
            Map.of("key-exchange-groups", List.of("no-such-group")),
            Map.of("key-exchange-groups", List.of("x25519:secp256r1")),
            Map.of("pqc-policy", "relaxed", "key-exchange-groups", List.of("x25519")),
            Map.of("pqc-policy", "strict", "key-exchange-groups", List.of(MLKEM, "x25519")),
            Map.of("pqc-policy", "strict", "protocols", List.of("TLSv1.2", "TLSv1.3")),
            Map.of("pqc-policy", "strict", "protocols", List.of("tlsv1.3")),
            Map.of("pqc-policy", "relaxed", "protocols", List.of("TLSv1.3", "TLSv1.4")),
            Map.of("server.pqc-policy", "strict", "server.protocols", List.of("TLSv1.2", "TLSv1.3")),
            // the server enables the default protocols of its context, which are TLS 1.2 only for TLSv1.2
            Map.of("pqc-policy", "relaxed", "protocol", "TLSv1.2")
        );
    }

    @TestFactory
    Stream<DynamicTest> startupFails() {
        assumePostQuantumSupported();
        return invalid().map(ssl -> dynamicTest(ssl.toString(), () -> {
            try (ApplicationContext context = context(ssl)) {
                Exception e = assertThrows(Exception.class, () -> context.getBean(EmbeddedServer.class).start());
                boolean found = false;
                for (Throwable t = e; t != null; t = t.getCause()) {
                    found |= t instanceof SslConfigurationException;
                }
                assertTrue(found, () -> "expected an SslConfigurationException, got " + e);
            }
        }));
    }

    private static void assumePostQuantumSupported() {
        // the JDK supports X25519MLKEM768 from JDK 25.0.5 (and 26) on
        assumeTrue(KeyExchangeGroups.jdkSupport(null).test(KeyExchangeGroups.X25519_MLKEM768), "the JDK does not support " + MLKEM);
    }

    /**
     * A started context, settings are under micronaut.ssl, or under micronaut.server.ssl for keys starting with
     * "server.".
     */
    private static ApplicationContext context(Map<String, Object> ssl) {
        Map<String, Object> config = new HashMap<>(Map.of(
            "spec.name", SPEC_NAME,
            "micronaut.ssl.enabled", "true",
            "micronaut.server.ssl.build-self-signed", "false",
            "micronaut.ssl.key-store.path", "classpath:" + KEY_STORE,
            "micronaut.ssl.key-store.type", "PKCS12",
            "micronaut.ssl.key-store.password", PASSWORD
        ));
        ssl.forEach((k, v) -> config.put(k.startsWith("server.") ? "micronaut.server.ssl." + k.substring("server.".length()) : "micronaut.ssl." + k, v));
        return ApplicationContext.builder().properties(config).start();
    }

    private static boolean connects(EmbeddedServer server, List<String> groups, List<String> protocols) throws Exception {
        try (SSLSocket socket = (SSLSocket) trustingTheServer().getSocketFactory().createSocket("localhost", server.getPort())) {
            socket.setSoTimeout(10_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(protocols.toArray(String[]::new));
            if (groups != null) {
                parameters.setNamedGroups(groups.toArray(String[]::new));
            }
            socket.setSSLParameters(parameters);
            try {
                socket.startHandshake();
            } catch (SSLException e) {
                return false;
            }
            OutputStream out = socket.getOutputStream();
            out.write("GET /key-exchange-groups HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            return true;
        }
    }

    private static SSLContext trustingTheServer() throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = HttpsKeyExchangeGroupsTest.class.getClassLoader().getResourceAsStream(KEY_STORE)) {
            trustStore.load(in, PASSWORD.toCharArray());
        }
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagers.getTrustManagers(), null);
        return context;
    }

    @Requires(property = "spec.name", value = SPEC_NAME)
    @Controller("/key-exchange-groups")
    @Secured(SecurityRule.IS_ANONYMOUS)
    static class TestController {

        @Get
        String index() {
            return "ok";
        }
    }
}
