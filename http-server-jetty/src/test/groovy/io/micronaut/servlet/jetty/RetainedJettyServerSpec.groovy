package io.micronaut.servlet.jetty

import io.micronaut.context.reload.RequestAdmission
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.eclipse.jetty.util.thread.Scheduler
import spock.lang.Specification

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RetainedJettyServerSpec extends Specification {

    void "a request admitted while no generation runs is answered with a 503 if the pool runs it past its deadline"() {
        given: 'a kept server running a first generation'
        def pool = new DelayingThreadPool()
        def retained = new RetainedJettyServer()
        def first = server(pool, 'first')
        retained.serve(first, true)
        def generation = retained.start()
        int port = ((ServerConnector) first.connectors[0]).localPort
        def admission = new TestAdmission(Duration.ofMillis(1000))
        retained.admission(admission)

        when: 'a request arrives while a batch compiles'
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/")).build(), HttpResponse.BodyHandlers.ofString())
        Thread.sleep(300)

        and: 'the running generation retires, the batch is admitted and the pool runs the handoff past the deadline, while the next generation starts'
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        pool.delayFromThisThread(1500)
        admission.admit()
        pool.delayFromThisThread(0)
        retained.serve(server(new QueuedThreadPool(), 'second'), true)
        retained.start()
        def answer = response.get(10, TimeUnit.SECONDS)

        then: 'the request is not served late by the next generation'
        answer.statusCode() == 503
        answer.headers().firstValue('Retry-After').orElse(null) == '1'

        cleanup:
        retained.close()
    }

    void "a timeout armed after the request was claimed is cancelled at once"() {
        given:
        def held = new RetainedJettyServer.HeldRequest(null, null, null, System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
        def cancelled = new AtomicBoolean()

        when:
        held.claim()
        held.arm({ cancelled.set(true); true } as Scheduler.Task)

        then:
        cancelled.get()
    }

    void "a timeout armed before the request is claimed is cancelled by the claim"() {
        given:
        def held = new RetainedJettyServer.HeldRequest(null, null, null, System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
        def cancelled = new AtomicBoolean()

        when:
        held.arm({ cancelled.set(true); true } as Scheduler.Task)

        then:
        !cancelled.get()

        when:
        held.claim()

        then:
        cancelled.get()
    }

    private static Server server(QueuedThreadPool pool, String body) {
        def server = new Server(pool)
        server.addConnector(new ServerConnector(server))
        server.handler = new Handler.Abstract() {
            @Override
            boolean handle(Request request, Response response, Callback callback) throws Exception {
                response.write(true, StandardCharsets.UTF_8.encode(body), callback)
                return true
            }
        }
        return server
    }

    /**
     * Runs the tasks executed from a thread after a delay, as a pool busy until then would.
     */
    static class DelayingThreadPool extends QueuedThreadPool {
        private final ThreadLocal<Long> delay = ThreadLocal.withInitial { 0L }

        void delayFromThisThread(long millis) {
            delay.set(millis)
        }

        @Override
        void execute(Runnable task) {
            long millis = delay.get()
            if (millis <= 0) {
                super.execute(task)
            } else {
                super.execute {
                    Thread.sleep(millis)
                    task.run()
                }
            }
        }
    }

    static class TestAdmission implements RequestAdmission {
        private final Duration holdTimeout
        private final CompletableFuture<Void> admitted = new CompletableFuture<>()

        TestAdmission(Duration holdTimeout) {
            this.holdTimeout = holdTimeout
        }

        void admit() {
            admitted.complete(null)
        }

        @Override
        boolean isAdmitted() {
            admitted.isDone()
        }

        @Override
        CompletionStage<Void> whenAdmitted() {
            admitted
        }

        @Override
        Duration holdTimeout() {
            holdTimeout
        }

        @Override
        Duration drainTimeout() {
            Duration.ofSeconds(1)
        }
    }
}
