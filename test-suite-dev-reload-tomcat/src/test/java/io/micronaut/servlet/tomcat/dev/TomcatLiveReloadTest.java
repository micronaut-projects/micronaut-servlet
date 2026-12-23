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
package io.micronaut.servlet.tomcat.dev;

import io.micronaut.dev.livereload.LiveReloadServer;
import io.micronaut.dev.tck.ReloadHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The LiveReload script in the HTML pages of a Tomcat application in development mode: a page a plain servlet writes
 * gets it as a Micronaut page does, a Micronaut page and a static page get it once, anything else is left alone.
 */
class TomcatLiveReloadTest {

    @TempDir
    Path project;

    private static final String MORE_SERVLETS = """
        package example;

        import jakarta.servlet.AsyncContext;
        import jakarta.servlet.AsyncEvent;
        import jakarta.servlet.AsyncListener;
        import jakarta.servlet.DispatcherType;
        import jakarta.servlet.ServletException;
        import jakarta.servlet.ServletOutputStream;
        import jakarta.servlet.WriteListener;
        import jakarta.servlet.annotation.WebServlet;
        import jakarta.servlet.http.HttpServlet;
        import jakarta.servlet.http.HttpServletRequest;
        import jakarta.servlet.http.HttpServletResponse;
        import java.io.ByteArrayOutputStream;
        import java.io.IOException;
        import java.io.PrintWriter;
        import java.io.UncheckedIOException;
        import java.nio.charset.StandardCharsets;
        import java.util.zip.GZIPOutputStream;

        public final class MoreLiveReloadServlets {

            static final String PAGE = "%s";
            static final String HTML = "text/html;charset=UTF-8";

            public static class Quiet implements AsyncListener {
                @Override
                public void onComplete(AsyncEvent event) {
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                }

                @Override
                public void onError(AsyncEvent event) {
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                }
            }

            @WebServlet(value = "/more-async-complete", asyncSupported = true)
            public static class AsyncComplete extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws ServletException {
                    AsyncContext context = req.startAsync();
                    context.setTimeout(20000);
                    context.addListener(context.createListener(Quiet.class), req, res);
                    res.setHeader("X-Facts", (req.getAsyncContext() == context) + "," + (context.getRequest() == req)
                        + "," + (context.getResponse() == res) + "," + context.getTimeout()
                        + "," + context.hasOriginalRequestAndResponse());
                    context.start(() -> {
                        try {
                            res.setContentType(HTML);
                            res.getWriter().write(PAGE);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                        context.complete();
                    });
                }
            }

            @WebServlet(value = "/more-async-timeout", asyncSupported = true)
            public static class AsyncTimeout extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    res.getWriter().write(PAGE);
                    AsyncContext context = req.startAsync();
                    context.setTimeout(200);
                    context.addListener(new Quiet() {
                        @Override
                        public void onTimeout(AsyncEvent event) {
                            event.getAsyncContext().complete();
                        }
                    });
                }
            }

            @WebServlet(value = "/more-async-redispatch", asyncSupported = true)
            public static class AsyncRedispatch extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    if (req.getDispatcherType() == DispatcherType.ASYNC) {
                        AsyncContext again = req.startAsync();
                        res.getWriter().write(PAGE);
                        again.complete();
                        return;
                    }
                    res.setContentType(HTML);
                    req.startAsync().dispatch();
                }
            }

            @WebServlet(value = "/more-async-context-dispatch", asyncSupported = true)
            public static class AsyncContextDispatch extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    res.getWriter().write(PAGE.substring(0, 10));
                    req.startAsync().dispatch(getServletContext(), "/plain-async-rest");
                }
            }

            @WebServlet("/more-error")
            public static class Error extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    res.getWriter().write(PAGE);
                    String kind = req.getParameter("kind");
                    if ("message".equals(kind)) {
                        res.sendError(410, "gone");
                    } else if ("redirect".equals(kind)) {
                        res.sendRedirect("/plain-writer");
                    } else if ("redirect-keep".equals(kind)) {
                        res.sendRedirect("/plain-writer", false);
                    } else if ("redirect-keep-large".equals(kind)) {
                        // past the container's buffer, within the 8 MiB a page is held back for
                        res.getWriter().write("<!--" + "x".repeat(65536) + "-->");
                        res.sendRedirect("/plain-writer", false);
                    } else {
                        res.sendError(410);
                    }
                }
            }

            @WebServlet("/more-reset")
            public static class Reset extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    if (req.getParameter("switch") != null) {
                        // the writer before the reset, the stream after it
                        res.getWriter().write("junk");
                        res.reset();
                        res.setContentType(HTML);
                        res.getOutputStream().write(PAGE.getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    res.getOutputStream().write("junk".getBytes(StandardCharsets.UTF_8));
                    if (req.getParameter("buffer") != null) {
                        res.resetBuffer();
                    } else {
                        res.setContentLength(4);
                        res.reset();
                        res.setContentType(HTML);
                    }
                    res.getOutputStream().write(PAGE.getBytes(StandardCharsets.UTF_8));
                }
            }

            @WebServlet("/more-headers")
            public static class Headers extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    byte[] page = PAGE.getBytes(StandardCharsets.UTF_8);
                    StringBuilder checks = new StringBuilder();
                    res.setHeader("Content-Length", "not a number");
                    checks.append(res.containsHeader("Content-Length")).append(',');
                    res.addHeader("Content-Length", " " + page.length + " ");
                    checks.append(res.getHeader("Content-Length")).append(',');
                    res.setHeader("Content-Length", null);
                    checks.append(res.getHeader("Content-Length")).append(',');
                    res.addIntHeader("Content-Length", 3);
                    res.setIntHeader("Content-Length", page.length);
                    checks.append(res.containsHeader("Content-Length")).append(',');
                    res.addHeader("X-Added", "a");
                    res.setIntHeader("X-Int", 1);
                    res.addIntHeader("X-Int", 2);
                    checks.append(res.containsHeader("X-Added")).append(',').append(res.getHeader("X-Added"));
                    res.setHeader("X-Checks", checks.toString());
                    res.getOutputStream().write(page);
                }
            }

            @WebServlet("/more-json")
            public static class Json extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    byte[] json = "{}".getBytes(StandardCharsets.UTF_8);
                    res.setContentType("application/json");
                    ServletOutputStream out = res.getOutputStream();
                    res.setContentLength(json.length);
                    out.write(json);
                }
            }

            @WebServlet("/more-writer")
            public static class Writer extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    PrintWriter writer = res.getWriter();
                    String misuse = "writer=" + (res.getWriter() == writer);
                    try {
                        res.getOutputStream();
                        misuse += ",stream=allowed";
                    } catch (IllegalStateException e) {
                        misuse += ",stream=refused";
                    }
                    res.setHeader("X-Misuse", misuse);
                    int body = PAGE.indexOf("<p>");
                    writer.write(PAGE.substring(0, body));
                    writer.write("");
                    String face = new String(Character.toChars(0x1F600));
                    writer.write(face.charAt(0));
                    writer.write(face.charAt(1));
                    writer.write(PAGE.substring(body));
                    writer.close();
                }
            }

            @WebServlet("/more-stream")
            public static class Stream extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType("text/html");
                    ServletOutputStream out = res.getOutputStream();
                    String misuse = "stream=" + (res.getOutputStream() == out);
                    try {
                        res.getWriter();
                        misuse += ",writer=allowed";
                    } catch (IllegalStateException e) {
                        misuse += ",writer=refused";
                    }
                    res.setHeader("X-Misuse", misuse);
                    for (byte b : PAGE.getBytes(StandardCharsets.UTF_8)) {
                        out.write(b);
                    }
                }
            }

            @WebServlet("/more-early-flush")
            public static class EarlyFlush extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    if (req.getParameter("stream") != null) {
                        res.getOutputStream().flush();
                    } else {
                        res.flushBuffer();
                    }
                    res.getOutputStream().write(PAGE.getBytes(StandardCharsets.UTF_8));
                }
            }

            @WebServlet("/more-flush-after-body")
            public static class FlushAfterBody extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    int end = PAGE.indexOf("</body>") + "</body>".length();
                    res.getWriter().write(PAGE.substring(0, end));
                    res.flushBuffer();
                    res.getWriter().write(PAGE.substring(end) + "<!-- written after the flush -->");
                }
            }

            @WebServlet("/more-late-encoding")
            public static class LateEncoding extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    if (req.getParameter("gzip") != null) {
                        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
                        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
                            gzip.write(PAGE.getBytes(StandardCharsets.UTF_8));
                        }
                        res.getOutputStream().write(compressed.toByteArray());
                        res.setHeader("Content-Encoding", "gzip");
                    } else {
                        res.getWriter().write(PAGE);
                        res.setHeader("Content-Encoding", "identity");
                    }
                }
            }

            @WebServlet(value = "/more-non-blocking", asyncSupported = true)
            public static class NonBlocking extends HttpServlet {
                @Override
                protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                    res.setContentType(HTML);
                    AsyncContext context = req.startAsync();
                    ServletOutputStream out = res.getOutputStream();
                    res.setHeader("X-Ready", String.valueOf(out.isReady()));
                    out.setWriteListener(new WriteListener() {
                        private boolean written;

                        @Override
                        public void onWritePossible() throws IOException {
                            if (!written && out.isReady()) {
                                written = true;
                                out.write(PAGE.getBytes(StandardCharsets.UTF_8));
                            }
                            if (written && out.isReady()) {
                                context.complete();
                            }
                        }

                        @Override
                        public void onError(Throwable t) {
                            context.complete();
                        }
                    });
                }
            }
        }
        """;

