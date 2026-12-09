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

import io.micronaut.context.BeanLocator;
import io.micronaut.context.BeanProvider;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.reflect.ClassUtils;
import io.micronaut.core.convert.ConversionService;
import io.micronaut.core.convert.ArgumentConversionContext;
import io.micronaut.http.BasicHttpAttributes;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpRequestWrapper;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.bind.binders.DefaultBodyAnnotationBinder;
import io.micronaut.http.body.MessageBodyHandlerRegistry;
import io.micronaut.http.form.FormCapableHttpRequest;
import io.micronaut.http.server.binding.ServerBodyAnnotationBinder;
import io.micronaut.http.server.binding.ServerRequestBody;
import io.micronaut.http.server.multipart.FormFactory;
import io.micronaut.http.uri.QueryStringDecoder;
import io.micronaut.json.JsonMapper;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The shared body binder of the server, which also keeps the body it decoded on a servlet request, so that
 * {@link HttpRequest#getBody()} returns it afterwards, e.g. to a filter after the route.
 *
 * @param <T> The body type
 * @author Denis Stepanov
 * @since 6.2.3
 */
@Internal
@Singleton
@Replaces(ServerBodyAnnotationBinder.class)
public class ServletServerBodyAnnotationBinder<T> extends ServerBodyAnnotationBinder<T> {

    private static final String JSON_MAPPER = "io.micronaut.json.JsonMapper";

    private final MessageBodyHandlerRegistry servletBodyHandlerRegistry;
    /**
     * Not a {@code BeanProvider<JsonMapper>}: the JSON mapper is optional ({@code micronaut-json-core} is not a
     * runtime dependency), and a type of an injection point must be present to load the bean definition.
     */
    private final BeanLocator beanLocator;
    private final BeanProvider<FormFactory> formFactory;
    private final AtomicReference<ServletBodyBinder<T>> detachedBinder = new AtomicReference<>();

    /**
     * @param conversionService   The conversion service
     * @param bodyHandlerRegistry The message body handler registry
     * @param formFactory         The form factory
     * @param beanLocator         The bean locator, for the optional JSON mapper of a JSON stream read by the servlet body binder
     */
    public ServletServerBodyAnnotationBinder(ConversionService conversionService,
                                             MessageBodyHandlerRegistry bodyHandlerRegistry,
                                             BeanProvider<FormFactory> formFactory,
                                             BeanLocator beanLocator) {
        super(conversionService, bodyHandlerRegistry, formFactory);
        this.servletBodyHandlerRegistry = bodyHandlerRegistry;
        this.beanLocator = beanLocator;
        this.formFactory = formFactory;
    }

    /**
     * The body of a binding outside the arguments of the route, e.g. the body an {@code AsyncRequestBody} decodes,
     * is read by the servlet body binder: when the shared binder buffers it, a body over the buffer limit fails the
     * buffering inside the shared buffer of the body, and the read then releases the body from that same call, which
     * the shared buffer of a non-Netty body does not support (micronaut-core, {@code ReactiveByteBufferByteBody}).
     *
     * @param context The conversion context
     * @param source  The request
     * @return The binding result
     */
    @Override
    public BindingResult<T> bindFullBody(ArgumentConversionContext<T> context, HttpRequest<?> source) {
        if (source instanceof BasicHttpAttributes.DetachedBinding) {
            return servletBodyBinder().bind(context, source);
        }
        return super.bindFullBody(context, source);
    }

    /**
     * Every value of a field of a form for a collection, e.g. an argument {@code List<String> tag} of a URL-encoded
     * form, which the shared binder binds from the first field of that name only. The values are those of the
     * parameters of the servlet request, which include the fields of its form, without those of the query: the
     * body is the form only.
     *
     * @param context       The conversion context
     * @param source        The request
     * @param bodyComponent The name of the field
     * @return The binding result
     */
    @Override
    protected BindingResult<T> bindBodyPart(ArgumentConversionContext<T> context, HttpRequest<?> source, String bodyComponent) {
        Class<T> type = context.getArgument().getType();
        boolean collection = Iterable.class.isAssignableFrom(type) || type.isArray() && type != byte[].class;
        ServerHttpRequest<?> server = collection ? bodyOf(source) : null;
        if (server != null) {
            FormCapableHttpRequest<?> form = formRequest(server);
            if (form instanceof ServletHttpRequest<?, ?> servlet && form.hasFormBody()) {
                List<String> values = formValues(servlet.getParameters().getAll(bodyComponent), source, bodyComponent);
                if (!values.isEmpty()) {
                    Optional<T> converted = conversionService.convert(values, context);
                    return () -> converted;
                }
            }
        }
        return super.bindBodyPart(context, source, bodyComponent);
    }

    /**
     * @param parameters The values of a parameter of the request: those of the query, then those of the form
     * @param source     The request
     * @param name       The name of the parameter
     * @return The values of the form only
     */
    private static List<String> formValues(List<String> parameters, HttpRequest<?> source, String name) {
        List<String> query = new QueryStringDecoder(source.getUri()).parameters().getOrDefault(name, List.of());
        if (query.isEmpty()) {
            return parameters;
        }
        List<String> values = new ArrayList<>(parameters);
        // each value of the query once, as it is merged into the parameters once
        query.forEach(values::remove);
        return values;
    }

    /**
     * @return The JSON mapper, or {@code null} without {@code micronaut-json-core}
     */
    private @Nullable JsonMapper jsonMapper() {
        if (!ClassUtils.isPresent(JSON_MAPPER, getClass().getClassLoader())) {
            return null;
        }
        return beanLocator.findBean(JsonMapper.class).orElse(null);
    }

    /**
     * @return The servlet body binder, for the bodies the shared binder does not read for a servlet request
     */
    @SuppressWarnings("deprecation")
    ServletBodyBinder<T> servletBodyBinder() {
        ServletBodyBinder<T> binder = detachedBinder.get();
        if (binder == null) {
            // a body decoded in memory is held to the buffer limit, like the body of a controller
            long maxBufferSize = formFactory.get().getConfiguration().getMaxRequestBufferSize();
            binder = new ServletBodyBinder<>(conversionService, servletBodyHandlerRegistry, new DefaultBodyAnnotationBinder<>(conversionService), jsonMapper(), maxBufferSize);
            if (!detachedBinder.compareAndSet(null, binder)) {
                binder = detachedBinder.get();
            }
        }
        return binder;
    }

    /**
     * The server request whose bytes are the body, unless a filter set the body. Unlike the shared binder, this
     * does not ask {@link HttpRequest#getBody()}, which decodes the body of a servlet request rather than telling
     * whether a filter set it.
     *
     * @param source The request
     * @return The server request, or {@code null} if a filter set the body
     */
    @Override
    public @Nullable ServerHttpRequest<?> bodyOf(HttpRequest<?> source) {
        return ServerRequestBody.of(source);
    }

    /**
     * The servlet request under the views of filters, which decodes the form fields of the bytes given to it, e.g.
     * the copy a filter read. A view of it, such as the request a filter changed the URI of, may decode only its
     * own bytes.
     *
     * @param server The server request whose bytes are the body
     * @return The request that decodes the form
     */
    @Override
    protected @Nullable FormCapableHttpRequest<?> formRequest(ServerHttpRequest<?> server) {
        for (HttpRequest<?> current = server; current != null; current = current instanceof HttpRequestWrapper<?> wrapper ? wrapper.getDelegate() : null) {
            if (current instanceof ServletHttpRequest<?, ?> && current instanceof FormCapableHttpRequest<?> form) {
                return form;
            }
        }
        return super.formRequest(server);
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void cacheDecodedBody(HttpRequest<?> request, ServerHttpRequest<?> server, @Nullable Object value) {
        // only the body of the request itself, not of a view of it that a filter continued with
        if (value != null && request == server && server instanceof ParsedBodyHolder<?> holder) {
            ((ParsedBodyHolder<Object>) holder).setParsedBody(value);
        }
    }
}
