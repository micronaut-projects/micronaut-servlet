/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.servlet.http;

import io.micronaut.core.annotation.Internal;
import io.micronaut.json.JsonMapper;
import io.micronaut.json.tree.JsonNode;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Processor;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Operators;
import reactor.util.concurrent.Queues;
import reactor.util.context.Context;

import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Parses a JSON body, a top-level array or a JSON stream, into its nodes at the demand of the subscriber.
 *
 * <p>The reactive parser of the {@link JsonMapper} emits every node of a chunk as it parses it, whatever the
 * demand, and asks for the next chunk itself, though not after every chunk. It is fed here one chunk at a time
 * instead: the first chunk of the body is read and parsed at once, and each following one as the last node of those
 * before it is taken and the parser asked for it. At most the nodes of one chunk are held then, as the Netty server
 * does, by a parser that emits the nodes of a chunk as it is given it, as those of Micronaut do, or before it asks for
 * the next one; a parser that asks for several chunks ahead of their nodes holds those of all of them.</p>
 *
 * <p>The parser may emit its nodes, its completion or its failure after it was given a chunk or the end of the body,
 * from another thread: the nodes are published, and the publisher ends, as the parser says. The failure of the body and
 * the cancellation of the subscriber reach the parser, and the end of the parser, or that cancellation, the body.</p>
 *
 * @author graemerocher
 * @since 6.3.0
 */
@Internal
final class JsonChunkParser extends Flux<JsonNode> {

    private final JsonMapper jsonMapper;
    private final Publisher<byte[]> body;

    private JsonChunkParser(JsonMapper jsonMapper, Publisher<byte[]> body) {
        this.jsonMapper = jsonMapper;
        this.body = body;
    }

    /**
     * @param jsonMapper The mapper whose reactive parser parses the body
     * @param body The chunks of the body
     * @return The nodes, published at the demand of the subscriber
     */
    static Flux<JsonNode> parse(JsonMapper jsonMapper, Publisher<byte[]> body) {
        return new JsonChunkParser(jsonMapper, body);
    }

    @Override
    public void subscribe(CoreSubscriber<? super JsonNode> actual) {
        Nodes nodes = new Nodes(actual);
        Processor<byte[], JsonNode> parser;
        try {
            parser = jsonMapper.createReactiveParser(p -> p.onSubscribe(nodes.chunks), true);
        } catch (RuntimeException e) {
            Operators.error(actual, e);
            return;
        }
        // first: the parser may end as it is subscribed to
        actual.onSubscribe(nodes.demand);
        parser.subscribe(nodes);
        body.subscribe(new Body(parser, nodes));
    }

    /**
     * The nodes the parser emitted and the subscriber has yet to take.
     */
    private static final class Nodes implements Subscriber<JsonNode> {
        private final CoreSubscriber<? super JsonNode> actual;
        private final Queue<JsonNode> parsed = Queues.<JsonNode>unbounded().get();
        private final AtomicLong requested = new AtomicLong();
        private final AtomicInteger draining = new AtomicInteger();
        private final Subscription demand = new Demand();
        private final Subscription chunks = new Chunks();
        private final AtomicReference<@Nullable Subscription> parser = new AtomicReference<>();
        private final AtomicReference<@Nullable Subscription> body = new AtomicReference<>();
        /**
         * The chunks the parser asked for and was not given: one that parses on another thread asks for the next chunk
         * once it is done with the previous one, whose nodes it has yet to emit until then.
         */
        private final AtomicLong wanted = new AtomicLong();
        /**
         * Whether a chunk was asked for and not given to the parser yet.
         */
        private volatile boolean reading;
        /**
         * Whether the parser takes no more chunks, though it may have yet to end.
         */
        private volatile boolean inputCancelled;
        private volatile boolean cancelled;
        private volatile boolean done;
        // written before done, and read after it
        private @Nullable Throwable failure;

