package io.micronaut.servlet.http

import io.micronaut.context.ApplicationContext
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import org.reactivestreams.Processor
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.scheduler.Schedulers
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class JsonChunkParserSpec extends Specification {

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run()

    @Shared
    JsonMapper jsonMapper = context.getBean(JsonMapper)

    void "the nodes of a chunk are published at the demand of the subscriber, and the next chunk is read only once they are taken"() {
        given:
        AtomicInteger read = new AtomicInteger()
        Flux<byte[]> body = Flux.fromIterable(['[{"n":1},{"n":2},{"n":3}', ',{"n":4},{"n":5}', ']'])
                .map { read.incrementAndGet(); it.getBytes(StandardCharsets.UTF_8) }
        Collector collector = new Collector()

        when:
        values(body).subscribe(collector)

        then: "one node is taken: the first chunk is parsed, and the second is not read"
        collector.received == [1]
        read.get() == 1
        !collector.completed

        when:
        collector.request(2)

        then: "the first chunk's nodes are taken: the second chunk is read and parsed, and the third is not read"
        collector.received == [1, 2, 3]
        read.get() == 2
        !collector.completed

        when:
        collector.request(Long.MAX_VALUE)

        then:
        collector.received == [1, 2, 3, 4, 5]
        read.get() == 3
        collector.completed
    }

    void "a JSON stream is parsed value by value"() {
        expect:
        values(chunks('{"n":1}\n{"n"', ':2}\n{"n":3}')).collectList().block() == [1, 2, 3]
    }

    void "an empty body has no node"() {
        expect:
        values(Flux.empty()).collectList().block() == []
    }

    void "an array the body does not close fails at its end"() {
        when:
        values(chunks('[{"n":1},', '{"n":2}')).collectList().block()

        then:
        thrown(Exception)
    }

    void "malformed JSON fails after the values parsed before it, in the same chunk too"() {
        given:
        List<Integer> received = []

        when:
        values(chunks('[{"n":1},', '{"n":2},{"n":}]')).doOnNext { received << it }.collectList().block()

        then:
        thrown(Exception)
        received == [1, 2]
    }

    void "the end is published once the last node is taken, without more demand"() {
        given:
        Collector collector = new Collector()

        when:
        values(chunks('[{"n":1}', ']')).subscribe(collector)

        then:
        collector.received == [1]
        collector.completed
    }

    void "the nodes and the completion a parser emits after the end of the body are published"() {
        given:
        RecordingParser parser = new RecordingParser()
        Collector collector = new Collector()

        when:
        parse(parser, chunks('1', '2')).subscribe(collector)
        collector.request(Long.MAX_VALUE)

        then: "the parser was given the whole body, and has yet to emit"
        parser.signals == ['1', '2', 'complete']
        collector.received == []
        !collector.completed

        when:
        parser.emit(1)

        then:
        collector.received == [1]
        !collector.completed

        when:
        parser.emit(2)
        parser.downstream.onComplete()

        then:
        collector.received == [1, 2]
        collector.completed
    }

    void "the failure a parser emits after the end of the body is published"() {
        given:
        RecordingParser parser = new RecordingParser()
        Collector collector = new Collector()

        when:
        parse(parser, chunks('1')).subscribe(collector)
        collector.request(Long.MAX_VALUE)
        parser.emit(1)

        then:
        parser.signals == ['1', 'complete']
        collector.received == [1]
        collector.failure == null

        when:
        parser.downstream.onError(new IllegalStateException('late'))

        then:
        collector.failure.message == 'late'
        !collector.completed
    }

    void "a parser that ends as it is subscribed to ends the publisher after its subscription"() {
        given:
        RecordingParser parser = new RecordingParser(endsAtOnce: true)
        List<String> signals = []

        when:
        JsonChunkParser.parse(mapper(parser), chunks('1')).subscribe(new Subscriber<JsonNode>() {
            @Override
            void onSubscribe(Subscription subscription) {
                signals << 'subscribe'
                subscription.request(1)
            }

            @Override
            void onNext(JsonNode node) {
                signals << 'next'
            }

            @Override
            void onError(Throwable t) {
                signals << 'error'
            }

            @Override
            void onComplete() {
                signals << 'complete'
            }
        })

        then:
        signals == ['subscribe', 'complete']
        parser.signals == []
    }

    void "the next chunk is read once the parser is done with the previous one and its nodes are taken"() {
        given: "a parser that asks for one chunk at a time, and parses it later"
        RecordingParser parser = new RecordingParser(demand: 1)
        Collector collector = new Collector()
        AtomicInteger read = new AtomicInteger()

        when: "the subscriber waits for nodes, and the parser has yet to emit any"
        parse(parser, chunks('1', '2', '3').doOnNext { read.incrementAndGet() }).subscribe(collector)

        then:
        parser.signals == ['1']
        read.get() == 1

        when: "it emits more than the subscriber takes, and asks for the next chunk"
        parser.emit(1)
        parser.emit(2)
        parser.input.request(1)

        then:
        collector.received == [1]
        read.get() == 1

        when:
        collector.request(1)

        then:
        collector.received == [1, 2]
        parser.signals == ['1', '2']
        read.get() == 2
    }

    void "a parser that cancels its input before the body is subscribed to reads none of it, and ends later"() {
        given:
        RecordingParser parser = new RecordingParser(cancelsInput: true)
        Collector collector = new Collector()
        AtomicInteger read = new AtomicInteger()
        AtomicBoolean bodyCancelled = new AtomicBoolean()

        when:
        parse(parser, chunks('1', '2').doOnNext { read.incrementAndGet() }.doOnCancel { bodyCancelled.set(true) }).subscribe(collector)

        then:
        bodyCancelled.get()
        read.get() == 0
        parser.signals == []
        !collector.completed

        when:
        parser.downstream.onComplete()

        then:
        collector.completed
    }

    void "a subscriber that cancels cancels the parser and the body"() {
        given:
        RecordingParser parser = new RecordingParser()
        AtomicBoolean bodyCancelled = new AtomicBoolean()

        when:
        def first = parse(parser, Flux.concat(chunks('1'), Flux.never()).doOnCancel { bodyCancelled.set(true) }).next().toFuture()
        parser.emit(1)

        then:
        first.get(5, TimeUnit.SECONDS) == 1
        parser.cancelled
        parser.signals == ['1']
        bodyCancelled.get()
    }

    void "the failure of the body reaches the parser, and the subscriber after the nodes parsed before it"() {
        given:
        RecordingParser parser = new RecordingParser()
        Collector collector = new Collector()
        def failure = new IOException('reset')

        when: "a node is waiting to be taken as the body fails"
        parse(parser, Flux.concat(chunks('1'), Flux.error(failure))).subscribe(collector)
        parser.emit(1)
        parser.emit(2)

        then:
        parser.signals == ['1', 'error reset']

        when:
        parser.downstream.onError(failure)

        then:
        collector.received == [1]
        collector.failure == null

        when:
        collector.request(1)

        then:
        collector.received == [1, 2]
        collector.failure.is(failure)
    }

    void "the failure of the body is the one published by the parser of the mapper"() {
        given:
        def failure = new IOException('reset')
        List<Integer> received = []

        when:
        values(Flux.concat(chunks('[{"n":1},{"n":2}'), Flux.error(failure))).doOnNext { received << it }.collectList().block()

        then:
        def e = thrown(Exception)
        e.cause.is(failure)
        received == [1, 2]
    }

    void "a parser that emits from another thread is published in order and completes"() {
        given:
        def threads = Executors.newSingleThreadExecutor()
        RecordingParser parser = new RecordingParser(threads: threads, demand: 1)

        expect:
        parse(parser, Flux.range(0, 5_000).map { it.toString().bytes })
            .publishOn(Schedulers.boundedElastic(), 3)
            .collectList().block(Duration.ofSeconds(30)) == (0..<5_000).toList()

        cleanup:
        threads.shutdownNow()
    }

    private static Flux<Integer> parse(RecordingParser parser, Flux<byte[]> body) {
        JsonChunkParser.parse(mapper(parser), body).map { it.getIntValue() }
    }

    private static JsonMapper mapper(RecordingParser parser) {
        [createReactiveParser: { onSubscribe, streamArray ->
            onSubscribe.accept(parser)
            parser
        }] as JsonMapper
    }

    private Flux<Integer> values(Flux<byte[]> body) {
        JsonChunkParser.parse(jsonMapper, body).map { it.get('n').getIntValue() }
    }

    private static Flux<byte[]> chunks(String... chunks) {
        Flux.fromArray(chunks).map { it.getBytes(StandardCharsets.UTF_8) }
    }

    static class Collector extends BaseSubscriber<Integer> {
        final List<Integer> received = []
        boolean completed
        Throwable failure

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            subscription.request(1)
        }

        @Override
        protected void hookOnNext(Integer value) {
            received << value
        }

        @Override
        protected void hookOnComplete() {
            completed = true
        }

        @Override
        protected void hookOnError(Throwable throwable) {
            failure = throwable
        }
    }

    /**
     * A parser that records what it is given, and emits as the test tells it to, or from a thread of its own.
     */
    static class RecordingParser implements Processor<byte[], JsonNode> {
        final List<String> signals = []
        Executor threads
        Subscriber<? super JsonNode> downstream
        Subscription input
        long demand = Long.MAX_VALUE
        boolean cancelled
        boolean endsAtOnce
        boolean cancelsInput

        void emit(int value) {
            downstream.onNext(JsonNode.createNumberNode(value))
        }

        @Override
        void subscribe(Subscriber<? super JsonNode> subscriber) {
            downstream = subscriber
            subscriber.onSubscribe(new Subscription() {
                @Override
                void request(long n) {
                    // emits as told
                }

                @Override
                void cancel() {
                    cancelled = true
                }
            })
            if (endsAtOnce) {
                subscriber.onComplete()
            }
        }

        @Override
        void onSubscribe(Subscription subscription) {
            input = subscription
            subscription.request(demand)
            if (cancelsInput) {
                subscription.cancel()
            }
        }

        @Override
        void onNext(byte[] chunk) {
            String value = new String(chunk)
            signals << value
            threads?.execute {
                emit(value as int)
                input.request(1)
            }
        }

        @Override
        void onError(Throwable t) {
            signals << 'error ' + t.message
        }

        @Override
        void onComplete() {
            signals << 'complete'
            threads?.execute { downstream.onComplete() }
        }
    }
}
