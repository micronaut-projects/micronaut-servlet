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
package io.micronaut.http.server.tck.jetty.tests;

import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.PostDiscoveryFilter;

import java.util.Map;

/**
 * Excludes the single tests of a TCK class this runtime cannot pass, where the suite annotations of
 * {@link JettyHttpServerTestSuite} can only exclude whole classes or tags.
 *
 * <p>Jetty rejects an ambiguous path (an encoded dot segment, an encoded slash, an empty segment) with 400 under its default URI compliance, before the servlet sees the request. A 400 for such a path is a secure answer; the TCK expects the 404 of the Netty server, whose
 * router sees the path. The container is not loosened to get a 404.</p>
 */
public final class JettyExcludedTestsFilter implements PostDiscoveryFilter {

    private static final String STATIC = "io.micronaut.http.server.tck.tests.routing.StaticResourcesRoutesTest#";
    private static final String AMBIGUOUS = "the container answers 400 to an ambiguous or encoded path, the test expects 404";
    private static final String UNCONSUMED = "io.micronaut.http.server.tck.tests.UnconsumedStreamingBodyTest#";
    // the route of these waits for the start of a form field, or for the route itself, before it answers, and the
    // container hands out no part before it parsed the whole multipart body, which the client only sends after
    // the answer
    private static final String WHOLE_FORM = "the container parses the whole multipart body before the route sees a part, the test only sends it after the answer";
    private static final String PRE_COMPRESSED = "io.micronaut.http.server.tck.tests.staticresources.PreCompressedStaticResourcesTest#";
    // Jetty's GzipHandler compresses the response itself and suffixes the strong entity tag with --gzip rather than
    // weakening it
    private static final String GZIP_ETAG = "Jetty's GzipHandler marks an on-the-fly compressed response with a --gzip suffixed strong entity tag, the test expects a weak one";

    // Jetty runs a request on a thread of its pool or on a virtual thread of its executor, request by request, so two
    // routes without an executor do not always run on the same kind of thread
    private static final String ROUTE_THREADS = "Jetty runs a route without an executor on a pool thread or on a virtual thread depending on the request, the test expects one kind";

    private static final Map<String, String> EXCLUDED = Map.ofEntries(
        Map.entry(PRE_COMPRESSED + "theResourceItselfIsCompressedOnTheFlyUnderAWeakEntityTag", GZIP_ETAG),
        Map.entry(STATIC + "aPathThatLeavesTheBaseIsNotFound", AMBIGUOUS),
        Map.entry(STATIC + "anotherSpellingOfAPathIsNotFound", AMBIGUOUS),
        Map.entry(STATIC + "anEncodedSlashOfAResourceVariableWithASuffixIsNotFound", AMBIGUOUS),
        Map.entry(UNCONSUMED + "streamingUploadUnsatisfied", WHOLE_FORM),
        Map.entry(UNCONSUMED + "streamingUploadValidationError", WHOLE_FORM),
        Map.entry(UNCONSUMED + "streamingUploadRouteThrows", WHOLE_FORM),
        Map.entry(UNCONSUMED + "rawFieldUnsatisfied", WHOLE_FORM),
        Map.entry(UNCONSUMED + "partPublisherUnsatisfied", WHOLE_FORM),
        Map.entry(UNCONSUMED + "partPublisherValidationError", WHOLE_FORM),
        Map.entry("io.micronaut.http.server.tck.tests.routing.HandlerRouteGroupSettingsTest#theRoutesOfAGroupRunOnItsExecutorUnlessTheyChooseTheirThread", ROUTE_THREADS)
    );

    @Override
    public FilterResult apply(TestDescriptor descriptor) {
        if (descriptor.getSource().orElse(null) instanceof MethodSource method) {
            String reason = EXCLUDED.get(method.getClassName() + "#" + method.getMethodName());
            if (reason != null) {
                return FilterResult.excluded(reason);
            }
        }
        return FilterResult.included("not excluded for Jetty");
    }
}
