package com.bento.crm.dataimport;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The sentences an import writes into its answers and into the error file, in English, French and Arabic.
 * They live here, next to the column titles, because the error file is produced on the server.
 */
final class ImportText {

    static final int EN = 0;
    static final int FR = 1;
    static final int AR = 2;

    private static final Map<String, String[]> TEXT = new LinkedHashMap<>();

    private static void put(String code, String en, String fr, String ar) {
        TEXT.put(code, new String[] {en, fr, ar});
    }

    static {
        // The whole file
        put("emptyFile", "The file is empty.", "Le fichier est vide.", "الملف فارغ.");
        put("fileType", "Use a CSV or XLSX file.", "Utilisez un fichier CSV ou XLSX.", "استخدم ملف CSV أو XLSX.");
        put("unreadable", "This file cannot be read. Save it again as CSV or XLSX.",
                "Ce fichier est illisible. Enregistrez-le de nouveau en CSV ou XLSX.",
                "تعذرت قراءة هذا الملف. احفظه من جديد بصيغة CSV أو XLSX.");
        put("noRows", "The file has column titles but no lines under them.",
                "Le fichier contient les titres des colonnes mais aucune ligne en dessous.",
                "يحتوي الملف على عناوين الأعمدة دون أي سطر تحتها.");
        put("tooManyRows", "A file holds {0} lines at most. Split it into several files.",
                "Un fichier contient {0} lignes au maximum. Découpez-le en plusieurs fichiers.",
                "يحتوي الملف على {0} سطر كحد أقصى. قسّمه إلى عدة ملفات.");
        put("tooManyColumns", "A file holds {0} columns at most.", "Un fichier contient {0} colonnes au maximum.",
                "يحتوي الملف على {0} عمودا كحد أقصى.");
        put("missingColumn", "Choose the column of the file that holds: {0}.",
                "Choisissez la colonne du fichier qui contient : {0}.", "اختر عمود الملف الذي يحتوي على: {0}.");
        put("badMapping", "The column choices do not match this file. Choose the file again.",
                "Les colonnes choisies ne correspondent pas à ce fichier. Choisissez de nouveau le fichier.",
                "الأعمدة المختارة لا تطابق هذا الملف. اختر الملف من جديد.");
        put("unknownEntity", "This kind of import does not exist.", "Ce type d'import n'existe pas.",
                "هذا النوع من الاستيراد غير موجود.");
        put("notAllowed", "Your role does not allow creating these records.",
                "Votre rôle ne permet pas de créer ces fiches.", "دورك لا يسمح بإنشاء هذه السجلات.");
        put("undoNotAllowed", "Your role does not allow deleting these records.",
                "Votre rôle ne permet pas de supprimer ces fiches.", "دورك لا يسمح بحذف هذه السجلات.");
        put("alreadyUndone", "The data of this import was already removed.",
                "Les données de cet import ont déjà été retirées.", "سبق سحب بيانات هذا الاستيراد.");
        put("errorColumn", "Error", "Erreur", "الخطأ");

        // One line
        put("required", "{0} is empty", "{0} est vide", "{0} فارغ");
        put("tooLong", "{0} is too long ({1} characters at most)", "{0} est trop long ({1} caractères au maximum)",
                "{0} طويل جدا ({1} حرفا كحد أقصى)");
        put("choice", "{0}: \"{1}\" is not one of {2}", "{0} : « {1} » ne fait pas partie de {2}",
                "{0}: \"{1}\" ليس من بين {2}");
        put("date", "{0}: \"{1}\" is not a date (write 15/01/2027)", "{0} : « {1} » n'est pas une date (écrivez 15/01/2027)",
                "{0}: \"{1}\" ليس تاريخا (اكتب 15/01/2027)");
        put("time", "{0}: \"{1}\" is not a time (write 14:30)", "{0} : « {1} » n'est pas une heure (écrivez 14:30)",
                "{0}: \"{1}\" ليس وقتا (اكتب 14:30)");
        put("number", "{0}: \"{1}\" is not a number", "{0} : « {1} » n'est pas un nombre", "{0}: \"{1}\" ليس رقما");
        put("negative", "{0} cannot be negative", "{0} ne peut pas être négatif", "{0} لا يمكن أن يكون سالبا");
        put("yesNo", "{0}: write yes or no instead of \"{1}\"", "{0} : écrivez oui ou non à la place de « {1} »",
                "{0}: اكتب نعم أو لا بدلا من \"{1}\"");
        put("email", "{0}: \"{1}\" is not an e-mail address", "{0} : « {1} » n'est pas une adresse e-mail",
                "{0}: \"{1}\" ليس عنوان بريد إلكتروني");
        put("personNotFound", "{0}: nobody in the team is called \"{1}\"", "{0} : personne dans l'équipe ne s'appelle « {1} »",
                "{0}: لا أحد في الفريق يحمل الاسم \"{1}\"");
        put("personAmbiguous", "{0}: several people are called \"{1}\"; write their e-mail address",
                "{0} : plusieurs personnes s'appellent « {1} » ; écrivez leur adresse e-mail",
                "{0}: عدة أشخاص يحملون الاسم \"{1}\"؛ اكتب عنوان البريد الإلكتروني");
        put("companyNotFound", "{0}: no company is called \"{1}\"; import or create it first",
                "{0} : aucune société ne s'appelle « {1} » ; importez-la ou créez-la d'abord",
                "{0}: لا توجد شركة باسم \"{1}\"؛ استوردها أو أنشئها أولا");
        put("companyAmbiguous", "{0}: several companies are called \"{1}\"", "{0} : plusieurs sociétés s'appellent « {1} »",
                "{0}: عدة شركات تحمل الاسم \"{1}\"");
        put("endBeforeStart", "The event ends before it starts", "L'événement se termine avant de commencer",
                "ينتهي الحدث قبل أن يبدأ");
        put("endTimeAlone", "An end time needs a start time", "Une heure de fin demande une heure de début",
                "وقت النهاية يتطلب وقت بداية");
        put("refused", "Refused: {0}", "Refusé : {0}", "مرفوض: {0}");
        put("failed", "Could not be saved", "N'a pas pu être enregistrée", "تعذر الحفظ");
        put("yes", "Yes", "Oui", "نعم");
        put("no", "No", "Non", "لا");
        put("duplicateExisting", "Already in Bento", "Déjà dans Bento", "موجود مسبقا في Bento");
        put("duplicateInFile", "Same as line {0} of the file", "Identique à la ligne {0} du fichier",
                "مطابق للسطر {0} من الملف");
    }

    private ImportText() {}

    /** en → 0, fr → 1, ar → 2; anything else is English. */
    static int lang(String code) {
        if (code == null) return EN;
        String c = code.toLowerCase(java.util.Locale.ROOT);
        return c.startsWith("fr") ? FR : c.startsWith("ar") ? AR : EN;
    }

    static String of(int lang, String code, Object... args) {
        String[] t = TEXT.get(code);
        String s = t == null ? code : t[lang];
        if (args != null) {
            for (int i = 0; i < args.length; i++) s = s.replace("{" + i + "}", text(lang, args[i]));
        }
        return s;
    }

    /** A column is named by its title, and its choices are listed, in the reader's language. */
    private static String text(int lang, Object arg) {
        if (arg instanceof ImportColumn c) return c.label(lang);
        if (arg instanceof java.util.List<?> list && !list.isEmpty() && list.get(0) instanceof ImportColumn.Choice) {
            StringBuilder b = new StringBuilder();
            for (Object o : list) b.append(b.length() == 0 ? "" : ", ").append(((ImportColumn.Choice) o).labels()[lang]);
            return b.toString();
        }
        return String.valueOf(arg);
    }

    static String of(int lang, ImportException e) {
        return of(lang, e.code(), e.args());
    }
}
