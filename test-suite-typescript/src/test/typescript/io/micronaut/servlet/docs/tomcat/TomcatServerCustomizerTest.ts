import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Tomcat } from "java:org.apache.catalina.startup";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "TomcatServerCustomizerTest" })
// Jetty runs the other tests
@Property({ name: "micronaut.server.jetty.enabled", value: "false" })
@Property({ name: "micronaut.server.tomcat.enabled", value: "true" })
@MicronautTest
export class TomcatServerCustomizerTest {

    @Inject private readonly server!: Tomcat;

    @Test
    theListenerCustomizesTheServer(): void {
        Assertions.assertEquals(2, this.server.getServer().getUtilityThreads());
    }
}
