import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Undertow } from "java:io.undertow";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "UndertowServerCustomizerTest" })
// Jetty runs the other tests
@Property({ name: "micronaut.server.jetty.enabled", value: "false" })
@Property({ name: "micronaut.server.undertow.enabled", value: "true" })
@MicronautTest
export class UndertowServerCustomizerTest {

    @Inject private readonly server!: Undertow;

    @Test
    theListenerCustomizesTheServer(): void {
        Assertions.assertEquals(2, this.server.getWorker().getIoThreadCount());
    }
}
