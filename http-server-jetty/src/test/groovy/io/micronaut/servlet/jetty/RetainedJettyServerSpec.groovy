package io.micronaut.servlet.jetty

import org.eclipse.jetty.util.thread.Scheduler
import spock.lang.Specification

import java.util.concurrent.atomic.AtomicBoolean

class RetainedJettyServerSpec extends Specification {

    void "a timeout armed after the request was claimed is cancelled at once"() {
        given:
        def held = new RetainedJettyServer.HeldRequest(new RetainedJettyServer(), null, null, null)
        def cancelled = new AtomicBoolean()

        when:
        held.claim()
        held.arm({ cancelled.set(true); true } as Scheduler.Task)

        then:
        cancelled.get()
    }

    void "a timeout armed before the request is claimed is cancelled by the claim"() {
        given:
        def held = new RetainedJettyServer.HeldRequest(new RetainedJettyServer(), null, null, null)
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
}
