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
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A collection of the body of a multipart form on the JDK server, which does not parse multipart bodies itself:
 * the text parts are decoded from the buffered body, within the limits of the multipart form.
 */
@Property(name = "spec.name", value = "MultipartBodyCollectionTest")
@Property(name = "micronaut.server.multipart.max-file-size", value = "100")
@Property(name = "micronaut.security.enabled", value = "false")
@MicronautTest
class MultipartBodyCollectionTest {

    @Inject
    EmbeddedServer embeddedServer;

    @Test
    void theTextPartsAreBound() throws Exception {
        HttpResponse<String> response = send("--XYZ\r\nContent-Disposition: form-data; name=\"tag\"\r\n\r\none\r\n"
            + "--XYZ\r\nContent-Disposition: form-data; name=\"tag\"\r\n\r\ntwo\r\n--XYZ--\r\n");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("[one, two]", response.body());
    }

    @Test
    void aFilePartOverTheMaximumFileSizeIsRefused() throws Exception {
        HttpResponse<String> response = send("--XYZ\r\nContent-Disposition: form-data; name=\"tag\"\r\n\r\none\r\n"
            + "--XYZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n\r\n" + "x".repeat(1000)
            + "\r\n--XYZ--\r\n");
        assertEquals(413, response.statusCode(), response.body());
    }

    private HttpResponse<String> send(String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(embeddedServer.getURI().resolve("/multipart-tags"))
            .header("Content-Type", "multipart/form-data; boundary=XYZ")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    @Requires(property = "spec.name", value = "MultipartBodyCollectionTest")
    @Controller("/multipart-tags")
    static class TagsController {
        @Post
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        String tags(@Body("tag") List<String> tag) {
            return tag.toString();
        }
    }
}
