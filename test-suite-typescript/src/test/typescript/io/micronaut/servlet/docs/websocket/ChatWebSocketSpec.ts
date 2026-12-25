import { Property } from "java:io.micronaut.context.annotation";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { WebSocketClient } from "java:io.micronaut.websocket";
import { Inject } from "java:jakarta.inject";
import { AfterEach, Test } from "java:org.junit.jupiter.api";
import { ChatClientWebSocket } from "./ChatClientWebSocket";
import { received } from "./received";

@Property({ name: "spec.name", value: "ChatWebSocketSpec" })
@MicronautTest
export class ChatWebSocketSpec {

    @Client("/") @Inject private readonly wsClient!: WebSocketClient;

    private readonly clients: ChatClientWebSocket[] = [];

    @AfterEach
    closeClients(): void {
        this.clients.splice(0).forEach(client => client.close());
    }

    @Test
    async theEndpointBroadcastsToTheOtherMembersOfATopic(): Promise<void> {
        const fred = await this.connect("football", "fred");
        const jane = await this.connect("tennis", "jane");
        const bob = await this.connect("football", "bob");
        await received(fred, "[bob] Joined!");

        fred.send("Hello bob!");
        await received(bob, "[fred] Hello bob!");

        bob.close();
        await received(fred, "[bob] Joined!", "[bob] Disconnected!");
        // another topic
        await received(jane);
    }

    private async connect(topic: string, username: string): Promise<ChatClientWebSocket> {
        for await (const client of this.wsClient.connect(ChatClientWebSocket, `/ws/chat/${topic}/${username}`)) {
            this.clients.push(client);
            return client;
        }
        throw new Error("not connected");
    }
}
