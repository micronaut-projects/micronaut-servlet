package io.micronaut.servlet.docs.websocket

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.servlet.docs.websocket.Eventually.eventually
import io.micronaut.websocket.WebSocketClient
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux

import java.util
import scala.util.Using

/**
 * Exercises the endpoint and client shown in the WebSocket section of the guide, so the
 * documented sources are real, compiled and covered.
 */
class ChatWebSocketTest:

  @Test
  def theDocumentedChatEndpointBroadcastsToTheOtherMembersOfATopic(): Unit =
    Using.resource(ApplicationContext.run(classOf[EmbeddedServer], util.Map.of[String, AnyRef]("spec.name", "ChatWebSocketSpec"))): embeddedServer =>
      Using.resource(embeddedServer.getApplicationContext.createBean(classOf[WebSocketClient], embeddedServer.getURI)): wsClient =>
        val fred = Flux.from(wsClient.connect(classOf[ChatClientWebSocket], "/ws/chat/football/fred")).blockFirst()
        val bob = Flux.from(wsClient.connect(classOf[ChatClientWebSocket],
          util.Map.of[String, AnyRef]("topic", "football", "username", "bob"))).blockFirst()

        eventually(fred.replies.contains("[bob] Joined!"))

        fred.send("Hello bob!")
        eventually(bob.replies.contains("[fred] Hello bob!"))

        bob.close()
        eventually(fred.replies.contains("[bob] Disconnected!"))

        fred.close()
