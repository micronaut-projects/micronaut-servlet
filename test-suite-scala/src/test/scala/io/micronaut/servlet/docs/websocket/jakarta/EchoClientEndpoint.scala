package io.micronaut.servlet.docs.websocket.jakarta

// tag::imports[]
import jakarta.websocket.ClientEndpoint
import jakarta.websocket.CloseReason
import jakarta.websocket.OnClose
import jakarta.websocket.OnMessage
import jakarta.websocket.OnOpen
import jakarta.websocket.Session

import java.util.concurrent.ConcurrentLinkedQueue
import scala.compiletime.uninitialized
// end::imports[]

import io.micronaut.context.annotation.Requires

@Requires(property = "spec.name", value = "EchoClientEndpointSpec")
// tag::class[]
@ClientEndpoint // <1>
class EchoClientEndpoint:

  val replies: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()
  private var session: Session = uninitialized

  @OnOpen
  def onOpen(session: Session): Unit = // <2>
    this.session = session

  @OnMessage
  def onMessage(message: String): Unit = // <3>
    replies.add(message)

  @OnClose
  def onClose(reason: CloseReason): Unit =
    () // the session is gone; nothing to release

  def send(message: String): Unit =
    session.getBasicRemote.sendText(message) // <4>
// end::class[]
