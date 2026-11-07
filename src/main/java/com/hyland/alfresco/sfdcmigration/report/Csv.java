package com.hyland.alfresco.sfdcmigration.report;

import java.util.Arrays;
import java.util.stream.Collectors;

/** Minimal CSV row formatting: quotes cells containing commas, quotes or newlines. */
public final class Csv {

    private Csv() {
    }

    public static String row(String... values) {
        return Arrays.stream(values).map(Csv::cell).collect(Collectors.joining(","));
    }

    private static String cell(String v) {
        if (v == null) {
            return "";
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
