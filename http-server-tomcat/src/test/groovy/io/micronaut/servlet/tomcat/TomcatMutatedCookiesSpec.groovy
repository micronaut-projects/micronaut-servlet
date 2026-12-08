package io.micronaut.servlet.tomcat

import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.CookieValue
import io.micronaut.http.annotation.Filter
import io.micronaut.http.annotation.Get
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
 * A cookie a filter adds to the mutable view of the request is seen by the route next to the cookies the client sent,
 * and a view of that view keeps it.
 */
@MicronautTest
@Property(name = 'spec.name', value = 'TomcatMutatedCookiesSpec')
class TomcatMutatedCookiesSpec extends Specification {

    @Inject
    @Client('/')
    HttpClient client

    void "a cookie added by a filter is bound next to the cookies of the client"() {
        when:
        String body = client.toBlocking().retrieve(HttpRequest.GET('/mutated-cookies').cookie(Cookie.of('sent', 'by-client')))

        then:
        body == 'sent=by-client added=by-filter again=by-second-view all=3'
    }

    @Requires(property = 'spec.name', value = 'TomcatMutatedCookiesSpec')
    @Filter('/mutated-cookies')
    static class AddingFilter implements HttpServerFilter {
        @Override
        Publisher<MutableHttpResponse<?>> doFilter(HttpRequest<?> request, ServerFilterChain chain) {
            def view = request.mutate().cookie(Cookie.of('added', 'by-filter'))
            // a view of the view keeps the cookie added to the first one
            return chain.proceed(view.mutate().cookie(Cookie.of('again', 'by-second-view')))
        }
    }

    @Requires(property = 'spec.name', value = 'TomcatMutatedCookiesSpec')
    @Controller('/mutated-cookies')
    static class CookieController {
        @Get(produces = 'text/plain')
        String cookies(@CookieValue String sent, @CookieValue String added, @CookieValue String again, HttpRequest<?> request) {
            "sent=$sent added=$added again=$again all=${request.cookies.all.size()}"
        }
    }
}
