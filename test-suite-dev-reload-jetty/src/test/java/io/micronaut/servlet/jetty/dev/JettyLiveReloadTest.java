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
package io.micronaut.servlet.jetty.dev;

import io.micronaut.dev.livereload.LiveReloadServer;
import io.micronaut.dev.tck.ReloadHarness;
import io.micronaut.servlet.jetty.JettyServer;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The LiveReload script in the HTML pages of a Jetty application in development mode: a page a plain servlet writes
 * gets it as a Micronaut page does, a Micronaut page and a static page get it once, anything else is left alone.
 */
class JettyLiveReloadTest {

    @TempDir
    Path project;

    @Test
    void htmlPagesGetTheScriptOnceAndOtherResponsesAreUntouched() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = JettyApp.properties(harness, Map.of(
                "micronaut.router.static-resources.site.paths", "classpath:site",
                "micronaut.router.static-resources.site.mapping", "/site/**"
            ));
            harness.manifest("micronaut.dev.livereload.port", "0");
            JettyApp.liveReloadSources(harness);
            harness.start();
            int liveReloadPort = harness.runtime().liveReload().map(LiveReloadServer::port).orElseThrow();
            String expected = JettyApp.PAGE.replace("</body>", io.micronaut.dev.livereload.LiveReloadScript.tag(liveReloadPort) + "</body>");
            HttpClient client = HttpClient.newHttpClient();

            for (String path : new String[] {"/plain-writer", "/plain-stream", "/page", "/site/index.html"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(200, response.statusCode(), path);
                assertEquals(expected, new String(response.body(), StandardCharsets.UTF_8), path);
                // the length served is that of the page with the script
                response.headers().firstValue("content-length").ifPresent(length ->
                    assertEquals(response.body().length, Integer.parseInt(length), path));
            }
            // the length the servlet sets is served, counting the script
            assertEquals(String.valueOf(expected.getBytes(StandardCharsets.UTF_8).length),
                get(client, port, "/plain-stream").headers().firstValue("content-length").orElse(null));

            for (String path : new String[] {"/plain-json", "/site/notes.txt"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(200, response.statusCode(), path);
                String body = new String(response.body(), StandardCharsets.UTF_8);
                assertFalse(body.contains("livereload.js"), path + ": " + body);
                assertEquals(JettyApp.NOT_HTML, body, path);
            }

            // a page flushed before its closing body tag is streamed: it goes out as written
            HttpResponse<byte[]> streamed = get(client, port, "/plain-streamed");
            assertEquals(JettyApp.PAGE, new String(streamed.body(), StandardCharsets.UTF_8));

            // a policy set after the page was written, a partial response and an asynchronous request the servlet
            // dispatches: sent as written
            for (String path : new String[] {"/plain-late-csp", "/plain-partial", "/plain-async-dispatch"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(JettyApp.PAGE, new String(response.body(), StandardCharsets.UTF_8), path);
            }
        }
    }

    @Test
    void htmlPagesJettyServesItselfGetTheScript() throws Exception {
        // Jetty serves no file through a symbolic link, such as /var on macOS, where the temporary directory is
        try (ReloadHarness harness = ReloadHarness.inDirectory(project.toRealPath())) {
            int port = JettyApp.properties(harness, Map.of(
                "micronaut.server.jetty.native-static-resources", "true",
                "micronaut.router.static-resources.site.paths", "classpath:site",
                "micronaut.router.static-resources.site.mapping", "/site/**"
            ));
            harness.manifest("micronaut.dev.livereload.port", "0");
            JettyApp.liveReloadSources(harness);
            // past the 8 MiB a page is held back for
            String large = "<html><body>" + "a".repeat(8 * 1024 * 1024) + "</body></html>";
            harness.resource("site/large.html", large);
            harness.start();
            int liveReloadPort = harness.runtime().liveReload().map(LiveReloadServer::port).orElseThrow();
            String expected = JettyApp.PAGE.replace("</body>", io.micronaut.dev.livereload.LiveReloadScript.tag(liveReloadPort) + "</body>");
            HttpClient client = HttpClient.newHttpClient();

            // a page too large to hold back is sent as Jetty writes it, what was held first
            HttpResponse<byte[]> largePage = get(client, port, "/site/large.html");
            assertEquals(200, largePage.statusCode());
            assertEquals(large, new String(largePage.body(), StandardCharsets.UTF_8));

            HttpResponse<byte[]> page = get(client, port, "/site/index.html");
            assertEquals(200, page.statusCode());
            assertEquals(expected, new String(page.body(), StandardCharsets.UTF_8));
            assertEquals(page.body().length, Integer.parseInt(page.headers().firstValue("content-length").orElseThrow()));
            // served by Jetty, not by Micronaut's static resources behind the servlet
            assertTrue(page.headers().firstValue("last-modified").isPresent(), page.headers().map().toString());

            HttpResponse<byte[]> text = get(client, port, "/site/notes.txt");
            assertEquals(JettyApp.NOT_HTML, new String(text.body(), StandardCharsets.UTF_8));

            // the LiveReload listens on the Jetty server, as an application customizer would, but changes only what the
            // kept server takes from a generation: the server is kept across a restart, and its pages still get the script
            Server server = harness.context().getBean(JettyServer.class).getServer();
            harness.source("example.HelloController", JettyApp.CONTROLLER.formatted("second"));
            harness.reload();
            assertSame(server, harness.context().getBean(JettyServer.class).getServer(), "the server is kept");
            int nextLiveReloadPort = harness.runtime().liveReload().map(LiveReloadServer::port).orElseThrow();
            String next = JettyApp.PAGE.replace("</body>", io.micronaut.dev.livereload.LiveReloadScript.tag(nextLiveReloadPort) + "</body>");
            assertEquals(next, new String(get(client, port, "/site/index.html").body(), StandardCharsets.UTF_8));
        }
    }

    private static HttpResponse<byte[]> get(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
