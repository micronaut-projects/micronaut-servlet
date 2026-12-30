import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Server } from "java:org.eclipse.jetty.server";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "JettyServerCustomizerTest" })
@MicronautTest
export class JettyServerCustomizerTest {

    @Inject private readonly server!: Server;

    @Test
    theListenerCustomizesTheServer(): void {
        Assertions.assertEquals(5000, Number(this.server.getStopTimeout()));
    }
}
