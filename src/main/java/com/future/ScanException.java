/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

/**
 * Scan business exception: carries a machine-readable error code and a
 * human-readable reason; ScanServer converts it into structured JSON.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class ScanException extends RuntimeException {

    /** Error code enum: the frontend shows different hints per code. */
    public enum ErrorCode {
        PATH_EMPTY("Path is empty"),
        PATH_NOT_FOUND("Path does not exist"),
        PATH_NOT_DIRECTORY("Path is not a directory"),
        PATH_NOT_READABLE("No read permission for the path"),
        NO_JAVA_FILES("No .java files in the directory"),
        QUERY_EMPTY("Query is empty"),
        PARSE_ERROR("Parsing failed"),
        INTERNAL_ERROR("Internal error");

        private final String label;

        ErrorCode(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    private final ErrorCode code;

    public ScanException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ScanException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public ErrorCode getCode() {
        return code;
    }
}
