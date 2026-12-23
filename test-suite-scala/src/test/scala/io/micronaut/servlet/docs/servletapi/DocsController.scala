package io.micronaut.servlet.docs.servletapi

// tag::imports[]
import io.micronaut.core.io.Readable
import io.micronaut.core.io.Writable
// end::imports[]
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Part
import io.micronaut.http.annotation.Post
import io.micronaut.http.multipart.CompletedPart

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.BufferedReader
// tag::imports[]

import scala.util.Using
// end::imports[]

@Requires(property = "spec.name", value = "DocsControllerTest")
@Controller("/docs")
class DocsController:

  // tag::reqrep[]
  @Get("/hello")
  def process(
      request: HttpServletRequest, // <1>
      response: HttpServletResponse): Unit = // <2>
    response.addHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN)
    response.setStatus(HttpStatus.ACCEPTED.getCode)
    Using.resource(response.getWriter): writer =>
      writer.append("Hello ").append(request.getParameter("name"))
      writer.flush()
  // end::reqrep[]

  // tag::writable[]
  @Post(value = "/writable", processes = Array("text/plain"))
  def readAndWrite(@Body readable: Readable): Writable = out =>
    Using.resource(BufferedReader(readable.asReader())): reader =>
      out.append("Hello ").append(reader.readLine())
  // end::writable[]

  // tag::multipart[]
  @Post(value = "/multipart", consumes = Array(MediaType.MULTIPART_FORM_DATA), produces = Array("text/plain"))
  def multipart(
      attribute: String, // <1>
      @Part("one") person: Person, // <2>
      @Part("two") text: String, // <3>
      @Part("three") bytes: Array[Byte], // <4>
      @Part("four") raw: jakarta.servlet.http.Part, // <5>
      @Part("five") part: CompletedPart): String = // <6>
    "Ok"
  // end::multipart[]
