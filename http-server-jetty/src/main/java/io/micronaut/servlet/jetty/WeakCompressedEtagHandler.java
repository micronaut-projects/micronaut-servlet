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
package io.micronaut.servlet.jetty;

import io.micronaut.core.annotation.Internal;
import org.eclipse.jetty.http.CompressedContentFormat;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;

/**
 * Sends the entity tag of a response that Jetty's {@code GzipHandler} compressed on the fly as the weak tag of the
 * resource, as the Netty server and Tomcat do: the compressed bytes are not those the strong tag names, and a client
 * that revalidates with the weak tag is answered by the weak comparison of {@code If-None-Match}. Jetty instead
 * appends {@code --gzip} to the strong tag. Installed around the {@code GzipHandler}, it sees the headers the
 * {@code GzipHandler} set when it committed the response, before they are sent.
 *
 * @since 6.3.0
 */
@Internal
final class WeakCompressedEtagHandler extends Handler.Wrapper {

    /**
     * @param handler The {@code GzipHandler}
     */
    WeakCompressedEtagHandler(Handler handler) {
        super(handler);
    }

    @Override
    public boolean handle(Request request, Response response, Callback callback) throws Exception {
        return super.handle(request, new WeakEtagResponse(request, response), callback);
    }

    /**
     * @param etag The entity tag the {@code GzipHandler} sent
     * @return The weak tag of the resource, or {@code null} if the tag is not one of a compressed response
     */
    static @Nullable String weakEtagOf(String etag) {
        String suffix = CompressedContentFormat.GZIP.getEtagSuffix();
        if (!etag.endsWith(suffix + "\"")) {
            return null;
        }
        String stripped = CompressedContentFormat.GZIP.stripSuffixes(etag);
        return stripped.startsWith("W/") ? stripped : "W/" + stripped;
    }

    private static final class WeakEtagResponse extends Response.Wrapper {
        private boolean checked;

        WeakEtagResponse(Request request, Response wrapped) {
            super(request, wrapped);
        }

        @Override
        public void write(boolean last, ByteBuffer byteBuffer, Callback callback) {
            if (!checked) {
                checked = true;
                weaken(getHeaders());
            }
            super.write(last, byteBuffer, callback);
        }

        private static void weaken(HttpFields.Mutable headers) {
            HttpField contentEncoding = headers.getField(HttpHeader.CONTENT_ENCODING);
            String etag = headers.get(HttpHeader.ETAG);
            if (contentEncoding == null || etag == null || !contentEncoding.contains(CompressedContentFormat.GZIP.getEncoding())) {
                return;
            }
            String weak = weakEtagOf(etag);
            if (weak != null) {
                headers.put(HttpHeader.ETAG, weak);
            }
        }
    }
}
