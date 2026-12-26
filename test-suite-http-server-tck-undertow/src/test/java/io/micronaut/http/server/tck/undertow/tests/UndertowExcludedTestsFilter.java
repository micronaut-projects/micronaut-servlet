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
package io.micronaut.http.server.tck.undertow.tests;

import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.PostDiscoveryFilter;

import java.util.Map;

/**
 * Excludes the single tests of a TCK class this runtime cannot pass, where the suite annotations of
 * {@link UndertowHttpServerTestSuite} can only exclude whole classes or tags.
 */
public final class UndertowExcludedTestsFilter implements PostDiscoveryFilter {

    private static final String UNCONSUMED = "io.micronaut.http.server.tck.tests.UnconsumedStreamingBodyTest#";
    // the route of these waits for the start of a form field, or for the route itself, before it answers, and the
    // container hands out no part before it parsed the whole multipart body, which the client only sends after
    // the answer
    private static final String WHOLE_FORM = "the container parses the whole multipart body before the route sees a part, the test only sends it after the answer";

    private static final String PRE_COMPRESSED = "io.micronaut.http.server.tck.tests.staticresources.PreCompressedStaticResourcesTest#";
    // Undertow's encoding handler compresses the response itself: it keeps the strong entity tag of the resource,
    // and it answers an Accept-Encoding that forbids identity with a 406, or an explicit identity Content-Encoding
    private static final String UNDERTOW_ENCODING = "Undertow's encoding handler keeps a strong entity tag for a compressed response and handles a forbidden or explicit identity coding itself";

    private static final Map<String, String> EXCLUDED = Map.of(
        PRE_COMPRESSED + "theEncodingIsNegotiated", UNDERTOW_ENCODING,
        PRE_COMPRESSED + "theResourceItselfIsCompressedOnTheFlyUnderAWeakEntityTag", UNDERTOW_ENCODING,
        PRE_COMPRESSED + "aForbiddenIdentityWithoutAcceptableSiblingIsTheResource", UNDERTOW_ENCODING,
        UNCONSUMED + "streamingUploadUnsatisfied", WHOLE_FORM,
        UNCONSUMED + "streamingUploadValidationError", WHOLE_FORM,
        UNCONSUMED + "streamingUploadRouteThrows", WHOLE_FORM,
        UNCONSUMED + "rawFieldUnsatisfied", WHOLE_FORM,
        UNCONSUMED + "partPublisherUnsatisfied", WHOLE_FORM,
        UNCONSUMED + "partPublisherValidationError", WHOLE_FORM
    );

    @Override
    public FilterResult apply(TestDescriptor descriptor) {
        if (descriptor.getSource().orElse(null) instanceof MethodSource method) {
            String reason = EXCLUDED.get(method.getClassName() + "#" + method.getMethodName());
            if (reason != null) {
                return FilterResult.excluded(reason);
            }
        }
        return FilterResult.included("not excluded for Undertow");
    }
}
