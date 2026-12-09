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

import io.micronaut.context.annotation.Property;
import io.micronaut.context.annotation.Requires;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Status;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.servlet.engine.DefaultServletHttpRequest;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The body a route did not read is drained with blocking reads on the JDK server, after the response is sent and
 * within the drain timeout, also when the client stalls.
 */
@Property(name = "spec.name", value = "UnreadBodyTest")
@Property(name = "micronaut.security.enabled", value = "false")
@MicronautTest
class UnreadBodyTest {

    @Inject
    EmbeddedServer embeddedServer;

    private long previousTimeout;

    @BeforeEach
    void shortTimeout() throws ReflectiveOperationException {
        previousTimeout = (long) drainTimeout().get(null);
        drainTimeout().set(null, 1000L);
    }

    @AfterEach
    void restoreTimeout() throws ReflectiveOperationException {
        drainTimeout().set(null, previousTimeout);
    }

    @Test
    void theResponseIsSentFirstAndAStalledClientIsDisconnectedAfterTheTimeout() throws IOException {
        try (Socket socket = new Socket("127.0.0.1", embeddedServer.getPort())) {
            socket.setSoTimeout(20_000);
            socket.getOutputStream().write(("POST /unread HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\n"
                + "Content-Length: 100\r\n\r\n" + "x".repeat(10)).getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            long start = System.nanoTime();

            String statusLine = readLine(socket.getInputStream());
            long responseMillis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(statusLine.startsWith("HTTP/1.1 204"), statusLine);
            // the response does not wait for the drain
            assertTrue(responseMillis < 900, "response after " + responseMillis + "ms");

            try {
                while (socket.getInputStream().read() != -1) {
                    // the rest of the response
                }
            } catch (SocketException e) {
                // a reset closes it too
            }
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            // closed once the drain timed out, although the read waits for bytes that never come
            assertTrue(elapsedMillis < 9_000, "closed after " + elapsedMillis + "ms");
        }
    }

    private static Field drainTimeout() throws NoSuchFieldException {
        Field field = DefaultServletHttpRequest.class.getDeclaredField("drainTimeoutMillis");
        field.setAccessible(true);
        return field;
    }

    private static String readLine(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = input.read()) != -1 && c != '\n') {
            if (c != '\r') {
                line.append((char) c);
            }
        }
        return line.toString();
    }

    @Requires(property = "spec.name", value = "UnreadBodyTest")
    @Controller("/unread")
    static class UnreadController {
        @Post
        @Consumes(MediaType.TEXT_PLAIN)
        @Status(HttpStatus.NO_CONTENT)
        void ignore() {
            // the body is not read
        }
    }
}
