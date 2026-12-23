package io.micronaut.servlet.docs.jetty

import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

/**
 * Exercises the listener shown in the Jetty section of the guide, so the documented sources
 * are real, compiled and covered.
 */
@Property(name = "spec.name", value = "JettyServerCustomizerTest")
@MicronautTest
class JettyServerCustomizerTest:

  @Inject
  var server: Server = uninitialized

  @Test
  def theListenerCustomizesTheJettyServer(): Unit =
    assertEquals(5000L, server.getStopTimeout)
