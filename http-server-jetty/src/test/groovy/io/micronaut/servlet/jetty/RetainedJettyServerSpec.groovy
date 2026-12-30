package io.micronaut.servlet.jetty

import io.micronaut.context.reload.RequestAdmission
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.RequestLog
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.component.AbstractLifeCycle
import org.eclipse.jetty.util.thread.QueuedThreadPool
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler
import org.eclipse.jetty.util.thread.Scheduler
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RetainedJettyServerSpec extends Specification {

    /**
     * A hold timeout no test waits for, longer than the idle timeout of the connections.
     */
    private static final Duration HOLD = Duration.ofSeconds(60)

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

    void "a generation that cannot start is stopped, and a request held meanwhile is served by the next one"() {
        given: 'a kept server whose generation retired, and a request waiting for the next one'
        def scheduler = new SignallingScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        def generation = retained.start()
        retained.admission(admitted(HOLD))
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        def response = send(first)
        assert scheduler.awaitHeld()

        when: 'the next generation cannot start, nor stop cleanly'
        def failing = server(new QueuedThreadPool(), 'failing')
        def handlerStopped = new AtomicBoolean()
        def log = new RecordingLog()
        failing.requestLog = log
        failing.handler = new Handler.Abstract() {
            @Override
            protected void doStart() throws Exception {
                throw new IllegalStateException('cannot start')
            }

            @Override
            protected void doStop() throws Exception {
                handlerStopped.set(true)
                throw new IllegalStateException('cannot stop')
            }

            @Override
            boolean handle(Request request, Response res, Callback callback) throws Exception {
                return false
            }
        }
        retained.serve(failing, true)
        retained.start()

        then: 'the failure to start is the one reported, and neither its handlers nor its request log stay started'
        def e = thrown(IllegalStateException)
        e.message == 'cannot start'
        handlerStopped.get()
        log.stopped
        !log.running
        first.running
        !response.done

        when: 'the change is corrected'
        retained.serve(server(new QueuedThreadPool(), 'second'), true)
        retained.start()

        then:
        response.get(10, TimeUnit.SECONDS).body() == 'second'

        cleanup:
        retained.close()
    }

    void "a generation whose request does not finish within the drain timeout is stopped anyway"() {
        given:
        def entered = new CountDownLatch(1)
        def finish = new CountDownLatch(1)
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), { Request request, Response res, Callback callback ->
            entered.countDown()
            finish.await(30, TimeUnit.SECONDS)
            callback.succeeded()
            return true
        })
        def handler = first.handler
        retained.serve(first, true)
        def generation = retained.start()
        retained.admission(admitted(HOLD))
        def response = send(first)
        assert entered.await(10, TimeUnit.SECONDS)

        when:
        retained.stop(generation)

        then: 'its handlers are stopped while the request is still in flight, and the server is kept'
        !response.done
        handler.stopped
        first.running

        cleanup:
        finish.countDown()
        retained.close()
    }

    void "a request held as the application stops is answered with a 503"() {
        given:
        def scheduler = new SignallingScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        def generation = retained.start()
        retained.admission(admitted(HOLD))
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        def response = send(first)
        assert scheduler.awaitHeld()

        when:
        retained.close()
        def answer = response.get(10, TimeUnit.SECONDS)

        then:
        answer.statusCode() == 503
        answer.body() == 'The application stopped'
        answer.headers().firstValue('Retry-After').orElse(null) == '1'
        first.stopped
        !retained.holds(first)
    }

    void "a request waiting for a batch of changes as the application stops is answered with a 503"() {
        given: 'a request held while a batch compiles'
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first')
        retained.serve(first, true)
        retained.start()
        def admission = new TestAdmission(HOLD)
        retained.admission(admission)
        def response = send(first)
        admission.awaitWaiting()

        when: 'the application stops before the batch is admitted'
        retained.close()
        def answer = response.get(10, TimeUnit.SECONDS)

        then:
        !admission.admitted
        answer.statusCode() == 503
        answer.body() == 'The application stopped'
        answer.headers().firstValue('Retry-After').orElse(null) == '1'

        when: 'the batch is admitted after all'
        admission.admit()
        admission.callback.get(10, TimeUnit.SECONDS)

        then: 'its callback finds nothing left to do'
        noExceptionThrown()
    }

    void "a generation that listens elsewhere replaces the kept server"() {
        given:
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first')
        retained.serve(first, true)
        retained.stop(retained.start())
        def second = server(new QueuedThreadPool(), 'second')
        ((ServerConnector) second.connectors[0]).host = '127.0.0.1'

        when:
        def running = retained.serve(second, true)
        retained.start()

        then:
        running.is(second)
        retained.holds(second)
        !retained.holds(first)
        first.stopped
        send(second).get(10, TimeUnit.SECONDS).body() == 'second'

        cleanup:
        retained.close()
    }

    void "each generation logs its own requests, with a request log that starts and stops with it"() {
        given:
        def conditions = new PollingConditions(timeout: 10)
        def retained = new RetainedJettyServer()
        def firstLog = new RecordingLog()
        def first = server(new QueuedThreadPool(), 'first')
        first.requestLog = firstLog
        retained.serve(first, true)

        when:
        def generation = retained.start()

        then:
        firstLog.running
        send(first, '/one').get(10, TimeUnit.SECONDS).body() == 'first'
        conditions.eventually {
            assert firstLog.paths == ['/one']
        }

        when: 'the next generation runs on the kept server'
        def secondLog = new RecordingLog()
        def second = server(new QueuedThreadPool(), 'second')
        second.requestLog = secondLog
        retained.stop(generation)
        def running = retained.serve(second, true)
        retained.start()

        then:
        running.is(first)
        firstLog.stopped
        secondLog.running
        send(first, '/two').get(10, TimeUnit.SECONDS).body() == 'second'
        conditions.eventually {
            assert secondLog.paths == ['/two']
        }
        firstLog.paths == ['/one']

        cleanup:
        retained.close()
    }

    void "a held request the next generation #outcome is answered with a #status"() {
        given:
        def scheduler = new SignallingScheduler()
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), 'first', scheduler)
        retained.serve(first, true)
        def generation = retained.start()
        retained.admission(admitted(HOLD))
        retained.retire(generation).get(10, TimeUnit.SECONDS)
        def response = send(first)
        assert scheduler.awaitHeld()

        when:
        retained.serve(server(new QueuedThreadPool(), handling), true)
        def next = retained.start()

        then:
        response.get(10, TimeUnit.SECONDS).statusCode() == status

        and: 'it no longer counts as in flight'
        retained.retire(next).get(10, TimeUnit.SECONDS) == null

        cleanup:
        retained.close()

        where:
        outcome           | status | handling
        'does not handle' | 404    | { Request request, Response res, Callback callback -> false }
        'fails to handle' | 500    | { Request request, Response res, Callback callback -> throw new IllegalStateException('expected') }
    }

    void "a request held for a batch that the running generation #outcome is answered with a #status"() {
        given:
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), handling)
        retained.serve(first, true)
        def generation = retained.start()
        def admission = new TestAdmission(HOLD)
        retained.admission(admission)
        def response = send(first)
        admission.awaitWaiting()

        when:
        admission.admit()

        then:
        response.get(10, TimeUnit.SECONDS).statusCode() == status

        and: 'it no longer counts as in flight'
        retained.retire(generation).get(10, TimeUnit.SECONDS) == null

        cleanup:
        retained.close()

        where:
        outcome           | status | handling
        'does not handle' | 404    | { Request request, Response res, Callback callback -> false }
        'fails to handle' | 500    | { Request request, Response res, Callback callback -> throw new IllegalStateException('expected') }
    }

    void "a request whose handler reports a failure no longer counts as in flight"() {
        given:
        def retained = new RetainedJettyServer()
        def first = server(new QueuedThreadPool(), { Request request, Response response, Callback callback ->
            callback.failed(new IllegalStateException('expected'))
            return true
        })
        retained.serve(first, true)
        def generation = retained.start()

        expect:
        send(first).get(10, TimeUnit.SECONDS).statusCode() == 500
        retained.retire(generation).get(10, TimeUnit.SECONDS) == null

        cleanup:
        retained.close()
    }

    void "a server no generation staged its handlers in does not start"() {
        when:
        new RetainedJettyServer().start()

        then:
        thrown(IllegalStateException)
    }

    private static CompletableFuture<HttpResponse<String>> send(Server server, String path = '/') {
        int port = ((ServerConnector) server.connectors[0]).localPort
        return HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
    }

    /**
     * The admission of a launcher with no batch in progress, which only carries the timeouts.
     */
    private static TestAdmission admitted(Duration holdTimeout) {
        def admission = new TestAdmission(holdTimeout)
        admission.admit()
        return admission
    }

    private static Server server(QueuedThreadPool pool, Closure<Boolean> handling) {
        def server = server(pool, '')
        server.handler = new Handler.Abstract() {
            @Override
            boolean handle(Request request, Response response, Callback callback) throws Exception {
                return handling.call(request, response, callback)
            }
        }
        return server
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

    /**
     * Tells when the hold timeout of a request is scheduled, once the request waits for the next generation.
     */
    static class SignallingScheduler extends ScheduledExecutorScheduler {
        private final CountDownLatch held = new CountDownLatch(1)

        boolean awaitHeld() {
            held.await(10, TimeUnit.SECONDS)
        }

        @Override
        Scheduler.Task schedule(Runnable task, long delay, TimeUnit unit) {
            // told from the idle timeouts of the connections, which are shorter
            if (unit.toMillis(delay) > HOLD.toMillis() - 10_000) {
                held.countDown()
            }
            super.schedule(task, delay, unit)
        }
    }

    static class RecordingLog extends AbstractLifeCycle implements RequestLog {
        final List<String> paths = new CopyOnWriteArrayList<>()

        @Override
        void log(Request request, Response response) {
            paths.add(request.httpURI.path)
        }
    }

    static class TestAdmission implements RequestAdmission {
        private final Duration holdTimeout
        private final CompletableFuture<Void> admitted = new CompletableFuture<>()
        private final CountDownLatch waiting = new CountDownLatch(1)
        private volatile SignallingFuture signalling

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

        /**
         * The outcome of the callback a waiting request registered.
         */
        CompletableFuture<Void> getCallback() {
            signalling.callback
        }

        @Override
        boolean isAdmitted() {
            admitted.isDone()
        }

        @Override
        CompletionStage<Void> whenAdmitted() {
            def future = new SignallingFuture(waiting)
            signalling = future
            admitted.whenComplete { ignored, error -> future.complete(null) }
            return future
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
        private volatile CompletableFuture<Void> callback

        SignallingFuture(CountDownLatch registered) {
            this.registered = registered
        }

        @Override
        CompletableFuture<Void> thenRun(Runnable action) {
            def stage = super.thenRun(action)
            callback = stage
            registered.countDown()
            return stage
        }
    }
}
