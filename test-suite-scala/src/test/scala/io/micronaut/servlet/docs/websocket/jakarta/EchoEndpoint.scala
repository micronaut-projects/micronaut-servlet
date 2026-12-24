package io.micronaut.servlet.docs.websocket.jakarta

// tag::imports[]
import jakarta.websocket.CloseReason
import jakarta.websocket.OnClose
import jakarta.websocket.OnMessage
import jakarta.websocket.OnOpen
import jakarta.websocket.Session
import jakarta.websocket.server.PathParam
import jakarta.websocket.server.ServerEndpoint
// end::imports[]

import io.micronaut.context.annotation.Requires

@Requires(property = "spec.name", pattern = "EchoEndpointSpec|EchoClientEndpointSpec")
// tag::class[]
@ServerEndpoint("/ws/echo/{room}") // <1>
class EchoEndpoint:

  private var room = ""

  @OnOpen
  def onOpen(session: Session, @PathParam("room") room: String): Unit = // <2>
    this.room = room
    session.getBasicRemote.sendText(s"Welcome to $room") // <3>

  @OnMessage
  def onMessage(message: String): String = // <4>
    s"[$room] $message"

  @OnClose
  def onClose(reason: CloseReason): Unit = () // <5>
// end::class[]
