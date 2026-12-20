package io.micronaut.servlet.tomcat

import io.micronaut.servlet.http.server.DevelopmentSessionStore
import org.apache.catalina.core.StandardContext
import org.apache.catalina.session.StandardSession
import spock.lang.Specification

class DevelopmentSessionManagerSpec extends Specification {

    private static final int HOUR = 3600

    void "a long request followed by a restart keeps the expiry deadline when the idle time counts from the start of a request"() {
        given:
        def store = newStore()
        long start = System.currentTimeMillis() - 120_000
        long end = start + 60_000
        def manager = newManager(store, true)
        longRequest(session(manager, 'long'), start, end)

        when:
        manager.unload()

        then: 'Tomcat counts the idle time from the start of the request'
        def saved = store.sessions('/app').find { it.id() == 'long' }
        saved.lastAccessedTime() == start
        saved.expiresAt() == start + HOUR * 1000L

        when:
        def restoring = newManager(store, true)
        restoring.load()
        def restored = (StandardSession) restoring.findSession('long')

        then:
        restored.getLastAccessedTimeInternal() == start
        restored.getIdleTimeInternal() >= System.currentTimeMillis() - start - 1_000
        restored.getMaxInactiveInterval() == HOUR
    }

    void "a long request followed by a restart keeps the expiry deadline when the idle time counts from the end of a request"() {
        given:
        def store = newStore()
        long start = System.currentTimeMillis() - 120_000
        long end = start + 60_000
        def manager = newManager(store, false)
        longRequest(session(manager, 'long'), start, end)

        when:
        manager.unload()

        then: 'Tomcat counts the idle time from the end of the request'
        def saved = store.sessions('/app').find { it.id() == 'long' }
        saved.lastAccessedTime() == end
        saved.expiresAt() == end + HOUR * 1000L

        when:
        def restoring = newManager(store, false)
        restoring.load()
        def restored = (StandardSession) restoring.findSession('long')

        then:
        restored.getThisAccessedTimeInternal() == end
        restored.getIdleTimeInternal() < System.currentTimeMillis() - start - 30_000
    }

    void "a healthy session survives a restart alongside one with an attribute whose writer fails with a linkage error"() {
        given:
        def store = newStore()
        def manager = newManager(store, false)
        session(manager, 'failing').setAttribute('failing', new LinkageFailingWriter())
        session(manager, 'failing').setAttribute('value', 'kept with the failing one')
        session(manager, 'healthy').setAttribute('value', 'kept')

        when:
        manager.unload()
        def restoring = newManager(store, false)
        restoring.load()

        then:
        restoring.findSession('healthy').session.getAttribute('value') == 'kept'
        restoring.findSession('failing').session.getAttribute('value') == 'kept with the failing one'
        restoring.findSession('failing').session.getAttribute('failing') == null
    }

    void "a session invalidated before the restart is not restored"() {
        given:
        def store = newStore()
        def manager = newManager(store, false)
        session(manager, 'invalidated').setAttribute('value', 'secret')
        session(manager, 'invalidated').expire()

        when:
        manager.unload()

        then:
        store.isEmpty('/app')
    }

    private static DevelopmentSessionStore newStore() {
        def constructor = DevelopmentSessionStore.getDeclaredConstructor()
        constructor.accessible = true
        return constructor.newInstance()
    }

    private static DevelopmentSessionManager newManager(DevelopmentSessionStore store, boolean lastAccessAtStart) {
        def manager = new DevelopmentSessionManager(store, DevelopmentSessionManagerSpec.classLoader)
        manager.sessionLastAccessAtStart = lastAccessAtStart
        def context = new StandardContext()
        context.name = '/app'
        context.manager = manager
        return manager
    }

    private static StandardSession session(DevelopmentSessionManager manager, String id) {
        def existing = (StandardSession) manager.findSession(id)
        if (existing != null) {
            return existing
        }
        def session = (StandardSession) manager.createEmptySession()
        session.valid = true
        session.creationTime = System.currentTimeMillis() - 600_000
        session.maxInactiveInterval = HOUR
        session.setId(id, false)
        return session
    }

    /**
     * What {@link StandardSession#access()} and {@link StandardSession#endAccess()} leave of a request from start to end.
     */
    private static void longRequest(StandardSession session, long start, long end) {
        session.@thisAccessedTime = start
        if (session.@lastAccessAtStart) {
            session.@lastAccessedTime = start
            session.@thisAccessedTime = end
        } else {
            session.@thisAccessedTime = end
            session.@lastAccessedTime = end
        }
    }

    static class LinkageFailingWriter implements Serializable {
        private void writeObject(ObjectOutputStream out) throws IOException {
            throw new NoClassDefFoundError('example/Gone')
        }
    }
}
