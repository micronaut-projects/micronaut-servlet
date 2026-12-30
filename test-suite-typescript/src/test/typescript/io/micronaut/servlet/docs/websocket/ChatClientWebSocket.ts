import { Requires } from "java:io.micronaut.context.annotation";
import { OneObject } from "java:io.micronaut.context.typescript";
import { ClientWebSocket, OnMessage } from "java:io.micronaut.websocket.annotation";
import { AutoCloseable } from "java:java.lang";

@Requires({ property: "spec.name", value: "ChatWebSocketSpec" })
// tag::class[]
@OneObject
@ClientWebSocket("/ws/chat/{topic}/{username}") // <1>
export abstract class ChatClientWebSocket implements AutoCloseable { // <2>

    private readonly replies: string[] = [];

    @OnMessage
    onMessage(message: string): void {
        this.replies.push(message); // <3>
    }

    abstract send(message: string): void; // <4>

    abstract close(): void;

    getReplies(): string[] {
        return this.replies;
    }
}
// end::class[]
