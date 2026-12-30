package io.micronaut.servlet.docs.websocket.jakarta

import io.micronaut.context.ApplicationContext
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.servlet.docs.websocket.Eventually.eventually
import jakarta.websocket.WebSocketContainer
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

import java.net.URI
import java.util
import scala.util.Using

class EchoClientEndpointSpec:

  @Test
  def theDocumentedJakartaClientConnectsThroughTheInjectedContainerAndTalksToTheDocumentedEndpoint(): Unit =
    Using.resource(ApplicationContext.run(classOf[EmbeddedServer], util.Map.of[String, AnyRef]("spec.name", "EchoClientEndpointSpec"))): embeddedServer =>
      // tag::connect[]
      val container = embeddedServer.getApplicationContext.getBean(classOf[WebSocketContainer]) // <1>
      val client = EchoClientEndpoint()
      val session = container.connectToServer(client, URI.create(s"ws://localhost:${embeddedServer.getPort}/ws/echo/lobby")) // <2>
      // end::connect[]

      assertTrue(session.isOpen)

      client.send("Hello!")
      eventually(client.replies.contains("Welcome to lobby") && client.replies.contains("[lobby] Hello!"))

      session.close()
