package io.micronaut.servlet.tomcat

import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Consumes
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import spock.lang.Specification

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * micronaut.server.max-request-size applies to every request body, as on the Netty server, not only to multipart
 * uploads: a body that declares too large a length is refused before the route runs, and one that declares no
 * length is cut off with the same status once it grows past the limit.
 */
@MicronautTest
@Property(name = 'spec.name', value = 'TomcatMaxRequestSizeSpec')
@Property(name = 'micronaut.server.max-request-size', value = '1024')
class TomcatMaxRequestSizeSpec extends Specification {

    @Inject
    EmbeddedServer embeddedServer

    HttpClient client = HttpClient.newHttpClient()

    void "a body within the limit is accepted"() {
        when:
        HttpResponse<String> response = send('x' * 512, true)

        then:
        response.statusCode() == 200
        response.body() == '512'
    }

    void "a body declaring a length over the limit is refused with 413 and never reaches the route"() {
        given:
        SizeController controller = embeddedServer.applicationContext.getBean(SizeController)
        controller.reached = false

        when:
        HttpResponse<String> response = send('x' * 4096, true)

        then:
        response.statusCode() == 413
        !controller.reached
    }

    void "a chunked body that grows past the limit is refused with 413"() {
        when:
        HttpResponse<String> response = send('x' * 4096, false)

        then:
        response.statusCode() == 413
    }

    void "an oversized form submission is refused with 413 even though the container parses forms itself"() {
        given:
        SizeController controller = embeddedServer.applicationContext.getBean(SizeController)
        controller.reached = false
        String form = 'name=' + ('x' * 4096)

        when:
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(embeddedServer.URI.resolve('/size/form'))
            .header('Content-Type', MediaType.APPLICATION_FORM_URLENCODED)
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build(), HttpResponse.BodyHandlers.ofString())

        then:
        response.statusCode() == 413
        !controller.reached
    }

    void "a form submission that declares no length is refused with 413 once it grows past the limit"() {
        given: "the container would otherwise parse the chunked form straight from the stream, subject only to its own limit"
        SizeController controller = embeddedServer.applicationContext.getBean(SizeController)
        controller.reached = false
        String form = 'name=' + ('x' * 4096)

        when:
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(embeddedServer.URI.resolve('/size/form'))
            .header('Content-Type', MediaType.APPLICATION_FORM_URLENCODED)
            .POST(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofString(form)))
            .build(), HttpResponse.BodyHandlers.ofString())

        then:
        response.statusCode() == 413
        !controller.reached
    }

    void "a form submission that declares no length still binds its fields and the query parameters"() {
        given: "a field with an encoded value, a repeated field, and a query parameter alongside"
        String form = 'name=a+b%26c&tag=one&tag=two'

        when:
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(embeddedServer.URI.resolve('/size/form-fields?source=query'))
            .header('Content-Type', MediaType.APPLICATION_FORM_URLENCODED)
            .POST(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofString(form)))
            .build(), HttpResponse.BodyHandlers.ofString())

        then:
        response.statusCode() == 200
        response.body() == 'name=a b&c tags=[one, two] source=query'
    }

    void "an oversized JSON body is refused with 413"() {
        given:
        String json = '{"value":"' + ('x' * 4096) + '"}'

        when:
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(embeddedServer.URI.resolve('/size/json'))
            .header('Content-Type', MediaType.APPLICATION_JSON)
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build(), HttpResponse.BodyHandlers.ofString())

        then:
        response.statusCode() == 413
    }

    void "an oversized multipart form bound as a collection of the body is refused with 413 before its parts are parsed"() {
        given:
        SizeController controller = embeddedServer.applicationContext.getBean(SizeController)
        controller.reached = false

        when:
        HttpResponse<String> response = sendMultipart('/size/multipart-tags', multipart([tag: 'x' * 4096]))

        then:
        response.statusCode() == 413
        !controller.reached
    }

    void "a collection of the body of a multipart form is bound from its text parts, each in its own charset"() {
        given: "a query in UTF-8 with a parameter of the same name, and a part in ISO-8859-1"
        ByteArrayOutputStream body = new ByteArrayOutputStream()
        body.write(('--XYZ\r\nContent-Disposition: form-data; name="tag"\r\nContent-Type: text/plain; charset=ISO-8859-1\r\n\r\n').bytes)
        body.write('café'.getBytes('ISO-8859-1'))
        body.write(('\r\n--XYZ\r\nContent-Disposition: form-data; name="tag"\r\n\r\n').bytes)
        body.write('naïve'.getBytes('UTF-8'))
        body.write('\r\n--XYZ--\r\n'.bytes)

        when:
        HttpResponse<String> response = sendMultipart('/size/multipart-tags?tag=' + URLEncoder.encode('café', 'UTF-8'), body.toByteArray())

        then:
        response.statusCode() == 200
        response.body() == '[café, naïve]'
    }

    void "a collection of the body of a multipart form is missing when only the query has that name"() {
        when:
        HttpResponse<String> response = sendMultipart('/size/multipart-tags?tag=fromQuery', multipart([other: 'x']))

        then:
        response.statusCode() == 400
    }

    private static byte[] multipart(Map<String, String> fields) {
        StringBuilder body = new StringBuilder()
        fields.each { name, value ->
            body << "--XYZ\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
        }
        body << '--XYZ--\r\n'
        body.toString().getBytes('UTF-8')
    }

    private HttpResponse<String> sendMultipart(String path, byte[] body) {
        client.send(HttpRequest.newBuilder(embeddedServer.URI.resolve(path))
            .header('Content-Type', 'multipart/form-data; boundary=XYZ; charset=UTF-8')
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build(), HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8))
    }

    private HttpResponse<String> send(String body, boolean declareLength) {
        HttpRequest.BodyPublisher publisher = declareLength
            ? HttpRequest.BodyPublishers.ofString(body)
            : HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofString(body))
        HttpRequest request = HttpRequest.newBuilder(embeddedServer.URI.resolve('/size'))
            .header('Content-Type', MediaType.TEXT_PLAIN)
            .POST(publisher)
            .build()
        client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Requires(property = 'spec.name', value = 'TomcatMaxRequestSizeSpec')
    @Controller('/size')
    static class SizeController {
        volatile boolean reached

        @Post
        @Consumes(MediaType.TEXT_PLAIN)
        String size(@Body String body) {
            reached = true
            String.valueOf(body.length())
        }

        @Post('/json')
        String json(@Body Map<String, String> body) {
            reached = true
            String.valueOf(body.get('value').length())
        }

        @Post('/form')
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        String form(String name) {
            reached = true
            String.valueOf(name.length())
        }

        @Post('/form-fields')
        @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
        String formFields(String name, List<String> tag, @QueryValue String source) {
            "name=$name tags=$tag source=$source"
        }

        @Post('/multipart-tags')
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        @io.micronaut.http.annotation.Produces('text/plain;charset=UTF-8')
        String multipartTags(@Body('tag') List<String> tag) {
            reached = true
            tag.toString()
        }
    }
}
