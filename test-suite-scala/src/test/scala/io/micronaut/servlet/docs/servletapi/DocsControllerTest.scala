package io.micronaut.servlet.docs.servletapi

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.multipart.MultipartBody
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import java.nio.charset.StandardCharsets.UTF_8
import scala.compiletime.uninitialized

/**
 * Exercises the controller shown in the Servlet API section of the guide, so the documented
 * sources are real, compiled and covered.
 */
@Property(name = "spec.name", value = "DocsControllerTest")
@MicronautTest
class DocsControllerTest:

  @Inject
  @Client("/")
  var client: HttpClient = uninitialized

  @Test
  def theServletRequestAndResponseCanBeInjected(): Unit =
    val response = client.toBlocking.exchange(HttpRequest.GET[Any]("/docs/hello?name=Fred"), classOf[String])

    assertEquals(HttpStatus.ACCEPTED, response.status())
    assertEquals("Hello Fred", response.body())

  @Test
  def readableAndWritableSimplifyIo(): Unit =
    val body = client.toBlocking.retrieve(
      HttpRequest.POST("/docs/writable", "Fred").contentType(MediaType.TEXT_PLAIN), classOf[String])

    assertEquals("Hello Fred", body)

  @Test
  def partsCanBeInjectedWithPart(): Unit =
    val body = MultipartBody.builder()
      .addPart("attribute", "value")
      .addPart("one", "one.json", MediaType.APPLICATION_JSON_TYPE, """{"name":"Fred","age":20}""".getBytes(UTF_8))
      .addPart("two", "two.txt", MediaType.TEXT_PLAIN_TYPE, "text".getBytes(UTF_8))
      .addPart("three", "three.bin", MediaType.APPLICATION_OCTET_STREAM_TYPE, Array[Byte](1, 2, 3))
      .addPart("four", "four.txt", MediaType.TEXT_PLAIN_TYPE, "raw".getBytes(UTF_8))
      .addPart("five", "five.txt", MediaType.TEXT_PLAIN_TYPE, "part".getBytes(UTF_8))
      .build()

    val result = client.toBlocking.retrieve(
      HttpRequest.POST("/docs/multipart", body).contentType(MediaType.MULTIPART_FORM_DATA_TYPE), classOf[String])

    assertEquals("Ok", result)
