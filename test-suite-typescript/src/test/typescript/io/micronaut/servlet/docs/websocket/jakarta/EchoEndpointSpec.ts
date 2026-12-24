import { Property } from "java:io.micronaut.context.annotation";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { WebSocketClient } from "java:io.micronaut.websocket";
import { Inject } from "java:jakarta.inject";
import { Test } from "java:org.junit.jupiter.api";
import { received } from "../received";
import { EchoClient } from "./EchoClient";

@Property({ name: "spec.name", value: "EchoEndpointSpec" })
@MicronautTest
export class EchoEndpointSpec {

    @Client("/") @Inject private readonly wsClient!: WebSocketClient;

    @Test
    async itGreetsOnOpenAndEchoesWhatItsHandlerReturns(): Promise<void> {
        const client = await this.connect("lobby");
        await received(client, "Welcome to lobby");
        client.send("Hello!");
        await received(client, "Welcome to lobby", "[lobby] Hello!");
        client.close();
    }

    @Test
    async everyConnectionHasItsOwnRoom(): Promise<void> {
        const rooms = Array.from({ length: 10 }, (_, i) => `room${i}`);
        const clients = await Promise.all(rooms.map(room => this.connect(room)));
        for (let round = 0; round < 3; round++) {
            clients.forEach(client => client.send(`Hello ${round}!`));
            await new Promise(resolve => setTimeout(resolve, 50));
        }
        for (const [i, client] of clients.entries()) {
            await received(client, `Welcome to ${rooms[i]}`, ...[0, 1, 2].map(round => `[${rooms[i]}] Hello ${round}!`));
            client.close();
        }
    }

    private async connect(room: string): Promise<EchoClient> {
        for await (const client of this.wsClient.connect(EchoClient, `/ws/echo/${room}`)) {
            return client;
        }
        throw new Error("not connected");
    }
}
