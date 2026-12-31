package com.bento.crm.dataimport;

/**
 * Why a file, or one of its lines, cannot be imported: a message code of {@link ImportText} and what goes in it.
 * Thrown for a whole file by the reader and the service, and for one line by an importer.
 */
class ImportException extends RuntimeException {

    private final String code;
    private final transient Object[] args;

    ImportException(String code, Object... args) {
        super(code);
        this.code = code;
        this.args = args;
    }

    String code() {
        return code;
    }

    Object[] args() {
        return args;
    }
}
