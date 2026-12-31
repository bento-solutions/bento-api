package com.bento.crm.dataimport;

import com.bento.crm.dataimport.ImportColumn.Kind;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One line of the file, read through the column choices. Each getter checks what it reads: a value that cannot be
 * used is noted as a problem of the line and comes back as {@code null}, so one pass finds every problem of a line.
 */
final class ImportRow {

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern ISO_DATE = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T].*)?$");
    private static final Pattern DAY_FIRST = Pattern.compile("^(\\d{1,2})[/.\\-](\\d{1,2})[/.\\-](\\d{2}|\\d{4})(?:[ T].*)?$");
    private static final Pattern CLOCK = Pattern.compile("^(?:.*[ T])?(\\d{1,2})\\s*(?:[:hH.])\\s*(\\d{2})?(?::\\d{2})?\\s*([aApP][mM])?$");
    private static final DateTimeFormatter STRICT = DateTimeFormatter.ofPattern("uuuu-M-d").withResolverStyle(ResolverStyle.STRICT);

    private final int number;
    private final Map<String, ImportColumn> columns;
    private final Map<String, String> values = new LinkedHashMap<>();
    private final Map<String, String> shown;
    private final ImportContext ctx;
    private final List<ImportException> problems = new ArrayList<>();

    ImportRow(int number, List<ImportColumn> columns, Map<String, String> raw, ImportContext ctx) {
        this.number = number;
        this.columns = new LinkedHashMap<>();
        for (ImportColumn c : columns) {
            this.columns.put(c.key(), c);
            String v = raw.get(c.key());
            values.put(c.key(), v == null ? "" : v);
        }
        this.shown = new LinkedHashMap<>(raw);
        this.ctx = ctx;
    }

    int number() {
        return number;
    }

    /** The cells as they are in the file, by column key, for the columns the file has. */
    Map<String, String> values() {
        return shown;
    }

    List<ImportException> problems() {
        return problems;
    }

    void problem(String code, Object... args) {
        problems.add(new ImportException(code, args));
    }

    ImportColumn column(String key) {
        ImportColumn c = columns.get(key);
        if (c == null) throw new IllegalStateException("No import column " + key);
        return c;
    }

    private String raw(ImportColumn c) {
        String v = values.get(c.key());
        if (v.isEmpty() && c.required()) problem("required", c);
        return v.isEmpty() ? null : v;
    }

    String text(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        if (v.length() > c.maxLength()) {
            problem("tooLong", c, c.maxLength());
            return null;
        }
        if (c.kind() == Kind.EMAIL) {
            if (!EMAIL.matcher(v).matches()) {
                problem("email", c, v);
                return null;
            }
            return v.toLowerCase(Locale.ROOT);
        }
        return v;
    }

    /** The stored value of a choice, or {@code null} when the cell is empty or holds something else. */
    String choice(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        ImportColumn.Choice choice = c.choice(v);
        if (choice == null) {
            problem("choice", c, v, c.choices());
            return null;
        }
        return choice.value();
    }

    LocalDate date(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        LocalDate d = parseDate(v);
        if (d == null) problem("date", c, v);
        return d;
    }

    LocalTime time(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        LocalTime t = parseTime(v);
        if (t == null) problem("time", c, v);
        return t;
    }

    /** A number that is zero or more. */
    BigDecimal amount(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        BigDecimal n = parseNumber(v);
        if (n == null) {
            problem("number", c, v);
            return null;
        }
        if (n.signum() < 0) {
            problem("negative", c);
            return null;
        }
        return n;
    }

    Boolean yesNo(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        String n = ImportColumn.norm(v);
        if (List.of("yes", "y", "true", "1", "oui", "o", "vrai", "x", "نعم").contains(n)) return true;
        if (List.of("no", "n", "false", "0", "non", "faux", "لا").contains(n)) return false;
        problem("yesNo", c, v);
        return null;
    }

    /** The team member written in the cell, by name or e-mail address. */
    UUID person(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        List<UUID> found = ctx.people(v);
        if (found.size() == 1) return found.get(0);
        problem(found.isEmpty() ? "personNotFound" : "personAmbiguous", c, v);
        return null;
    }

    /** The company written in the cell, by name. */
    UUID company(String key) {
        ImportColumn c = column(key);
        String v = raw(c);
        if (v == null) return null;
        List<UUID> found = ctx.companies(v);
        if (found.size() == 1) return found.get(0);
        problem(found.isEmpty() ? "companyNotFound" : "companyAmbiguous", c, v);
        return null;
    }

    // ── Reading values ──

    /** 2027-01-15, or day first as people write it here: 15/01/2027, 15-01-2027, 15.01.27. */
    static LocalDate parseDate(String v) {
        String s = v.strip();
        Matcher iso = ISO_DATE.matcher(s);
        if (iso.matches()) return day(iso.group(1), iso.group(2), iso.group(3));
        Matcher m = DAY_FIRST.matcher(s);
        if (m.matches()) {
            String year = m.group(3).length() == 2 ? "20" + m.group(3) : m.group(3);
            return day(year, m.group(2), m.group(1));
        }
        return null;
    }

    private static LocalDate day(String year, String month, String day) {
        try {
            return LocalDate.parse(year + "-" + month + "-" + day, STRICT);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 14:30, 9:05, 14h30, 14h, 2:30 pm. */
    static LocalTime parseTime(String v) {
        Matcher m = CLOCK.matcher(v.strip());
        if (!m.matches()) return null;
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        String half = m.group(3) == null ? null : m.group(3).toLowerCase(Locale.ROOT);
        if (half != null) {
            if (hour < 1 || hour > 12) return null;
            hour = hour % 12 + ("pm".equals(half) ? 12 : 0);
        }
        if (hour > 23 || minute > 59) return null;
        return LocalTime.of(hour, minute);
    }

    /** 1234.5, 1 234,50, 1,234.50, 1.234,50 and a currency written after the figure. */
    static BigDecimal parseNumber(String v) {
        String s = v.replaceAll("[\\s\\u00A0\\u202F]", "").replaceAll("(?i)(mad|dhs?|dirhams?|€|\\$|%)$", "");
        if (s.isEmpty()) return null;
        int comma = s.lastIndexOf(',');
        int dot = s.lastIndexOf('.');
        if (comma >= 0 && dot >= 0) {
            s = comma > dot ? s.replace(".", "").replace(',', '.') : s.replace(",", "");
        } else if (comma >= 0) {
            // A comma alone is the decimal comma, as figures are written in French.
            if (s.indexOf(',') != comma) return null;
            s = s.replace(',', '.');
        }
        if (!s.matches("-?\\d+(\\.\\d+)?")) return null;
        return new BigDecimal(s);
    }
}
