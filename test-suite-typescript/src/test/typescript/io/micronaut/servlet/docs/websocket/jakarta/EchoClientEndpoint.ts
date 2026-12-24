// tag::imports[]
import { OneObject } from "java:io.micronaut.context.typescript";
import { ClientEndpoint, CloseReason, OnClose, OnMessage, OnOpen, Session } from "java:jakarta.websocket";
// end::imports[]

import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "EchoClientEndpointSpec" })
// tag::class[]
@OneObject
@ClientEndpoint // <1>
export class EchoClientEndpoint {

    private readonly replies: string[] = [];
    private session!: Session;

    @OnOpen
    onOpen(session: Session): void { // <2>
        this.session = session;
    }

    @OnMessage
    onMessage(message: string): void { // <3>
        this.replies.push(message);
    }

    @OnClose
    onClose(reason: CloseReason): void {
        // the session is gone; nothing to release
    }

    send(message: string): void {
        this.session.getBasicRemote().sendText(message); // <4>
    }

    getReplies(): string[] {
        return this.replies;
    }
}
// end::class[]
