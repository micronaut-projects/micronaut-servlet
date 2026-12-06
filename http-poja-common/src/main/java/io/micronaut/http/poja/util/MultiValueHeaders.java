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
package io.micronaut.http.poja.util;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.convert.ArgumentConversionContext;
import io.micronaut.core.convert.ConversionService;
import io.micronaut.core.convert.TypeConverter;
import io.micronaut.core.convert.value.MutableConvertibleMultiValuesMap;
import io.micronaut.http.MutableHttpHeaders;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Headers implementation based on a multi-value map.
 * The implementation performs the header's standardization.
 *
 * @param headers The values
 */
public record MultiValueHeaders(
    MutableConvertibleMultiValuesMap<String> headers
) implements MutableHttpHeaders {

    public MultiValueHeaders(Map<String, List<String>> headers, ConversionService conversionService) {
        this(standardizeHeaders(headers, conversionService));
    }

    @Override
    public List<String> getAll(CharSequence name) {
        return headers.getAll(standardizeHeader(name));
    }

    @Override
    public @Nullable String get(CharSequence name) {
        return headers.get(standardizeHeader(name));
    }

    @Override
    public Set<String> names() {
        return headers.names();
    }

    @Override
    public Collection<List<String>> values() {
        return headers.values();
    }

    @Override
    public <T> Optional<T> get(CharSequence name, ArgumentConversionContext<T> conversionContext, TypeConverter<String, T> converter) {
        return headers.get(standardizeHeader(name), conversionContext, converter);
    }

    @Override
    public ConversionService getConversionService() {
        return headers.getConversionService();
    }

    @Override
    public <T> Optional<T> get(CharSequence name, ArgumentConversionContext<T> conversionContext) {
        return headers.get(standardizeHeader(name), conversionContext);
    }

    @Override
    public MutableHttpHeaders add(CharSequence header, CharSequence value) {
        headers.add(standardizeHeader(header), Objects.requireNonNull(value, "Header value cannot be null").toString());
        return this;
    }

    @Override
    public MutableHttpHeaders remove(CharSequence header) {
        headers.remove(standardizeHeader(header));
        return this;
    }

    @Override
    public void setConversionService(@NonNull ConversionService conversionService) {
        this.headers.setConversionService(conversionService);
    }

    private static MutableConvertibleMultiValuesMap<String> standardizeHeaders(
        Map<String, List<String>> headers, ConversionService conversionService
    ) {
        MutableConvertibleMultiValuesMap<String> map
            = new MutableConvertibleMultiValuesMap<>(new LinkedHashMap<>(), conversionService);
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = standardizeHeader(entry.getKey());
            List<String> existing = map.getAll(name);
            if (existing.isEmpty()) {
                map.put(name, entry.getValue());
            } else {
                // names that only differ in case are merged, rather than the last one winning
                List<String> merged = new ArrayList<>(existing);
                merged.addAll(entry.getValue());
                map.put(name, merged);
            }
        }
        return map;
    }

    private static String standardizeHeader(CharSequence charSequence) {
        String s;
        if (charSequence == null) {
            throw new NullPointerException("Header name cannot be null");
        } else if (charSequence instanceof String) {
            s = (String) charSequence;
        } else {
            s = charSequence.toString();
        }

        StringBuilder result = new StringBuilder(s.length());
        boolean upperCase = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (upperCase && 'a' <= c && c <= 'z') {
                c = (char) (c - 32);
            } else if (!upperCase && 'A' <= c && c <= 'Z') {
                c = (char) (c + 32);
            }
            result.append(c);
            upperCase = c == '-';
        }
        return result.toString();
    }
}
