package io.micronaut.servlet.docs.websocket

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.servlet.docs.websocket.Eventually.eventually
import io.micronaut.websocket.WebSocketClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux

import java.util
import scala.jdk.CollectionConverters.*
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
        def connect(topic: String, username: String): ChatClientWebSocket =
          Flux.from(wsClient.connect(classOf[ChatClientWebSocket],
            util.Map.of[String, AnyRef]("topic", topic, "username", username))).blockFirst()

        val alice = connect("tennis", "alice")
        val fred = Flux.from(wsClient.connect(classOf[ChatClientWebSocket], "/ws/chat/football/fred")).blockFirst()
        val bob = connect("football", "bob")

        eventually(fred.replies.contains("[bob] Joined!"))

        fred.send("Hello bob!")
        eventually(bob.replies.contains("[fred] Hello bob!"))

        bob.close()
        eventually(fred.replies.contains("[bob] Disconnected!"))

        val carol = connect("tennis", "carol")
        eventually(alice.replies.contains("[carol] Joined!"))

        // Each client got the messages of the others on its topic, but not its own, nor those of the other topic
        assertEquals(List("[bob] Joined!", "[bob] Disconnected!"), fred.replies.asScala.toList)
        assertEquals(List("[fred] Hello bob!"), bob.replies.asScala.toList)
        assertEquals(List("[carol] Joined!"), alice.replies.asScala.toList)

        carol.close()
        alice.close()
        fred.close()
