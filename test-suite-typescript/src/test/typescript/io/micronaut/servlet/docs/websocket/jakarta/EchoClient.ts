import { Requires } from "java:io.micronaut.context.annotation";
import { OneObject } from "java:io.micronaut.context.typescript";
import { ClientWebSocket, OnMessage } from "java:io.micronaut.websocket.annotation";
import { AutoCloseable } from "java:java.lang";

@Requires({ property: "spec.name", value: "EchoEndpointSpec" })
@OneObject
@ClientWebSocket("/ws/echo/{room}")
export abstract class EchoClient implements AutoCloseable {

    private readonly replies: string[] = [];

    @OnMessage
    onMessage(message: string): void {
        this.replies.push(message);
    }

    abstract send(message: string): void;

    abstract close(): void;

    getReplies(): string[] {
        return this.replies;
    }
}
