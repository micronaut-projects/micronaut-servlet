package io.micronaut.servlet.http.server

import io.micronaut.context.reload.RequestAdmission
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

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

    static class Launcher implements RequestAdmission {
        final CompletableFuture<Void> batch = new CompletableFuture<>()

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
            Duration.ofMillis(200)
        }

        @Override
        Duration drainTimeout() {
            Duration.ofMillis(50)
        }
    }
}