        Nodes(CoreSubscriber<? super JsonNode> actual) {
            this.actual = actual;
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            parser.set(subscription);
            if (cancelled) {
                subscription.cancel();
            } else {
                subscription.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(JsonNode node) {
            if (!done && !cancelled) {
                parsed.offer(node);
                drain();
            }
        }

        @Override
        public void onError(Throwable t) {
            end(t);
        }

        @Override
        public void onComplete() {
            end(null);
        }

        private void end(@Nullable Throwable t) {
            if (!done) {
                failure = t;
                done = true;
                cancelBody();
                drain();
            }
        }

        /**
         * @return Whether the body is not to be read any further
         */
        private boolean isBodyDone() {
            return cancelled || done || inputCancelled;
        }

        /**
         * Cancels the body; one yet to be subscribed to is cancelled as it is, see {@link #isBodyDone()}.
         */
        private void cancelBody() {
            cancel(body);
        }

        private static void cancel(AtomicReference<@Nullable Subscription> reference) {
            Subscription subscription = reference.get();
            if (subscription != null) {
                subscription.cancel();
            }
        }

        /**
         * Publishes the nodes the subscriber asked for, then the end of the parser once none is left, or asks for the next
         * chunk.
         */
        private void drain() {
            if (draining.getAndIncrement() != 0) {
                return;
            }
            int missed = 1;
            do {
                if (!publish()) {
                    return;
                }
                Subscription subscription = body.get();
                // the nodes last: the parser emits those of a chunk before it is done with it and asks for the next
                if (subscription != null && !reading && !isBodyDone() && wanted.get() != 0 && parsed.isEmpty()) {
                    reading = true;
                    wanted.updateAndGet(n -> n == Long.MAX_VALUE ? n : n - 1);
                    subscription.request(1);
                }
                missed = draining.addAndGet(-missed);
            } while (missed != 0);
        }

        /**
         * @return Whether there may be more to publish: false once the publisher ended or was cancelled
         */
        private boolean publish() {
            long limit = requested.get();
            long published = 0;
            while (!cancelled && published != limit && !parsed.isEmpty()) {
                actual.onNext(parsed.poll());
                published++;
            }
            if (cancelled) {
                parsed.clear();
                return false;
            }
            // whether it is done is read before the queue: the parser emits no node after its end
            if (done && parsed.isEmpty()) {
                publishEnd();
                return false;
            }
            if (published != 0 && limit != Long.MAX_VALUE) {
                requested.addAndGet(-published);
            }
            return true;
        }

        /**
         * Publishes the end of the parser: the nodes parsed before a failure were published ahead of it.
         */
        private void publishEnd() {
            Throwable t = failure;
            if (t == null) {
                actual.onComplete();
            } else {
                actual.onError(t);
            }
        }

        /**
         * The subscription of the subscriber to the nodes.
         */
        private final class Demand implements Subscription {
            @Override
            public void request(long n) {
                if (Operators.validate(n)) {
                    requested.accumulateAndGet(n, Operators::addCap);
                    drain();
                }
            }

            @Override
            public void cancel() {
                if (cancelled) {
                    return;
                }
                cancelled = true;
                cancelBody();
                Nodes.cancel(parser);
                drain();
            }
        }

        /**
         * The subscription of the parser to the chunks.
         */
        private final class Chunks implements Subscription {
            @Override
            public void request(long n) {
                if (Operators.validate(n)) {
                    wanted.accumulateAndGet(n, Operators::addCap);
                    drain();
                }
            }

            @Override
            public void cancel() {
                // the parser failed, or was cancelled, or needs no more of the body
                inputCancelled = true;
                cancelBody();
            }
        }
    }

    /**
     * Gives the chunks of the body to the parser.
     */
    private static final class Body implements CoreSubscriber<byte[]> {
        private final Processor<byte[], JsonNode> parser;
        private final Nodes nodes;

        Body(Processor<byte[], JsonNode> parser, Nodes nodes) {
            this.parser = parser;
            this.nodes = nodes;
        }

        @Override
        public Context currentContext() {
            return nodes.actual.currentContext();
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            nodes.body.set(subscription);
            if (nodes.isBodyDone()) {
                subscription.cancel();
            } else {
                nodes.drain();
            }
        }

        @Override
        public void onNext(byte[] chunk) {
            if (nodes.isBodyDone()) {
                return;
            }
            parser.onNext(chunk);
            nodes.reading = false;
            nodes.drain();
        }

        @Override
        public void onError(Throwable t) {
            if (!nodes.isBodyDone()) {
                parser.onError(t);
            }
        }

        @Override
        public void onComplete() {
            if (!nodes.isBodyDone()) {
                parser.onComplete();
            }
        }
    }
}
