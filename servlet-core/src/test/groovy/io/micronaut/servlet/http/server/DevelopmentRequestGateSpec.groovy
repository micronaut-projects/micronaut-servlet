package io.micronaut.servlet.http.server

import io.micronaut.context.reload.RequestAdmission
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class DevelopmentRequestGateSpec extends Specification {

    void "without a launcher the default timeouts apply"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()

        expect:
        gate.holdTimeout() == Duration.ofSeconds(30)
        gate.drainTimeout() == Duration.ofSeconds(10)
    }

    void "a request is admitted to the running generation, which is idle once it retired and the request ended"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        DevelopmentRequestGate.Generation<String> generation = gate.start("first")

        when:
        def admitted = gate.admit { new Recorded() }

        then:
        admitted.is(generation)
        gate.current().served() == "first"

        when:
        CompletableFuture<Void> idle = gate.retire(generation)

        then:
        !idle.isDone()
        gate.current() == null
        !generation.enter()

        when:
        generation.exit()

        then:
        idle.isDone()
        generation.stop()
        !generation.stop()
    }

    void "a request that arrives between generations waits for the next one, or for the hold timeout"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.open()
        Recorded resumed = new Recorded()
        Recorded expired = new Recorded()

        when:
        def first = gate.admit { resumed }
        def second = gate.admit { expired }

        then:
        first == null
        second == null
        !resumed.resumed
        !expired.resumed

        when: "one waits past the hold timeout"
        gate.expire(expired)

        then:
        expired.rejected.startsWith("The application is restarting")

        when: "the next generation starts"
        gate.start("next")

        then:
        resumed.resumed
        expired.resumed == false
    }

    void "a request that arrives while the gate is closed is answered at once, and the held ones as it closes"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        Recorded closed = new Recorded()

        when:
        gate.admit { closed }

        then:
        closed.rejected == "The application is not running"

        when:
        gate.open()
        Recorded held = new Recorded()
        gate.admit { held }
        def generation = gate.start("running")
        gate.retire(generation)
        Recorded heldAgain = new Recorded()
        gate.admit { heldAgain }
        def running = gate.close("The application stopped")

        then:
        held.resumed
        heldAgain.rejected == "The application stopped"
        running == null

        when: "closing while a generation runs retires it"
        gate.open()
        def last = gate.start("last")

        then:
        gate.close("The application stopped").is(last)
        !last.enter()
    }

    void "while a batch of changes is in progress requests are held until it is admitted"() {
        given:
        Launcher launcher = new Launcher()
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        def generation = gate.start("running")
        Recorded waiting = new Recorded()

        expect:
        gate.holdTimeout() == Duration.ofMillis(200)
        gate.drainTimeout() == Duration.ofMillis(50)

        when:
        def admitted = gate.admit { waiting }

        then:
        admitted == null
        !waiting.resumed

        when:
        launcher.batch.complete(null)

        then:
        waiting.resumed
        waiting.entered.is(generation)
    }

    void "a request held for a batch of changes that is admitted while no generation runs waits for the next one as the same request"() {
        given:
        Launcher launcher = new Launcher()
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        gate.open()
        int created = 0
        Recorded waiting = new Recorded()

        when:
        def admitted = gate.admit { created++; waiting }
        launcher.batch.complete(null)

        then: "not resumed to go through the gate again, where it would be held anew"
        admitted == null
        created == 1
        !waiting.resumed
        waiting.rejected == null

        when:
        def next = gate.start("next")

        then: "resumed on the generation that counted it"
        waiting.resumed
        waiting.entered.is(next)
        !next.retire().isDone()
    }

    void "a request held for a batch of changes and then for the next generation waits for the hold timeout in all"() {
        given:
        Launcher launcher = new Launcher(Duration.ofMillis(500))
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        gate.open()
        Timed waiting = new Timed(gate)

        when: "the batch is admitted after most of the hold timeout, while no generation runs"
        long start = System.nanoTime()
        gate.admit { waiting }
        Thread.start { waiting.await() }
        Thread.sleep(400)
        launcher.batch.complete(null)
        String answer = waiting.outcome.get(5, TimeUnit.SECONDS)
        Duration waited = Duration.ofNanos(System.nanoTime() - start)

        then: "answered with a 503 at the hold timeout, counted from the time it was held, rather than after another one"
        answer.startsWith("503 The application is restarting")
        waited >= Duration.ofMillis(500)
        waited < Duration.ofMillis(850)

        when: "the next generation starts"
        def next = gate.start("next")

        then:
        next.retire().isDone()
    }

    void "a request held for a batch of changes is answered with a 503 as the gate closes, and the batch keeps it no more"() {
        given:
        Launcher launcher = new Launcher()
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        def running = gate.start("running")
        Recorded waiting = new Recorded()

        when:
        gate.admit { waiting }
        gate.close("The application stopped")

        then:
        waiting.rejected == "The application stopped"
        !waiting.resumed
        gate.@admitting.isEmpty()

        when: "the batch is admitted afterwards"
        launcher.batch.complete(null)

        then:
        !waiting.resumed
        running.retire().isDone()
    }

    void "a request that arrives while a batch of changes is in progress and the gate is closed is answered with a 503 at once"() {
        given:
        Launcher launcher = new Launcher()
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        gate.open()
        gate.start("running")
        gate.close("The application stopped")
        Recorded late = new Recorded()

        when:
        def admitted = gate.admit { late }

        then:
        admitted == null
        late.rejected == "The application is not running"
        !late.resumed
    }

    void "a request held for a batch of changes past the hold timeout is not resumed once the batch is admitted"() {
        given:
        Launcher launcher = new Launcher()
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        def running = gate.start("running")
        Recorded expired = new Recorded()

        when:
        gate.admit { expired }
        gate.expire(expired)
        launcher.batch.complete(null)

        then:
        expired.rejected.startsWith("The application is restarting")
        !expired.resumed
        gate.@admitting.isEmpty()
        running.retire().isDone()
    }

    void "a request held for a batch of changes that is admitted past the hold timeout, ahead of a late timeout, is answered with a 503"() {
        given:
        Launcher launcher = new Launcher(Duration.ofMillis(50))
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        def running = gate.start("running")
        Recorded late = new Recorded()

        when: "the hold timeout passes, and the timeout of the caller has yet to run as the batch is admitted"
        gate.admit { late }
        Thread.sleep(100)
        launcher.batch.complete(null)

        then: "the running generation does not serve it, and counts it no more"
        late.rejected.startsWith("The application is restarting")
        !late.resumed
        running.retire().isDone()
    }

    void "a request held for the next generation that starts past the hold timeout, ahead of a late timeout, is answered with a 503"() {
        given:
        Launcher launcher = new Launcher(Duration.ofMillis(50))
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        launcher.batch.complete(null)
        gate.open()
        Recorded late = new Recorded()

        when: "the hold timeout passes, and the timeout of the caller has yet to run as the next generation starts"
        gate.admit { late }
        Thread.sleep(100)
        def next = gate.start("next")

        then: "the next generation does not serve it, and counts it no more"
        late.rejected.startsWith("The application is restarting")
        !late.resumed
        next.retire().isDone()
    }

    void "a request held for a batch of changes that is admitted past the hold timeout while no generation runs is answered with a 503 rather than held again"() {
        given:
        Launcher launcher = new Launcher(Duration.ofMillis(50))
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        gate.open()
        Recorded late = new Recorded()

        when: "the hold timeout passes, and the timeout of the caller has yet to run as the batch is admitted"
        gate.admit { late }
        Thread.sleep(100)
        launcher.batch.complete(null)

        then:
        late.rejected.startsWith("The application is restarting")
        !late.resumed
        gate.@held.isEmpty()
    }

    void "a request that expires as it is about to be held for the next generation is not kept"() {
        given:
        Launcher launcher = new Launcher(Duration.ofSeconds(30))
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.admission(launcher)
        gate.open()
        Recorded expired = new Recorded()
        gate.admit { expired }

        when: "the timeout of the caller runs between the check of the hold timeout and the hold"
        launcher.onHoldTimeout = { gate.expire(expired) }
        launcher.batch.complete(null)

        then:
        launcher.onHoldTimeout == null
        expired.rejected.startsWith("The application is restarting")
        gate.@held.isEmpty()
        gate.@admitting.isEmpty()
    }

    void "a request handed over to a busy thread is answered with a 503 at the hold timeout"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.open()
        HandedOver waiting = new HandedOver()
        gate.admit { waiting }

        when: "the next generation starts, and no thread takes the request before the timeout"
        def next = gate.start("next")

        then: "not claimed yet, which would cancel its timeout"
        waiting.task != null
        !waiting.claimedNow
        !waiting.resumed

        when:
        gate.expire(waiting)

        then: "a restart does not wait for it, though no thread took it yet"
        waiting.rejected.startsWith("The application is restarting")
        next.retire().isDone()

        when: "a thread takes it afterwards"
        waiting.task.run()

        then: "it is not served"
        !waiting.resumed
    }

    void "a request that expired before a thread took it ends its count once"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.open()
        HandedOver waiting = new HandedOver()
        gate.admit { waiting }
        def next = gate.start("next")
        gate.admit { new Recorded() }

        when: "the request expires, and a thread takes it, while another one is in flight"
        gate.expire(waiting)
        waiting.task.run()

        then: "the generation still counts the other one"
        def idle = next.retire()
        !idle.isDone()

        when:
        next.exit()

        then:
        idle.isDone()
    }

    void "a request no thread takes over is answered with a 503 and counted no more"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        gate.open()
        HandedOver refused = new HandedOver(taken: false)
        gate.admit { refused }

        when:
        def next = gate.start("next")

        then:
        refused.rejected == "The server is stopping"
        !refused.resumed
        next.retire().isDone()
    }

    void "a generation with a request in flight is drained for the drain timeout at most"() {
        given:
        DevelopmentRequestGate<String> gate = new DevelopmentRequestGate<>()
        Launcher launcher = new Launcher()
        launcher.batch.complete(null)
        gate.admission(launcher)
        def generation = gate.start("running")
        gate.admit { new Recorded() }

        when:
        long start = System.nanoTime()
        gate.drain(generation)

        then:
        Duration.ofNanos(System.nanoTime() - start) >= Duration.ofMillis(50)
        gate.current() == null
    }

    void "an action runs with the loader of the owner and the previous loader is restored"() {
        given:
        ClassLoader before = Thread.currentThread().contextClassLoader
        ClassLoader other = new URLClassLoader(new URL[0], null)
        Thread.currentThread().contextClassLoader = other

        when:
        ClassLoader during = DevelopmentRequestGate.withLoaderOf(DevelopmentRequestGate) { Thread.currentThread().contextClassLoader }

        then:
        during.is(DevelopmentRequestGate.classLoader)
        Thread.currentThread().contextClassLoader.is(other)

        cleanup:
        Thread.currentThread().contextClassLoader = before
    }

    static class Recorded extends DevelopmentRequestGate.HeldRequest<String> {
        volatile boolean resumed
        volatile DevelopmentRequestGate.Generation<String> entered
        volatile String rejected

        @Override
        protected void resume(DevelopmentRequestGate.Generation<String> entered) {
            this.resumed = true
            this.entered = entered
        }

        @Override
        protected void reject(String message) {
            this.rejected = message
        }
    }

    /**
     * A request handed over to a thread that runs its task later, or refuses it.
     */
    static class HandedOver extends Recorded {
        boolean taken = true
        boolean claimedNow
        Runnable task

        @Override
        protected boolean handOver(Runnable task) {
            this.task = task
            return taken
        }

        @Override
        protected void claimed() {
            claimedNow = true
        }
    }

    /**
     * A request held as a container holds one on its thread: it waits for the hold timeout once, from the time it was
     * held, and is answered with a 503 past it.
     */
    static class Timed extends DevelopmentRequestGate.HeldRequest<String> {
        final DevelopmentRequestGate<String> gate
        final CompletableFuture<String> outcome = new CompletableFuture<>()

        Timed(DevelopmentRequestGate<String> gate) {
            this.gate = gate
        }

        void await() {
            try {
                outcome.get(gate.holdTimeout().toMillis(), TimeUnit.MILLISECONDS)
            } catch (TimeoutException ignored) {
                gate.expire(this)
            }
        }

        @Override
        protected void resume(DevelopmentRequestGate.Generation<String> entered) {
            entered.exit()
            outcome.complete("200 " + entered.served())
        }

        @Override
        protected void reject(String message) {
            outcome.complete("503 " + message)
        }
    }

    static class Launcher implements RequestAdmission {
        final CompletableFuture<Void> batch = new CompletableFuture<>()
        final Duration hold
        /**
         * Runs once, as the gate next asks for the hold timeout.
         */
        Runnable onHoldTimeout

        Launcher(Duration hold = Duration.ofMillis(200)) {
            this.hold = hold
        }

        @Override
        boolean isAdmitted() {
            batch.isDone()
        }

        @Override
        CompletionStage<Void> whenAdmitted() {
            batch
        }

        @Override
        Duration holdTimeout() {
            Runnable action = onHoldTimeout
            onHoldTimeout = null
            action?.run()
            hold
        }

        @Override
        Duration drainTimeout() {
            Duration.ofMillis(50)
        }
    }
}
