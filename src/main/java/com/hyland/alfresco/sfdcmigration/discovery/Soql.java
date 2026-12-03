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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Guards for values inlined into SOQL. Plan-level where clauses are trusted config; everything else is validated. */
final class Soql {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9]{15}([A-Za-z0-9]{3})?");

    private Soql() {
    }

    static String identifier(String s) {
        if (s == null || !IDENTIFIER.matcher(s).matches()) {
            throw new IllegalArgumentException("Not a valid Salesforce identifier: " + s);
        }
        return s;
    }

    static String id(String s) {
        if (s == null || !ID.matcher(s).matches()) {
            throw new IllegalArgumentException("Not a valid Salesforce ID: " + s);
        }
        return s;
    }

    /** 'a','b','c' for use inside IN (...). */
    static String idList(List<String> ids) {
        return String.join(",", ids.stream().map(i -> "'" + id(i) + "'").toList());
    }

    /** Salesforce IDs compare equal on their first 15 characters. */
    static String normalize(String id) {
        return id.length() > 15 ? id.substring(0, 15) : id;
    }

    static <T> List<List<T>> chunks(List<T> list, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            out.add(list.subList(i, Math.min(list.size(), i + size)));
        }
        return out;
    }
}
