/*
 * Copyright 2017-2024 original authors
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
package io.micronaut.servlet.engine;

import io.micronaut.context.ApplicationContext;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.convert.ConversionService;
import io.micronaut.core.util.SupplierUtil;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.body.stream.BodySizeLimits;
import io.micronaut.http.form.FormConfiguration;
import io.micronaut.http.server.HttpServerConfiguration;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.servlet.http.BodyBuilder;
import io.micronaut.servlet.http.SSLSessionProvider;
import io.micronaut.servlet.http.ServletExchange;
import io.micronaut.servlet.http.ServletHttpHandler;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.List;
import java.util.function.Supplier;

/**
 * Default implementation of {@link ServletHttpHandler} for the Servlet API.
 *
 * @author graemerocher
 * @since 1.0.0
 */
@Singleton
public class DefaultServletHttpHandler extends ServletHttpHandler<HttpServletRequest, HttpServletResponse> {

    /**
     * The default of {@code micronaut.http.forms.max-decoded-key-value-parameters}.
     */
    private static final int DEFAULT_MAX_FORM_FIELDS = 1024;
    private static final Logger LOG = LoggerFactory.getLogger(DefaultServletHttpHandler.class);

    private final Executor ioExecutor;
    private final @Nullable SSLSessionProvider sslSessionProvider;
    private final Supplier<BodySizeLimits> bodySizeLimits = SupplierUtil.memoized(this::bodySizeLimits);
    private final Supplier<List<ServletConnectionAborter>> aborters = SupplierUtil.memoized(
        () -> List.copyOf(applicationContext.getBeansOfType(ServletConnectionAborter.class)));
    /**
     * The limits of the forms the engine decodes itself, from {@code micronaut.http.forms.max-decoded-key-value-parameters}
     * and {@code micronaut.server.multipart.max-file-size}.
     */
    private final Supplier<FormLimits> formLimits = SupplierUtil.memoized(() -> new FormLimits(
        applicationContext.findBean(FormConfiguration.class)
            .map(FormConfiguration::getMaxDecodedKeyValueParameters)
            .orElse(DEFAULT_MAX_FORM_FIELDS),
        applicationContext.findBean(HttpServerConfiguration.class)
            .map(configuration -> configuration.getMultipart().getMaxFileSize())
            .orElse(Long.MAX_VALUE)));
    /**
     * Whether a route takes the body as an {@link io.micronaut.http.body.AsyncRequestBody}, computed once per route.
     */
    private final Supplier<BodyBuilder> bodyBuilder = SupplierUtil.memoized(() -> applicationContext.getBean(BodyBuilder.class));

    /**
     * Default constructor.
     *
     * @param applicationContext   The application context
     * @param conversionService    The conversion service
     * @param ioExecutor           Executor to use for blocking IO operations
     * @param sslSessionProvider   The {@link SSLSession} provider from attribute
     */
    @Inject
    public DefaultServletHttpHandler(ApplicationContext applicationContext, ConversionService conversionService, @Named(TaskExecutors.BLOCKING) Executor ioExecutor, @Nullable SSLSessionProvider sslSessionProvider) {
        super(applicationContext, conversionService);
        this.ioExecutor = ioExecutor;
        this.sslSessionProvider = sslSessionProvider;
    }

    /**
     * Default constructor.
     *
     * @param applicationContext The application context
     * @param conversionService  The conversion service
     * @param ioExecutor         Executor to use for blocking IO operations
     */
    @Deprecated
    public DefaultServletHttpHandler(ApplicationContext applicationContext, ConversionService conversionService, @Named(TaskExecutors.BLOCKING) Executor ioExecutor) {
        this(applicationContext, conversionService, ioExecutor, null);
    }

    /**
     * Default constructor.
     *
     * @param applicationContext The application context
     * @param conversionService  The conversion service
     * @deprecated use {@link #DefaultServletHttpHandler(ApplicationContext, ConversionService, Executor)}
     */
    @Deprecated
    public DefaultServletHttpHandler(ApplicationContext applicationContext, ConversionService conversionService) {
        this(applicationContext, conversionService, ForkJoinPool.commonPool());
    }

    /**
     * Default constructor.
     *
     * @param applicationContext The application context
     * @deprecated use {@link #DefaultServletHttpHandler(ApplicationContext, ConversionService, Executor)}
     */
    @Deprecated
    public DefaultServletHttpHandler(ApplicationContext applicationContext) {
        this(applicationContext, ConversionService.SHARED);
    }

    @Override
    protected ServletExchange<HttpServletRequest, HttpServletResponse> createExchange(
            HttpServletRequest request,
            HttpServletResponse response) {
        DefaultServletHttpRequest<Object> servletRequest = new DefaultServletHttpRequest<>(applicationContext.getConversionService(), request, response, getMessageBodyHandlerRegistry(), bodyBuilder.get(), ioExecutor, sslSessionProvider, bodySizeLimits.get(),
            aborters.get());
        FormLimits limits = formLimits.get();
        servletRequest.setFormLimits(limits.maxFields(), limits.maxFileSize());
        return servletRequest;
    }

    @Override
    public void service(HttpServletRequest request, HttpServletResponse response) {
        final ServletExchange<HttpServletRequest, HttpServletResponse> exchange;
        try {
            exchange = createExchange(request, response);
        } catch (InvalidRequestUriException e) {
            rejectInvalidRequestUri(response, e);
            return;
        }
        service(exchange);
    }

    /**
     * {@inheritDoc}
     *
     * @throws InvalidRequestUriException if the request URI cannot be parsed. The response has already been answered
     * with a 400 by then; the exception only tells the caller that there is no exchange
     */
    @Override
    public ServletExchange<HttpServletRequest, HttpServletResponse> exchange(HttpServletRequest request, HttpServletResponse response) {
        final ServletExchange<HttpServletRequest, HttpServletResponse> exchange;
        try {
            exchange = createExchange(request, response);
        } catch (InvalidRequestUriException e) {
            rejectInvalidRequestUri(response, e);
            throw e;
        }
        return exchange(exchange);
    }

    /**
     * Answers a request whose URI cannot be parsed with a 400. Without this the exception escaped to the container,
     * which either dropped the connection or rendered its own error page with the stack trace.
     *
     * @param response The servlet response
     * @param e The parse failure
     */
    private static void rejectInvalidRequestUri(HttpServletResponse response, InvalidRequestUriException e) {
        if (LOG.isDebugEnabled()) {
            LOG.debug("Rejecting a request with an invalid URI: {}", e.getMessage());
        }
        if (response.isCommitted()) {
            return;
        }
        try {
            response.sendError(HttpStatus.BAD_REQUEST.getCode());
        } catch (IOException | IllegalStateException ex) {
            if (LOG.isDebugEnabled()) {
                LOG.debug("Could not send the 400 response for an invalid request URI", ex);
            }
        }
    }

    @Override
    public boolean isRunning() {
        return getApplicationContext().isRunning();
    }

    /**
     * @param maxFields   The most fields of a form
     * @param maxFileSize The most bytes of a file of a multipart form
     */
    private record FormLimits(int maxFields, long maxFileSize) {
    }
}
