import { Property } from "java:io.micronaut.context.annotation";
import { HttpClient } from "java:io.micronaut.http.client";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "MyFilterFactoryTest" })
@Property({ name: "my.filter.mapping", value: "/mapped-filter/*" })
@MicronautTest
export class MyFilterFactoryTest {

    @Client("/") @Inject private readonly client!: HttpClient;

    @Test
    async theFilterRunsForItsMappings(): Promise<void> {
        Assertions.assertEquals("true", await this.client.retrieve("/extra-filter/attribute"));
        Assertions.assertEquals("true", await this.client.retrieve("/mapped-filter/attribute"));
    }

    @Test
    async theFilterDoesNotRunForOtherPaths(): Promise<void> {
        Assertions.assertEquals("null", await this.client.retrieve("/unfiltered/attribute"));
    }

    @Test
    async theFilterRunsForManyRequestsAtOnce(): Promise<void> {
        const answers = await Promise.all(Array.from({ length: 50 }, () => this.client.retrieve("/extra-filter/attribute")));
        Assertions.assertEquals(50, answers.filter(answer => answer === "true").length);
    }
}
