package com.bento.crm.payroll;

import java.nio.charset.StandardCharsets;

/**
 * What a file sent by a stranger really is, from its first bytes: the name and type a browser declares prove nothing.
 * Null for anything the application form does not take.
 */
final class UploadSniffer {

    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    private UploadSniffer() {}

    static String typeOf(byte[] b) {
        if (starts(b, 0, "%PDF-")) return "application/pdf";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && starts(b, 1, "PNG\r\n")) return "image/png";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (starts(b, 0, "RIFF") && starts(b, 8, "WEBP")) return "image/webp";
        // Entry names are not compressed in a ZIP: found without unpacking anything. One with macros is refused.
        if (starts(b, 0, "PK\u0003\u0004") && contains(b, "word/document.xml") && !contains(b, "vbaProject.bin")) return DOCX;
        return null;
    }

    private static boolean starts(byte[] b, int at, String s) {
        byte[] w = s.getBytes(StandardCharsets.ISO_8859_1);
        if (b.length < at + w.length) return false;
        for (int i = 0; i < w.length; i++) if (b[at + i] != w[i]) return false;
        return true;
    }

    private static boolean contains(byte[] b, String s) {
        return new String(b, StandardCharsets.ISO_8859_1).contains(s);
    }
}
