package io.micronaut.servlet.docs.websocket

// tag::imports[]
import io.micronaut.websocket.WebSocketBroadcaster
import io.micronaut.websocket.WebSocketSession
import io.micronaut.websocket.annotation.OnClose
import io.micronaut.websocket.annotation.OnMessage
import io.micronaut.websocket.annotation.OnOpen
import io.micronaut.websocket.annotation.ServerWebSocket

import java.util.function.Predicate
// end::imports[]

import io.micronaut.context.annotation.Requires

@Requires(property = "spec.name", value = "ChatWebSocketSpec")
// tag::class[]
@ServerWebSocket("/ws/chat/{topic}/{username}") // <1>
class ChatServerWebSocket(broadcaster: WebSocketBroadcaster):

  @OnOpen // <2>
  def onOpen(topic: String, username: String, session: WebSocketSession): Unit =
    broadcaster.broadcastSync(s"[$username] Joined!", isValid(topic, session))

  @OnMessage // <3>
  def onMessage(topic: String, username: String, message: String, session: WebSocketSession): Unit =
    broadcaster.broadcastSync(s"[$username] $message", isValid(topic, session)) // <4>

  @OnClose // <5>
  def onClose(topic: String, username: String, session: WebSocketSession): Unit =
    broadcaster.broadcastSync(s"[$username] Disconnected!", isValid(topic, session))

  private def isValid(topic: String, session: WebSocketSession): Predicate[WebSocketSession] =
    s => (s ne session) && topic.equalsIgnoreCase(s.getUriVariables.get("topic", classOf[String], null))
// end::class[]
