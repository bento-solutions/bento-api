package com.bento.crm.payroll;

import java.util.Map;

/** The consent notice of the public application form until the organization writes its own. */
final class ConsentTexts {

    private ConsentTexts() {}

    static final Map<String, String> DEFAULTS = Map.of(
            "en", "I agree that the information and documents I send with this application are used by the company offering this position, "
                    + "only to study my application and prepare a possible hire. They are seen only by the people in charge of recruitment, "
                    + "are kept no longer than this purpose requires, and may be read with automated tools that help fill in my file; "
                    + "a person always makes the decision. Under Moroccan law 09-08 I can ask the company to see, correct or delete my data, "
                    + "or object to its use.",
            "fr", "J'accepte que les informations et documents envoyés avec cette candidature soient utilisés par l'entreprise qui propose ce poste, "
                    + "uniquement pour étudier ma candidature et préparer une éventuelle embauche. Ils ne sont vus que par les personnes chargées "
                    + "du recrutement, ne sont pas conservés plus longtemps que nécessaire, et peuvent être lus par des outils automatiques qui "
                    + "aident à remplir mon dossier ; la décision est toujours prise par une personne. Conformément à la loi marocaine 09-08, "
                    + "je peux demander à l'entreprise d'accéder à mes données, de les corriger ou de les supprimer, ou m'opposer à leur utilisation.",
            "ar", "أوافق على أن تستعمل الشركة صاحبة هذا العرض المعلومات والوثائق المرسلة مع هذا الترشيح لغرض وحيد هو دراسة ترشيحي "
                    + "والتحضير لتوظيف محتمل. لا يطّلع عليها إلا الأشخاص المكلفون بالتوظيف، ولا يُحتفظ بها أكثر من المدة اللازمة لذلك، "
                    + "ويمكن أن تقرأها أدوات آلية تساعد على ملء ملفي، ويبقى القرار دائمًا بيد شخص. وفقًا للقانون المغربي 09-08، "
                    + "يمكنني أن أطلب من الشركة الاطلاع على بياناتي أو تصحيحها أو حذفها، أو أن أعترض على استعمالها.");
}
