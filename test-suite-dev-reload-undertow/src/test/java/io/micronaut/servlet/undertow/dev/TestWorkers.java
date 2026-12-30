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
package io.micronaut.servlet.undertow.dev;

import org.xnio.XnioWorker;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * The XNIO workers the application under test creates for the servers of its generations. Undertow does not stop a worker
 * it was given, and no generation can stop its own: its server may stop after its beans, and needs the IO threads of the
 * worker to close its listeners. A test stops them once it closed the application.
 */
public final class TestWorkers {

    private static final Queue<XnioWorker> WORKERS = new ConcurrentLinkedQueue<>();

    private TestWorkers() {
    }

    /**
     * @param worker A worker to stop as the test ends
     * @return The worker
     */
    public static XnioWorker register(XnioWorker worker) {
        WORKERS.add(worker);
        return worker;
    }

    /**
     * Stops the workers registered, and waits for their threads to exit.
     *
     * @return How many there were
     * @throws InterruptedException If the wait is interrupted
     */
    static int stop() throws InterruptedException {
        int stopped = 0;
        for (XnioWorker worker = WORKERS.poll(); worker != null; worker = WORKERS.poll()) {
            worker.shutdown();
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The worker " + worker.getName() + " did not stop");
            }
            stopped++;
        }
        return stopped;
    }
}
