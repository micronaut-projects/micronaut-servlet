import { Property } from "java:io.micronaut.context.annotation";
import { HttpRequest, HttpStatus, MediaType } from "java:io.micronaut.http";
import { HttpClient } from "java:io.micronaut.http.client";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MultipartBody } from "java:io.micronaut.http.client.multipart";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { String as JavaString } from "java:java.lang";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "DocsControllerTest" })
@MicronautTest
export class DocsControllerTest {

    @Client("/") @Inject private readonly client!: HttpClient;

    @Test
    async theServletRequestAndResponseCanBeInjected(): Promise<void> {
        const response = (await this.client.exchange(HttpRequest.GET("/docs/hello?name=Fred"), JavaString))!;
        Assertions.assertEquals(HttpStatus.ACCEPTED, response.status());
        Assertions.assertEquals("Hello Fred", response.body());
    }

    @Test
    async readableAndWritableSimplifyIo(): Promise<void> {
        const request = HttpRequest.POST("/docs/writable", "Fred").contentType(MediaType.TEXT_PLAIN);
        Assertions.assertEquals("Hello Fred", await this.client.retrieve(request));
    }

    @Test
    async partsCanBeInjectedWithPart(): Promise<void> {
        const utf8 = new TextEncoder();
        const body = MultipartBody.builder()
            .addPart("attribute", "value")
            .addPart("one", "one.json", MediaType.APPLICATION_JSON_TYPE, utf8.encode('{"name":"Fred","age":20}'))
            .addPart("two", "two.txt", MediaType.TEXT_PLAIN_TYPE, utf8.encode("text"))
            .addPart("three", "three.bin", MediaType.APPLICATION_OCTET_STREAM_TYPE, new Uint8Array([1, 2, 3]))
            .addPart("four", "four.txt", MediaType.TEXT_PLAIN_TYPE, utf8.encode("raw"))
            .addPart("five", "five.txt", MediaType.TEXT_PLAIN_TYPE, utf8.encode("part"))
            .build();
        const request = HttpRequest.POST("/docs/multipart", body).contentType(MediaType.MULTIPART_FORM_DATA_TYPE);
        Assertions.assertEquals("Ok", await this.client.retrieve(request));
    }
}
