package com.bento.crm.dataimport;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One column an import file may carry: the field it fills, what it may hold, and the titles it is recognised by.
 * Titles and choices exist in English, French and Arabic, in that order, because a file is prepared in the language
 * of the person who imports it; a file in one language is still read when the page is in another.
 */
record ImportColumn(String key, Kind kind, boolean required, int maxLength, String[] labels, List<String> aliases,
                    List<Choice> choices) {

    enum Kind {
        TEXT, EMAIL, CHOICE, DATE, TIME, NUMBER, YES_NO,
        /** A member of the team, by name or e-mail address. */
        PERSON,
        /** A company already in Bento, by name. */
        COMPANY
    }

    /** One accepted value of a choice column. */
    record Choice(String value, String[] labels, List<String> aliases) {
        static Choice of(String value, String en, String fr, String ar, String... aliases) {
            return new Choice(value, new String[] {en, fr, ar}, List.of(aliases));
        }

        boolean matches(String norm) {
            if (norm(value).equals(norm)) return true;
            for (String l : labels) if (norm(l).equals(norm)) return true;
            for (String a : aliases) if (norm(a).equals(norm)) return true;
            return false;
        }
    }

    static ImportColumn text(String key, boolean required, int max, String en, String fr, String ar, String... aliases) {
        return new ImportColumn(key, Kind.TEXT, required, max, new String[] {en, fr, ar}, List.of(aliases), List.of());
    }

    static ImportColumn of(String key, Kind kind, boolean required, String en, String fr, String ar, String... aliases) {
        return new ImportColumn(key, kind, required, 255, new String[] {en, fr, ar}, List.of(aliases), List.of());
    }

    static ImportColumn choice(String key, String en, String fr, String ar, List<String> aliases, Choice... choices) {
        return new ImportColumn(key, Kind.CHOICE, false, 255, new String[] {en, fr, ar}, aliases, List.of(choices));
    }

    String label(int lang) {
        return labels[lang];
    }

    /** Whether a file's column title names this column, in any of the three languages. */
    boolean named(String header) {
        String h = norm(header);
        if (h.isEmpty()) return false;
        if (norm(key).equals(h)) return true;
        for (String l : labels) if (norm(l).equals(h)) return true;
        for (String a : aliases) if (norm(a).equals(h)) return true;
        return false;
    }

    Choice choice(String raw) {
        String n = norm(raw);
        for (Choice c : choices) if (c.matches(n)) return c;
        return null;
    }

    List<String> choiceLabels(int lang) {
        List<String> out = new ArrayList<>();
        for (Choice c : choices) out.add(c.labels()[lang]);
        return out;
    }

    /** Lower case, accents and punctuation removed, so "Téléphone", "telephone" and "TELEPHONE " are one title. */
    static String norm(String s) {
        if (s == null) return "";
        String d = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return d.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }
}
