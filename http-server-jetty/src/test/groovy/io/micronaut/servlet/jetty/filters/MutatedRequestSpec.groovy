package io.micronaut.servlet.jetty.filters

import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.MutableHttpRequest
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Filter
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.cookie.Cookie
import io.micronaut.http.filter.HttpServerFilter
import io.micronaut.http.filter.ServerFilterChain
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject
import org.reactivestreams.Publisher
import spock.lang.Specification

/**
 * A filter continues with a view of the request it changed, and then with a view of that view: the cookies it added
 * and the query of the URI it set are those the route sees, and the fields of a form stay.
 */
@MicronautTest
@Property(name = "spec.name", value = MutatedRequestSpec.SPEC_NAME)
class MutatedRequestSpec extends Specification {

    static final String SPEC_NAME = "MutatedRequestSpec"

    @Inject
    @Client("/")
    HttpClient client

    void "the cookies of a view of a view, and the query of the URI it set"() {
        when:
        String result = client.toBlocking().retrieve(HttpRequest.GET("/mutated/get?q=old&other=1")
            .cookie(Cookie.of("sent", "0")))

        then:
        result == "cookies=[added, second, sent] q=[new] other=[] keep=[yes]"
    }

    void "the fields of a form stay when the URI of the request is changed"() {
        when:
        String result = client.toBlocking().retrieve(HttpRequest.POST("/mutated/form?q=old", "a=1&q=field")
            .contentType(MediaType.APPLICATION_FORM_URLENCODED_TYPE))

        then:
        result == "cookies=[added, second] q=[new, field] a=[1] keep=[yes]"
    }

    @Filter("/mutated/**")
    @Requires(property = "spec.name", value = SPEC_NAME)
    static class MutatingFilter implements HttpServerFilter {

        @Override
        Publisher<MutableHttpResponse<?>> doFilter(HttpRequest<?> request, ServerFilterChain chain) {
            MutableHttpRequest<?> view = request.mutate().cookie(Cookie.of("added", "1"))
            // read before the URI changes, so that the view of the view starts from these
            view.getParameters()
            MutableHttpRequest<?> viewOfView = view.mutate()
            viewOfView.uri(URI.create(request.getPath() + "?q=new&keep=yes"))
            viewOfView.cookie(Cookie.of("second", "2"))
            return chain.proceed(viewOfView)
        }
    }

    @Controller("/mutated")
    @Requires(property = "spec.name", value = SPEC_NAME)
    static class MutatedController {

        @Get("/get")
        String get(HttpRequest<?> request) {
            "cookies=${names(request)} q=${request.parameters.getAll("q")} other=${request.parameters.getAll("other")} keep=${request.parameters.getAll("keep")}"
        }

        @Post(value = "/form", consumes = MediaType.APPLICATION_FORM_URLENCODED)
        String form(HttpRequest<?> request) {
            "cookies=${names(request)} q=${request.parameters.getAll("q")} a=${request.parameters.getAll("a")} keep=${request.parameters.getAll("keep")}"
        }

        private static List<String> names(HttpRequest<?> request) {
            request.cookies.all*.name.sort()
        }
    }
}
