package io.micronaut.servlet.http.server

import spock.lang.Specification

class DevelopmentSessionStoreSpec extends Specification {

    void "an attribute whose writer fails with a linkage error is dropped and the rest of the session kept"() {
        when:
        Map<String, byte[]> serialized = DevelopmentSessionStore.serialize([before: 'kept', failing: new LinkageFailingWriter(), after: 'also kept'])

        then:
        serialized.keySet() == ['before', 'after'] as Set

        when:
        def saved = DevelopmentSessionStore.SavedSession.of('id', 1, System.currentTimeMillis(), 3600, serialized)

        then:
        DevelopmentSessionStore.deserialize(saved, getClass().classLoader) == [before: 'kept', after: 'also kept']
    }

    void "a healthy session is saved alongside one whose attribute writer fails"() {
        given:
        def store = new DevelopmentSessionStore()
        long now = System.currentTimeMillis()

        when:
        store.save('app', DevelopmentSessionStore.SavedSession.of('failing', now, now, 3600, DevelopmentSessionStore.serialize([failing: new LinkageFailingWriter()])))
        store.save('app', DevelopmentSessionStore.SavedSession.of('healthy', now, now, 3600, DevelopmentSessionStore.serialize([value: 'kept'])))

        then:
        store.sessions('app')*.id() as Set == ['failing', 'healthy'] as Set
        DevelopmentSessionStore.deserialize(store.sessions('app').find { it.id() == 'healthy' }, getClass().classLoader) == [value: 'kept']
    }

    void "the emptiness and the presence of a session are checked without removing those that expired"() {
        given:
        def store = new DevelopmentSessionStore()
        long now = System.currentTimeMillis()

        expect:
        store.isEmpty('app')
        !store.contains('app', 'short')

        when:
        store.save('app', DevelopmentSessionStore.SavedSession.of('short', now, now, 1, [:]))
        Thread.sleep(1_100)

        then: 'it expired, and is still there'
        !store.isEmpty('app')
        store.contains('app', 'short')

        when:
        def sessions = store.sessions('app')

        then: 'listing the sessions removes it'
        sessions.isEmpty()
        store.isEmpty('app')
        !store.contains('app', 'short')
    }

    void "a saved session does not show its id"() {
        expect:
        !DevelopmentSessionStore.SavedSession.of('secret-session-id', 1, 1, 0, [value: new byte[0]]).toString().contains('secret-session-id')
    }

    static class LinkageFailingWriter implements Serializable {
        private void writeObject(ObjectOutputStream out) throws IOException {
            throw new NoClassDefFoundError('example/Gone')
        }
    }
}
