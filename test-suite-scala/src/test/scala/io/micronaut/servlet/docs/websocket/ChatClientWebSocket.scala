package io.micronaut.servlet.docs.websocket

import io.micronaut.context.annotation.Requires
import io.micronaut.websocket.annotation.ClientWebSocket
import io.micronaut.websocket.annotation.OnMessage

import java.util.concurrent.ConcurrentLinkedQueue

@Requires(property = "spec.name", value = "ChatWebSocketSpec")
// tag::class[]
@ClientWebSocket("/ws/chat/{topic}/{username}") // <1>
abstract class ChatClientWebSocket extends AutoCloseable: // <2>

  val replies: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()

  @OnMessage
  def onMessage(message: String): Unit = replies.add(message) // <3>

  def send(message: String): Unit // <4>
// end::class[]
