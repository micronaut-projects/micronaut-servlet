// tag::imports[]
import { Readable, Writable } from "java:io.micronaut.core.io";
import { BufferedReader, Writer } from "java:java.io";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";
import { HttpHeaders, HttpStatus, MediaType } from "java:io.micronaut.http";
import { Body, Controller, Get, Part, Post } from "java:io.micronaut.http.annotation";
import { CompletedPart } from "java:io.micronaut.http.multipart";
import { HttpServletRequest, HttpServletResponse, Part as ServletPart } from "java:jakarta.servlet.http";
import type { bytes } from "micronaut";
import { Person } from "./Person";

// tag::writable[]
export class Greeting implements Writable.Required {

    constructor(private readonly name: Readable) {
    }

    writeTo(out: Writer): void {
        const reader = new BufferedReader(this.name.asReader());
        try {
            out.append("Hello ").append(reader.readLine());
        } finally {
            reader.close();
        }
    }
}

// end::writable[]

@Requires({ property: "spec.name", value: "DocsControllerTest" })
@Controller("/docs")
export class DocsController {

    // tag::reqrep[]
    @Get("/hello")
    process(
        request: HttpServletRequest, // <1>
        response: HttpServletResponse // <2>
    ): void {
        response.addHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN);
        response.setStatus(HttpStatus.ACCEPTED.getCode());
        const writer = response.getWriter();
        try {
            writer.append("Hello ").append(request.getParameter("name"));
            writer.flush();
        } finally {
            writer.close();
        }
    }
    // end::reqrep[]

    // tag::writable[]
    @Post({ value: "/writable", processes: "text/plain" })
    readAndWrite(@Body readable: Readable): Writable.Required {
        return new Greeting(readable);
    }
    // end::writable[]

    // tag::multipart[]
    @Post({ value: "/multipart", consumes: MediaType.MULTIPART_FORM_DATA, produces: "text/plain" })
    multipart(
        attribute: string, // <1>
        @Part("one") person: Person, // <2>
        @Part("two") text: string, // <3>
        @Part("three") data: bytes, // <4>
        @Part("four") raw: ServletPart, // <5>
        @Part("five") part: CompletedPart // <6>
    ): string {
        return "Ok";
    }
    // end::multipart[]
}
