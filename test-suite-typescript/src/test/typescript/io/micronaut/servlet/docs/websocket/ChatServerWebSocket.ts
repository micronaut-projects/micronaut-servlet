// tag::imports[]
import { WebSocketBroadcaster, WebSocketSession } from "java:io.micronaut.websocket";
import { OnClose, OnMessage, OnOpen, ServerWebSocket } from "java:io.micronaut.websocket.annotation";
// end::imports[]

import { Requires } from "java:io.micronaut.context.annotation";
// tag::class[]
import { String as JavaString } from "java:java.lang";

// end::class[]
@Requires({ property: "spec.name", value: "ChatWebSocketSpec" })
// tag::class[]
@ServerWebSocket("/ws/chat/{topic}/{username}") // <1>
export class ChatServerWebSocket {

    constructor(private readonly broadcaster: WebSocketBroadcaster) {
    }

    @OnOpen // <2>
    async onOpen(topic: string, username: string, session: WebSocketSession): Promise<void> {
        await this.broadcaster.broadcastAsync(`[${username}] Joined!`, this.isValid(topic, session));
    }

    @OnMessage // <3>
    async onMessage(topic: string, username: string, message: string, session: WebSocketSession): Promise<void> {
        await this.broadcaster.broadcastAsync(`[${username}] ${message}`, this.isValid(topic, session)); // <4>
    }

    @OnClose // <5>
    async onClose(topic: string, username: string, session: WebSocketSession): Promise<void> {
        await this.broadcaster.broadcastAsync(`[${username}] Disconnected!`, this.isValid(topic, session));
    }

    private isValid(topic: string, session: WebSocketSession): (s: WebSocketSession) => boolean {
        return s => s !== session
            && topic.toLowerCase() === s.getUriVariables().get("topic", JavaString, null)?.toLowerCase();
    }
}
// end::class[]
