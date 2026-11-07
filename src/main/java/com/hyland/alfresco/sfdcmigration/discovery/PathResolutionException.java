package com.hyland.alfresco.sfdcmigration.discovery;

/** A record's folder path could not be built; the record fails and the run continues. */
public class PathResolutionException extends RuntimeException {

    public PathResolutionException(String message) {
        super(message);
    }
}
