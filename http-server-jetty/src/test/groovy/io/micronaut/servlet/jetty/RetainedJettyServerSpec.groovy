package io.micronaut.servlet.jetty

import io.micronaut.context.reload.RequestAdmission
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler
import org.eclipse.jetty.util.thread.Scheduler
import spock.lang.Specification

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RetainedJettyServerSpec extends Specification {

    void "a request admitted while no generation runs is answered with a 503 at its deadline while the pool has yet to hand it over"() {
        given: 'a kept server running a first generation'
        def pool = new BlockingThreadPool()
        def retained = new RetainedJettyServer()
        def first = server(pool, 'first')
        retained.serve(first, true)
        def generation = retained.start()
        int port = ((ServerConnector) first.connectors[0]).localPort
        def admission = new TestAdmission(Duration.ofMillis(1000))
        retained.admission(admission)

        when: 'a request arrives while a batch compiles, and waits for its admission'
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/")).build(), HttpResponse.BodyHandlers.ofString())
        admission.awaitWaiting()

        and: 'the running generation retires, the batch is admitted and the next generation starts, while the pool runs nothing handed to it'
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        pool.blockFromThisThread(true)
        admission.admit()
        retained.serve(server(new QueuedThreadPool(), 'second'), true)
        retained.start()
        pool.blockFromThisThread(false)
        def answer = response.get(10, TimeUnit.SECONDS)

        then: 'the request is answered with a 503 at its deadline, before the pool hands it to the next generation'
        answer.statusCode() == 503
        answer.headers().firstValue('Retry-After').orElse(null) == '1'

        cleanup:
        pool.release()
        retained.close()
    }

    void "a request the worker claims past its deadline, ahead of a late timeout, is answered with a 503"() {
        given: 'a kept server whose scheduler runs timeouts late, running a first generation'
        def scheduler = new LateScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        def generation = retained.start()
        int port = ((ServerConnector) first.connectors[0]).localPort
        def admission = new TestAdmission(Duration.ofMillis(1000))
        retained.admission(admission)

        when: 'a request arrives while a batch compiles, and waits for its admission'
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/")).build(), HttpResponse.BodyHandlers.ofString())
        admission.awaitWaiting()

        and: 'the running generation retires and the batch is admitted, then the deadline passes while the timeout is late'
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        admission.admit()
        assert scheduler.awaitDue()

        and: 'the next generation starts, and the worker that takes the request claims it before the timeout runs'
        retained.serve(server(new QueuedThreadPool(), 'second'), true)
        retained.start()
        def answer = response.get(10, TimeUnit.SECONDS)

        then: 'the request is not served past its deadline'
        answer.statusCode() == 503
        answer.headers().firstValue('Retry-After').orElse(null) == '1'
        answer.body().contains('restarting')

        cleanup:
        scheduler.release()
        retained.close()
    }

    void "a request admitted past its deadline on the running generation, ahead of a late timeout, is answered with a 503"() {
        given: 'a kept server whose scheduler runs timeouts late, running a generation'
        def scheduler = new LateScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        retained.start()
        int port = ((ServerConnector) first.connectors[0]).localPort
        def admission = new TestAdmission(Duration.ofMillis(300))
        retained.admission(admission)

        when: 'a request arrives while a batch compiles, and waits for its admission'
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/")).build(), HttpResponse.BodyHandlers.ofString())
        admission.awaitWaiting()

        and: 'the deadline passes while the timeout is late, then the batch is admitted'
        assert scheduler.awaitDue()
        admission.admit()
        def answer = response.get(10, TimeUnit.SECONDS)

        then: 'the running generation does not serve the request past its deadline'
        answer.statusCode() == 503
        answer.headers().firstValue('Retry-After').orElse(null) == '1'

        cleanup:
        scheduler.release()
        retained.close()
    }

    void "a request admitted past its deadline while no generation runs, ahead of a late timeout, is answered with a 503 at once"() {
        given: 'a kept server whose scheduler runs timeouts late, running a first generation'
        def scheduler = new LateScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        def generation = retained.start()
        int port = ((ServerConnector) first.connectors[0]).localPort
        def admission = new TestAdmission(Duration.ofMillis(300))
        retained.admission(admission)

        when: 'a request arrives while a batch compiles, and waits for its admission'
        CompletableFuture<HttpResponse<String>> response = HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/")).build(), HttpResponse.BodyHandlers.ofString())
        admission.awaitWaiting()

        and: 'the running generation retires, the deadline passes while the timeout is late, then the batch is admitted'
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        assert scheduler.awaitDue()
        admission.admit()
        def answer = response.get(10, TimeUnit.SECONDS)

        then: 'the request is not held again for a next generation, which does not start'
        answer.statusCode() == 503
        answer.headers().firstValue('Retry-After').orElse(null) == '1'

        cleanup:
        scheduler.release()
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
        return server(pool, body, null)
    }

    private static Server server(QueuedThreadPool pool, String body, Scheduler scheduler) {
        def server = new Server(pool, scheduler, null)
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
     * Runs the tasks scheduled on it once released, after they are due, as a scheduler that falls behind would.
     */
    static class LateScheduler extends ScheduledExecutorScheduler {
        private final CountDownLatch due = new CountDownLatch(1)
        private final CountDownLatch released = new CountDownLatch(1)

        boolean awaitDue() {
            due.await(10, TimeUnit.SECONDS)
        }

        void release() {
            released.countDown()
        }

        @Override
        Scheduler.Task schedule(Runnable task, long delay, TimeUnit unit) {
            super.schedule({
                due.countDown()
                released.await(30, TimeUnit.SECONDS)
                task.run()
            } as Runnable, delay, unit)
        }
    }

    /**
     * Holds the tasks executed from a thread until released, as a pool busy until then would.
     */
    static class BlockingThreadPool extends QueuedThreadPool {
        private final ThreadLocal<Boolean> blocking = ThreadLocal.withInitial { false }
        private final CountDownLatch released = new CountDownLatch(1)

        void blockFromThisThread(boolean block) {
            blocking.set(block)
        }

        void release() {
            released.countDown()
        }

        @Override
        void execute(Runnable task) {
            if (!blocking.get()) {
                super.execute(task)
            } else {
                super.execute {
                    released.await(30, TimeUnit.SECONDS)
                    task.run()
                }
            }
        }
    }

    static class TestAdmission implements RequestAdmission {
        private final Duration holdTimeout
        private final CompletableFuture<Void> admitted = new CompletableFuture<>()
        private final CountDownLatch waiting = new CountDownLatch(1)

        TestAdmission(Duration holdTimeout) {
            this.holdTimeout = holdTimeout
        }

        void admit() {
            admitted.complete(null)
        }

        /**
         * Waits until a request registered the callback its admission runs.
         */
        void awaitWaiting() {
            assert waiting.await(10, TimeUnit.SECONDS)
        }

        @Override
        boolean isAdmitted() {
            admitted.isDone()
        }

        @Override
        CompletionStage<Void> whenAdmitted() {
            def signalling = new SignallingFuture(waiting)
            admitted.whenComplete { ignored, error -> signalling.complete(null) }
            return signalling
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

    /**
     * Counts down once the request registered the callback its admission runs.
     */
    static class SignallingFuture extends CompletableFuture<Void> {
        private final CountDownLatch registered

        SignallingFuture(CountDownLatch registered) {
            this.registered = registered
        }

        @Override
        CompletableFuture<Void> thenRun(Runnable action) {
            def stage = super.thenRun(action)
            registered.countDown()
            return stage
        }
    }
}
