package com.bento.crm.ai;

/** Reads a business document (PDF or image) into structured fields. */
public interface DocumentExtractor {

    /** Whether extraction can run at all (an AI key is configured). */
    boolean available();

    /** The model that reads documents on this server, for people to see; null when none is set up. */
    default String modelName() {
        return null;
    }

    DocumentExtraction extract(byte[] content, String contentType, String fileName);
}
