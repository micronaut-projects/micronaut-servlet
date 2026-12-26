package io.micronaut.servlet.undertow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.servlet.http.server.DevelopmentSessionStore
import io.undertow.Undertow
import io.undertow.server.session.Session
import io.undertow.server.session.SessionListener
import io.undertow.servlet.Servlets
import io.undertow.servlet.api.DeploymentInfo
import io.undertow.servlet.api.DeploymentManager
import io.undertow.servlet.api.ServletInfo
import io.undertow.servlet.api.SessionPersistenceManager
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import spock.lang.Specification

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    void "a request for a session another one is still restoring is answered with a 503 rather than served without its attributes"() {
        given: 'a deployment that restores a session with an attribute that takes long to deserialize'
        DevelopmentSessionStore saved = newStore()
        long now = System.currentTimeMillis()
        saved.save('restoring', DevelopmentSessionStore.SavedSession.of('slow', now, now, 3600,
            DevelopmentSessionStore.serialize([user: new SlowAttribute(name: 'alice')])))
        SlowAttribute.started = new CountDownLatch(1)
        SlowAttribute.released = new CountDownLatch(1)
        def manager = deploy(saved)
        def undertow = start(manager)
        int port = port(undertow)

        when: 'one request restores the session, and another asks for it meanwhile'
        def restoring = requestUser(port)
        assert SlowAttribute.started.await(10, TimeUnit.SECONDS)
        def other = requestUser(port).get(10, TimeUnit.SECONDS)

        then: 'the other is told to retry once it waited, and is not served'
        other.statusCode() == 503
        other.headers().firstValue('Retry-After').orElse(null) == '1'
        other.body().contains('still being restored')
        !restoring.isDone()

        when: 'the session is restored'
        SlowAttribute.released.countDown()
        def first = restoring.get(10, TimeUnit.SECONDS)
        def retried = requestUser(port).get(10, TimeUnit.SECONDS)

        then: 'both are served with its attributes'
        first.statusCode() == 200
        first.body() == 'alice'
        retried.statusCode() == 200
        retried.body() == 'alice'

        cleanup:
        SlowAttribute.released?.countDown()
        undertow?.stop()
        manager?.stop()
        manager?.undeploy()
    }

    void "a session whose restore starts as that of another one ends is waited for"() {
        given: 'two saved sessions, the second restored slowly, and as the first one checks whether any is left'
        DevelopmentSessionStore saved = newStore()
        CompletableFuture<HttpResponse<String>> second = null
        int port = 0
        saved.@deployments.put('restoring', new ConcurrentHashMap<String, DevelopmentSessionStore.SavedSession>() {
            @Override
            boolean isEmpty() {
                if (second == null) {
                    second = requestUser(port)
                    assert SlowAttribute.started.await(10, TimeUnit.SECONDS)
                }
                return super.isEmpty()
            }
        })
        long now = System.currentTimeMillis()
        saved.save('restoring', DevelopmentSessionStore.SavedSession.of('quick', now, now, 3600,
            DevelopmentSessionStore.serialize([user: 'bob'])))
        saved.save('restoring', DevelopmentSessionStore.SavedSession.of('slow', now, now, 3600,
            DevelopmentSessionStore.serialize([user: new SlowAttribute(name: 'alice')])))
        SlowAttribute.started = new CountDownLatch(1)
        SlowAttribute.released = new CountDownLatch(1)
        def manager = deploy(saved)
        def undertow = start(manager)
        port = this.port(undertow)

        when: 'the first is restored, the second is being restored, and another request asks for it'
        def first = requestUser(port, 'quick').get(20, TimeUnit.SECONDS)
        def other = requestUser(port).get(10, TimeUnit.SECONDS)

        then: 'the other is told to retry rather than served without the attributes of the session'
        first.statusCode() == 200
        other.statusCode() == 503
        !second.isDone()

        when: 'the second is restored'
        SlowAttribute.released.countDown()

        then:
        second.get(10, TimeUnit.SECONDS).body() == 'alice'
        requestUser(port).get(10, TimeUnit.SECONDS).body() == 'alice'

        cleanup:
        SlowAttribute.released?.countDown()
        undertow?.stop()
        manager?.stop()
        manager?.undeploy()
    }

    void "an attribute that is not kept is logged with the type of the failure only"() {
        given:
        def logger = (Logger) LoggerFactory.getLogger(DevelopmentSessionStore)
        def level = logger.level
        def appender = new ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        logger.level = Level.DEBUG
        def saved = DevelopmentSessionStore.SavedSession.of('id', 1, System.currentTimeMillis(), 3600,
            DevelopmentSessionStore.serialize([read: new FailingReader()]))

        when:
        DevelopmentSessionStore.serialize([written: new FailingWriter()])
        DevelopmentSessionStore.deserialize(saved, getClass().classLoader)

        then:
        appender.list.size() == 2
        appender.list.every { it.throwableProxy == null }
        appender.list.every { it.formattedMessage.contains('java.lang.IllegalStateException') }
        appender.list.every { !it.formattedMessage.contains('the value') }

        cleanup:
        logger.detachAppender(appender)
        logger.level = level
    }

    private DeploymentManager deploy(DevelopmentSessionStore saved) {
        DeploymentInfo info = new DeploymentInfo().setDeploymentName('restoring').setContextPath('/').setClassLoader(getClass().classLoader)
            .addServlet(new ServletInfo('user', UserServlet).addMapping('/user'))
        new DevelopmentUndertowSessions(saved, Duration.ofMillis(100)).onCreated(Stub(BeanCreatedEvent) {
            getBean() >> info
        })
        def manager = Servlets.newContainer().addDeployment(info)
        manager.deploy()
        return manager
    }

    private static Undertow start(DeploymentManager manager) {
        def undertow = Undertow.builder().addHttpListener(0, 'localhost').setHandler(manager.start()).build()
        undertow.start()
        return undertow
    }

    private static int port(Undertow undertow) {
        return ((InetSocketAddress) undertow.listenerInfo[0].address).port
    }

    private static CompletableFuture<HttpResponse<String>> requestUser(int port, String session = 'slow') {
        return HttpClient.newHttpClient().sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:$port/user"))
            .header('Cookie', "JSESSIONID=$session").build(), HttpResponse.BodyHandlers.ofString())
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

    static class UserServlet extends HttpServlet {
        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
            def user = request.getSession(false)?.getAttribute('user')
            response.writer.write(user instanceof SlowAttribute ? user.name : user ?: 'none')
        }
    }

    /**
     * Deserializes once released.
     */
    static class SlowAttribute implements Serializable {
        static CountDownLatch started
        static CountDownLatch released
        String name

        private void readObject(ObjectInputStream stream) throws IOException, ClassNotFoundException {
            stream.defaultReadObject()
            started.countDown()
            released.await(30, TimeUnit.SECONDS)
        }
    }

    static class FailingWriter implements Serializable {
        private void writeObject(ObjectOutputStream out) throws IOException {
            throw new IllegalStateException('the value')
        }
    }

    static class FailingReader implements Serializable {
        private void readObject(ObjectInputStream stream) throws IOException, ClassNotFoundException {
            throw new IllegalStateException('the value')
        }
    }
}
