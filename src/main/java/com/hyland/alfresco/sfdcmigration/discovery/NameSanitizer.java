package com.hyland.alfresco.sfdcmigration.discovery;

/** Alfresco name rules: no " * \ &lt; &gt; ? / : | or control characters, no trailing dot or space. */
public final class NameSanitizer {

    private static final String ILLEGAL = "\"*\\<>?/:|";

    private NameSanitizer() {
    }

    public static boolean isValidSegment(String s) {
        if (s == null || s.isBlank() || s.equals(".") || s.equals("..")) {
            return false;
        }
        if (s.endsWith(".") || s.endsWith(" ") || s.startsWith(" ")) {
            return false;
        }
        return s.chars().noneMatch(NameSanitizer::isIllegal);
    }

    /** Replaces illegal characters with '_' and trims; returns null if nothing usable is left. */
    public static String sanitize(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(s.length());
        s.chars().forEach(c -> sb.append(isIllegal(c) ? '_' : (char) c));
        String out = sb.toString().strip();
        while (out.endsWith(".") || out.endsWith(" ")) {
            out = out.substring(0, out.length() - 1);
        }
        return out.isEmpty() || out.equals(".") || out.equals("..") ? null : out;
    }

    private static boolean isIllegal(int c) {
        return c < 0x20 || ILLEGAL.indexOf(c) >= 0;
    }
}
