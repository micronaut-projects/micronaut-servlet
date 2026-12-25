import { Property } from "java:io.micronaut.context.annotation";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { WebSocketClient } from "java:io.micronaut.websocket";
import { Inject } from "java:jakarta.inject";
import { AfterEach, Test } from "java:org.junit.jupiter.api";
import { received } from "../received";
import { EchoClient } from "./EchoClient";

@Property({ name: "spec.name", value: "EchoEndpointSpec" })
@MicronautTest
export class EchoEndpointSpec {

    @Client("/") @Inject private readonly wsClient!: WebSocketClient;

    private readonly clients: EchoClient[] = [];

    @AfterEach
    closeClients(): void {
        this.clients.splice(0).forEach(client => client.close());
    }

    @Test
    async itGreetsOnOpenAndEchoesWhatItsHandlerReturns(): Promise<void> {
        const client = await this.connect("lobby");
        await received(client, "Welcome to lobby");
        client.send("Hello!");
        await received(client, "Welcome to lobby", "[lobby] Hello!");
    }

    @Test
    async everyConnectionHasItsOwnRoom(): Promise<void> {
        const rooms = Array.from({ length: 10 }, (_, i) => `room${i}`);
        const connections = rooms.map(room => this.connect(room));
        // when one fails, closeClients() must still see all the others
        await Promise.allSettled(connections);
        const clients = await Promise.all(connections);
        for (let round = 0; round < 3; round++) {
            clients.forEach(client => client.send(`Hello ${round}!`));
            await new Promise(resolve => setTimeout(resolve, 50));
        }
        for (const [i, client] of clients.entries()) {
            await received(client, `Welcome to ${rooms[i]}`, ...[0, 1, 2].map(round => `[${rooms[i]}] Hello ${round}!`));
        }
    }

    private async connect(room: string): Promise<EchoClient> {
        for await (const client of this.wsClient.connect(EchoClient, `/ws/echo/${room}`)) {
            this.clients.push(client);
            return client;
        }
        throw new Error("not connected");
    }
}
