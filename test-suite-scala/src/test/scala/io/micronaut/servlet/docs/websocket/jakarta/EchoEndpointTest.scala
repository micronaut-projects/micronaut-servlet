package io.micronaut.servlet.docs.websocket.jakarta

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.servlet.docs.websocket.Eventually.eventually
import io.micronaut.websocket.WebSocketClient
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux

import java.util
import scala.util.Using

/**
 * Exercises the Jakarta endpoint shown in the WebSocket section of the guide, so the
 * documented source is real, compiled and covered.
 */
class EchoEndpointTest:

  @Test
  def theDocumentedJakartaEndpointGreetsOnOpenAndEchoesWhatItsHandlerReturns(): Unit =
    Using.resource(ApplicationContext.run(classOf[EmbeddedServer], util.Map.of[String, AnyRef]("spec.name", "EchoEndpointSpec"))): embeddedServer =>
      Using.resource(embeddedServer.getApplicationContext.createBean(classOf[WebSocketClient], embeddedServer.getURI)): wsClient =>
        val client = Flux.from(wsClient.connect(classOf[EchoClient], "/ws/echo/lobby")).blockFirst()

        eventually(client.replies.contains("Welcome to lobby"))

        client.send("Hello!")
        eventually(client.replies.contains("[lobby] Hello!"))

        client.close()
