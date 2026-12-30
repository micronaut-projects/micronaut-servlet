import { Property } from "java:io.micronaut.context.annotation";
import { EmbeddedServer } from "java:io.micronaut.runtime.server";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { WebSocketContainer } from "java:jakarta.websocket";
import { URI } from "java:java.net";
import { Assertions, Test } from "java:org.junit.jupiter.api";
import { received } from "../received";
import { EchoClientEndpoint } from "./EchoClientEndpoint";

@Property({ name: "spec.name", value: "EchoClientEndpointSpec" })
@MicronautTest
export class EchoClientEndpointSpec {

    @Inject private readonly server!: EmbeddedServer;

    // tag::connect[]
    @Inject private readonly container!: WebSocketContainer; // <1>

    @Inject private readonly client!: EchoClientEndpoint;

    // end::connect[]
    @Test
    // tag::connect[]
    @ExecuteOn(TaskExecutors.BLOCKING)
    async itConnectsThroughTheInjectedContainer(): Promise<void> {
        const uri = `ws://localhost:${this.server.getPort()}/ws/echo/lobby`;
        const session = this.container.connectToServer(this.client, URI.create(uri)); // <2>
        // end::connect[]
        try {
            Assertions.assertTrue(session.isOpen());

            this.client.send("Hello!");
            await received(this.client, "Welcome to lobby", "[lobby] Hello!");
        } finally {
            session.close();
        }
        // tag::connect[]
    }
    // end::connect[]
}
