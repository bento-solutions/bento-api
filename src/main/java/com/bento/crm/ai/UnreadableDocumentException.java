package com.bento.crm.ai;

/**
 * This server's AI cannot read this file at all (a picture or a scan, and only a text model is
 * set up). Trying again will not help; the message tells a person what to do instead.
 */
public class UnreadableDocumentException extends IllegalArgumentException {
    public UnreadableDocumentException(String message) {
        super(message);
    }
}