    @Test
    void htmlPagesGetTheScriptOnceAndOtherResponsesAreUntouched() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of(
                "micronaut.router.static-resources.site.paths", "classpath:site",
                "micronaut.router.static-resources.site.mapping", "/site/**"
            ));
            harness.manifest("micronaut.dev.livereload.port", "0");
            TomcatApp.liveReloadSources(harness);
            harness.start();
            int liveReloadPort = harness.runtime().liveReload().map(LiveReloadServer::port).orElseThrow();
            String expected = TomcatApp.PAGE.replace("</body>", io.micronaut.dev.livereload.LiveReloadScript.tag(liveReloadPort) + "</body>");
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
                assertEquals(TomcatApp.NOT_HTML, body, path);
            }

            // a page flushed before its closing body tag is streamed: it goes out as written
            HttpResponse<byte[]> streamed = get(client, port, "/plain-streamed");
            assertEquals(TomcatApp.PAGE, new String(streamed.body(), StandardCharsets.UTF_8));

            // a page that declares a policy itself would have the script blocked: sent as written
            HttpResponse<byte[]> metaPolicy = get(client, port, "/plain-meta-csp");
            assertEquals(TomcatApp.PAGE.replace("<head>", "<head><meta http-equiv='Content-Security-Policy' content='script-src self'>"),
                new String(metaPolicy.body(), StandardCharsets.UTF_8));

            // a policy set after the page was written, a partial response and an asynchronous request the servlet
            // dispatches: sent as written
            for (String path : new String[] {"/plain-late-csp", "/plain-partial", "/plain-async-dispatch"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(TomcatApp.PAGE, new String(response.body(), StandardCharsets.UTF_8), path);
            }
        }
    }

    @Test
    void theScriptFollowsWhatTheServletDoesWithTheResponse() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            int port = TomcatApp.properties(harness, Map.of());
            harness.manifest("micronaut.dev.livereload.port", "0");
            TomcatApp.liveReloadSources(harness);
            harness.source("example.MoreLiveReloadServlets", MORE_SERVLETS.formatted(TomcatApp.PAGE.replace("\"", "\\\"")));
            harness.start();
            int liveReloadPort = harness.runtime().liveReload().map(LiveReloadServer::port).orElseThrow();
            String tag = io.micronaut.dev.livereload.LiveReloadScript.tag(liveReloadPort);
            String withScript = TomcatApp.PAGE.replace("</body>", tag + "</body>");
            HttpClient client = HttpClient.newHttpClient();

            // completed through its context, from a thread the context started: the page gets the script
            HttpResponse<byte[]> completed = get(client, port, "/more-async-complete");
            assertEquals(withScript, text(completed));
            assertEquals("true,true,true,20000,false", completed.headers().firstValue("X-Facts").orElse(null));

            // the page of a request the container times out, of one dispatched again, or dispatched to another
            // context's path, is sent as written
            for (String path : new String[] {"/more-async-timeout", "/more-async-redispatch", "/more-async-context-dispatch"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(200, response.statusCode(), path);
                assertEquals(TomcatApp.PAGE, text(response), path);
            }

            // an error or a redirect drops the page held back
            for (String path : new String[] {"/more-error", "/more-error?kind=message"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(410, response.statusCode(), path);
                assertFalse(text(response).contains("<p>hi</p>"), path);
                assertFalse(text(response).contains("livereload.js"), path);
            }
            HttpResponse<byte[]> redirect = get(client, port, "/more-error?kind=redirect");
            assertEquals(302, redirect.statusCode());
            assertTrue(redirect.headers().firstValue("Location").orElse("").endsWith("/plain-writer"));
            assertFalse(text(redirect).contains("<p>hi</p>"), text(redirect));
            assertFalse(text(redirect).contains("livereload.js"), text(redirect));
            // a redirect that keeps the buffer sends the page held back, as written
            HttpResponse<byte[]> kept = get(client, port, "/more-error?kind=redirect-keep");
            assertEquals(302, kept.statusCode());
            assertTrue(kept.headers().firstValue("Location").orElse("").endsWith("/plain-writer"));
            assertEquals(TomcatApp.PAGE, text(kept));
            // also when the page is larger than the container's buffer: nothing is sent before the redirect's status
            HttpResponse<byte[]> keptLarge = get(client, port, "/more-error?kind=redirect-keep-large");
            assertEquals(302, keptLarge.statusCode());
            assertTrue(keptLarge.headers().firstValue("Location").orElse("").endsWith("/plain-writer"));
            assertEquals(TomcatApp.PAGE + "<!--" + "x".repeat(65536) + "-->", text(keptLarge));

            // what was written before a reset is dropped, and the page written after it gets the script, also through
            // the stream after the writer
            for (String path : new String[] {"/more-reset", "/more-reset?buffer", "/more-reset?switch"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(withScript, text(response), path);
                assertLength(response, path);
            }

            // the length the servlet sets is held back, and the page served with its length and the script's
            HttpResponse<byte[]> headers = get(client, port, "/more-headers");
            assertEquals(withScript, text(headers));
            assertLength(headers, "/more-headers");
            assertEquals("false," + TomcatApp.PAGE.length() + ",null,true,true,a", headers.headers().firstValue("X-Checks").orElse(null));
            assertEquals("a", headers.headers().firstValue("X-Added").orElse(null));
            assertEquals(List.of("1", "2"), headers.headers().allValues("X-Int"));

            HttpResponse<byte[]> json = get(client, port, "/more-json");
            assertEquals("{}", text(json));
            assertEquals("2", json.headers().firstValue("Content-Length").orElse(null));

            // a writer that encodes a character in two halves, and is closed by the servlet
            String face = new String(Character.toChars(0x1F600));
            HttpResponse<byte[]> writer = get(client, port, "/more-writer");
            assertEquals(withScript.replace("<p>", face + "<p>"), text(writer));
            assertEquals("writer=true,stream=refused", writer.headers().firstValue("X-Misuse").orElse(null));

            // a stream written a byte at a time
            HttpResponse<byte[]> stream = get(client, port, "/more-stream");
            assertEquals(withScript, text(stream));
            assertEquals("stream=true,writer=refused", stream.headers().firstValue("X-Misuse").orElse(null));

            // a response flushed before it is written and one written without blocking are sent as written
            for (String path : new String[] {"/more-early-flush", "/more-early-flush?stream", "/more-non-blocking"}) {
                HttpResponse<byte[]> response = get(client, port, path);
                assertEquals(200, response.statusCode(), path);
                assertEquals(TomcatApp.PAGE, text(response), path);
            }
            assertEquals("true", get(client, port, "/more-non-blocking").headers().firstValue("X-Ready").orElse(null));

            // a page flushed after its closing body tag gets the script, and no length: the servlet may write more
            HttpResponse<byte[]> flushed = get(client, port, "/more-flush-after-body");
            assertEquals(withScript + "<!-- written after the flush -->", text(flushed));
            assertTrue(flushed.headers().firstValue("Content-Length").isEmpty(), "a length was sent");

            // an identity coding set late leaves the page as it is, so it gets the script; a page encoded after all is
            // sent as written
            assertEquals(withScript, text(get(client, port, "/more-late-encoding")));
            HttpResponse<byte[]> gzipped = get(client, port, "/more-late-encoding?gzip");
            assertEquals("gzip", gzipped.headers().firstValue("Content-Encoding").orElse(null));
            try (GZIPInputStream gunzip = new GZIPInputStream(new ByteArrayInputStream(gzipped.body()))) {
                assertEquals(TomcatApp.PAGE, new String(gunzip.readAllBytes(), StandardCharsets.UTF_8));
            }

            // a HEAD request has no body for the script to go in; that the filter leaves its response alone is
            // DevelopmentLiveReloadFilterSpec's to check, since Tomcat drops the body of a HEAD response itself
            HttpResponse<byte[]> head = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/plain-writer"))
                .timeout(Duration.ofSeconds(30)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, head.statusCode());
            assertEquals(0, head.body().length);
        }
    }

    private static String text(HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static void assertLength(HttpResponse<byte[]> response, String path) {
        String length = response.headers().firstValue("content-length").orElse(null);
        assertNotNull(length, path + ": no length");
        assertEquals(response.body().length, Integer.parseInt(length), path);
    }

    private static HttpResponse<byte[]> get(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
