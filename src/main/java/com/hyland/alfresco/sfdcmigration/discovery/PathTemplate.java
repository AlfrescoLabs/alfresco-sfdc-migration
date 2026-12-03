/*
 * Copyright 2026 Hyland Software, Inc. and its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hyland.alfresco.sfdcmigration.discovery;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A folder path with {placeholders}, resolved per record. */
public final class PathTemplate {

    private static final Pattern TOKEN = Pattern.compile("\\{([^{}]+)}");

    private final String template;

    public PathTemplate(String template) {
        if (template == null || !template.startsWith("/")) {
            throw new IllegalArgumentException("Path template must start at the repository root with '/': " + template);
        }
        this.template = template;
    }

    public Set<String> placeholders() {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = TOKEN.matcher(template);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    /**
     * Substitutes every placeholder. A null/blank value, or a value that is not a legal folder name
     * (including one containing '/'), fails resolution; nothing is silently replaced.
     */
    public String resolve(Function<String, String> lookup) {
        Matcher m = TOKEN.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String value = lookup.apply(key);
            if (value == null || value.isBlank()) {
                throw new PathResolutionException("Placeholder {" + key + "} has no value");
            }
            if (!NameSanitizer.isValidSegment(value)) {
                throw new PathResolutionException("Placeholder {" + key + "} value '" + value + "' is not a valid folder name");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }
}
