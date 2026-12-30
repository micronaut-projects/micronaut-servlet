package io.micronaut.servlet.docs.websocket

import org.junit.jupiter.api.Assertions.assertTrue

import scala.concurrent.duration.*

object Eventually:

  /** Waits for a condition that messages on other threads make true. */
  def eventually(condition: => Boolean): Unit =
    val deadline = 15.seconds.fromNow
    while !condition && deadline.hasTimeLeft() do Thread.sleep(100)
    assertTrue(condition)
