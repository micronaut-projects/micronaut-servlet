package io.micronaut.servlet.docs.websocket.jakarta

import io.micronaut.context.annotation.Requires
import io.micronaut.websocket.annotation.ClientWebSocket
import io.micronaut.websocket.annotation.OnMessage

import java.util.concurrent.ConcurrentLinkedQueue

@Requires(property = "spec.name", value = "EchoEndpointSpec")
@ClientWebSocket("/ws/echo/{room}")
abstract class EchoClient extends AutoCloseable:

  val replies: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()

  @OnMessage
  def onMessage(message: String): Unit = replies.add(message)

  def send(message: String): Unit
