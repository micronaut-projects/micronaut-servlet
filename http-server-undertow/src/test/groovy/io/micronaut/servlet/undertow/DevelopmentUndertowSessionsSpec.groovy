package io.micronaut.servlet.undertow

import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.servlet.http.server.DevelopmentSessionStore
import io.undertow.server.session.Session
import io.undertow.server.session.SessionListener
import io.undertow.servlet.api.DeploymentInfo
import io.undertow.servlet.api.SessionPersistenceManager
import spock.lang.Specification

class DevelopmentUndertowSessionsSpec extends Specification {

    DevelopmentSessionStore store = newStore()
    DeploymentInfo deployment = new DeploymentInfo().setDeploymentName('app')

    def setup() {
        new DevelopmentUndertowSessions(store).onCreated(Stub(BeanCreatedEvent) {
            getBean() >> deployment
        })
    }

    void "a live session is saved"() {
        given:
        def current = session('live')
        listener().sessionCreated(current, null)

        when:
        persist('live')

        then:
        store.contains('app', 'live')
    }

    void "a session invalidated before it is persisted is not saved"() {
        given:
        def current = session('invalidated')
        listener().sessionCreated(current, null)
        listener().sessionDestroyed(current, null, SessionListener.SessionDestroyedReason.INVALIDATED)

        when:
        persist('invalidated')

        then:
        store.isEmpty('app')
    }

    void "a session invalidated while it is persisted is not saved"() {
        given:
        def current = session('invalidated', {
            listener().sessionDestroyed(it, null, SessionListener.SessionDestroyedReason.INVALIDATED)
        })
        listener().sessionCreated(current, null)

        when:
        persist('invalidated')

        then:
        store.isEmpty('app')
    }

    void "a session invalidated after it was persisted is removed from the store"() {
        given:
        def current = session('invalidated')
        listener().sessionCreated(current, null)
        persist('invalidated')

        expect:
        store.contains('app', 'invalidated')

        when:
        listener().sessionDestroyed(current, null, SessionListener.SessionDestroyedReason.INVALIDATED)

        then:
        store.isEmpty('app')
    }

    void "a session destroyed as the deployment is undeployed stays saved"() {
        given:
        def current = session('undeployed')
        listener().sessionCreated(current, null)
        persist('undeployed')

        when:
        listener().sessionDestroyed(current, null, SessionListener.SessionDestroyedReason.UNDEPLOY)

        then:
        store.contains('app', 'undeployed')
    }

    void "a session whose id changed is not saved under its former id"() {
        given:
        def current = session('former')
        listener().sessionCreated(current, null)
        persist('former')
        def changed = session('changed')

        when:
        listener().sessionIdChanged(changed, 'former')

        then:
        !store.contains('app', 'former')
    }

    private Session session(String id, Closure<?> onAccess = {}) {
        Session session = Stub(Session)
        session.getId() >> id
        session.getCreationTime() >> {
            onAccess.call(session)
            System.currentTimeMillis()
        }
        session.getLastAccessedTime() >> System.currentTimeMillis()
        session.getMaxInactiveInterval() >> 3600
        return session
    }

    private SessionListener listener() {
        return (SessionListener) deployment.sessionPersistenceManager
    }

    private void persist(String id) {
        deployment.sessionPersistenceManager.persistSessions('app', [
            (id): new SessionPersistenceManager.PersistentSession(new Date(System.currentTimeMillis() + 3_600_000), [user: 'alice'])
        ])
    }

    private static DevelopmentSessionStore newStore() {
        def constructor = DevelopmentSessionStore.getDeclaredConstructor()
        constructor.accessible = true
        return constructor.newInstance()
    }
}
