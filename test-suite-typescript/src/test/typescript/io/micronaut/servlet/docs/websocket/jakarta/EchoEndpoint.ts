// tag::imports[]
import { OneObject } from "java:io.micronaut.context.typescript";
import { CloseReason, OnClose, OnMessage, OnOpen, Session } from "java:jakarta.websocket";
import { PathParam, ServerEndpoint } from "java:jakarta.websocket.server";
// end::imports[]

import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", pattern: "EchoEndpointSpec|EchoClientEndpointSpec" })
// tag::class[]
@OneObject
@ServerEndpoint("/ws/echo/{room}") // <1>
export class EchoEndpoint {

    private room!: string;

    @OnOpen
    onOpen(session: Session, @PathParam("room") room: string): void { // <2>
        this.room = room;
        session.getBasicRemote().sendText(`Welcome to ${room}`); // <3>
    }

    @OnMessage
    onMessage(message: string): string { // <4>
        return `[${this.room}] ${message}`;
    }

    @OnClose
    onClose(reason: CloseReason): void { // <5>
    }
}
// end::class[]
