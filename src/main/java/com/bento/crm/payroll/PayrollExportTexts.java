package com.bento.crm.payroll;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The wording of the Excel exports in the three languages of the interface, the same as on the screens. */
final class PayrollExportTexts {

    static final List<String> LANGUAGES = List.of("en", "fr", "ar");

    /** key | English | French | Arabic */
    private static final String TABLE = """
            sheet.payroll | Payroll | Paie | الأجور
            sheet.lines | Payslip lines | Lignes de bulletin | بنود أوراق الأداء
            sheet.breakdown | Breakdown | Ventilation | التفصيل
            sheet.employees | Employees | Salariés | الموظفون
            sheet.family | Family | Famille | الأسرة
            sheet.qualifications | Qualifications | Qualifications | المؤهلات
            title.payroll | Payroll of | Paie de | أجور
            title.employees | Employees on | Salariés au | الموظفون بتاريخ
            title.paidOn | Payment date: | Date de paiement : | تاريخ الأداء:
            title.mad | Amounts in MAD | Montants en MAD | المبالغ بالدرهم
            total | Total | Total | المجموع
            yes | Yes | Oui | نعم
            no | No | Non | لا
            status.DRAFT | Draft | Brouillon | مسودة
            status.VALIDATED | Validated | Validé | مصادق عليه
            band.identity | Identity | Identité | الهوية
            band.contract | Contract | Contrat | العقد
            band.organisation | Grade & unit | Grade et unité | الدرجة والوحدة
            band.time | Days | Jours | الأيام
            band.pay | Gross salary | Salaire brut | الأجر الإجمالي
            band.nonTaxable | Non-taxable, added to the net | Non imposable, ajouté au net | غير خاضع، يضاف إلى الصافي
            band.contributions | Employee contributions | Cotisations salariales | اشتراكات الأجير
            band.tax | Income tax | Impôt sur le revenu | الضريبة على الدخل
            band.net | Deductions and net | Retenues et net | الاقتطاعات والصافي
            band.employer | Employer contributions | Charges patronales | تحملات المشغل
            band.advantages | Allowances and benefits (per month) | Avantages et indemnités (par mois) | الامتيازات والتعويضات (شهريًا)
            band.salary | Salary | Salaire | الأجر
            band.calculation | Payroll calculation | Calcul de la paie | حساب الأجر
            band.family | Family | Famille | الأسرة
            band.bank | Bank | Banque | البنك
            band.deductions | Recurring deductions (per month) | Retenues récurrentes (par mois) | اقتطاعات متكررة (شهريًا)
            name | Name | Nom | الاسم
            lastName | Last name | Nom | الاسم العائلي
            firstName | First name | Prénom | الاسم الشخصي
            cin | CIN | CIN | رقم البطاقة الوطنية
            cnss | CNSS number | N° CNSS | رقم الضمان الاجتماعي
            cimr | CIMR number | N° CIMR | رقم CIMR
            cimrEmployee | CIMR employee rate | Taux CIMR salarié | نسبة CIMR الأجير
            cimrEmployer | CIMR employer rate | Taux CIMR employeur | نسبة CIMR المشغل
            job | Job title | Poste | الوظيفة
            unit | Org unit (current) | Unité (actuelle) | الوحدة (الحالية)
            grade | Grade (current) | Grade (actuel) | الدرجة (الحالية)
            department | Department | Service | القسم
            manager | Manager | Responsable | المسؤول
            bracketMin | Bracket minimum | Fourchette : minimum | السلم: الأدنى
            bracketMid | Bracket midpoint | Fourchette : médiane | السلم: الوسط
            bracketMax | Bracket maximum | Fourchette : maximum | السلم: الأقصى
            bracketStatus | Position in the bracket | Position dans la fourchette | الموقع في السلم
            bracket.INSIDE | In bracket | Dans la fourchette | داخل السلم
            bracket.BELOW | Below | En dessous | أقل
            bracket.ABOVE | Above | Au-dessus | أعلى
            bracket.NO_BRACKET | No bracket | Sans fourchette | بدون سلم
            costCenter | Cost center | Centre de coût | مركز التكلفة
            contract | Contract | Contrat | العقد
            contract.CDI | Permanent (CDI) | CDI | عقد غير محدد المدة
            contract.CDD | Fixed term (CDD) | CDD | عقد محدد المدة
            contract.ANAPEC | ANAPEC | ANAPEC | أنابيك
            contract.INTERN | Intern | Stagiaire | متدرب
            contract.OTHER | Other | Autre | أخرى
            hireDate | Hire date | Date d'embauche | تاريخ التوظيف
            exitDate | Exit date | Date de sortie | تاريخ المغادرة
            seniorityDate | Seniority from | Ancienneté depuis le | الأقدمية منذ
            seniorityYears | Years of seniority | Années d'ancienneté | سنوات الأقدمية
            weeklyHours | Weekly hours | Heures par semaine | الساعات الأسبوعية
            workMode | Work mode | Mode de travail | نمط العمل
            mode.ONSITE | On site | Sur site | حضوري
            mode.REMOTE | Remote | Télétravail | عن بعد
            mode.HYBRID | Hybrid | Hybride | مختلط
            marital | Marital status | Situation familiale | الحالة العائلية
            marital.SINGLE | Single | Célibataire | أعزب (عزباء)
            marital.MARRIED | Married | Marié(e) | متزوج(ة)
            marital.DIVORCED | Divorced | Divorcé(e) | مطلق(ة)
            marital.WIDOWED | Widowed | Veuf (veuve) | أرمل(ة)
            dependents | Dependants for income tax | Personnes à charge pour l'IR | المُعالون في الضريبة على الدخل
            fromFamily | Dependants from the family records | Personnes à charge d'après la famille enregistrée | المُعالون حسب سجلات الأسرة
            daysWorked | Days paid | Jours payés | الأيام المؤداة
            daysInMonth | Days in the month | Jours du mois | أيام الشهر
            daysPresent | Days present | Jours de présence | أيام الحضور
            paidLeave | Paid leave days | Jours de congé payé | أيام العطلة المؤداة
            sickDays | Sick days | Jours de maladie | أيام المرض
            otherAbsence | Other absence days | Autres jours d'absence | أيام غياب أخرى
            baseSalary | Monthly base salary | Salaire de base mensuel | الأجر الأساسي الشهري
            fullGross | Gross for a full month (with seniority, before bonuses and overtime) | Brut d'un mois complet (avec ancienneté, avant primes ponctuelles et heures sup.) | الإجمالي لشهر كامل (مع الأقدمية، قبل المكافآت والساعات الإضافية)
            line.BASE | Base salary earned | Salaire de base du mois | الأجر الأساسي للشهر
            line.UNPAID_LEAVE | Unpaid absence | Absences non rémunérées | غياب غير مؤدى عنه
            line.SICK_WAITING | Sick leave, waiting days | Maladie, délai de carence | المرض: أيام الانتظار
            line.SICK_CNSS | Sick leave paid by the CNSS | Maladie indemnisée par la CNSS | مرض يعوضه الصندوق
            line.CNSS_LEAVE | Leave paid by the CNSS | Congé indemnisé par la CNSS | عطلة يعوضها الصندوق
            line.SENIORITY | Seniority bonus | Prime d'ancienneté | منحة الأقدمية
            line.OVERTIME_25 | Overtime +25% | Heures sup. +25 % | ساعات إضافية +25%
            line.OVERTIME_50 | Overtime +50% | Heures sup. +50 % | ساعات إضافية +50%
            line.OVERTIME_100 | Overtime +100% | Heures sup. +100 % | ساعات إضافية +100%
            line.LEAVE_PAYOUT | Leave paid out | Indemnité compensatrice de congés | تعويض العطل غير المستعملة
            line.CNSS_EMPLOYEE | CNSS (employee) | CNSS (salarié) | الضمان الاجتماعي (الأجير)
            line.AMO_EMPLOYEE | AMO (employee) | AMO (salarié) | التأمين الصحي (الأجير)
            line.CIMR_EMPLOYEE | CIMR (employee) | CIMR (salarié) | CIMR (الأجير)
            line.CNSS_EMPLOYER | CNSS (employer) | CNSS (patronale) | الضمان الاجتماعي (المشغل)
            line.AMO_EMPLOYER | AMO (employer) | AMO (patronale) | التأمين الصحي (المشغل)
            line.AMO_SOLIDARITY | AMO solidarity contribution | AMO, participation de solidarité | مساهمة التضامن (التأمين الصحي)
            line.FAMILY_ALLOWANCE | Family allowances | Prestations familiales | التعويضات العائلية
            line.TRAINING_TAX | Professional training tax | Taxe de formation professionnelle | رسم التكوين المهني
            line.CIMR_EMPLOYER | CIMR (employer) | CIMR (patronale) | CIMR (المشغل)
            line.IR_HOME_LOAN | Home-loan interest deducted | Intérêts du prêt logement déduits | فوائد قرض السكن المخصومة
            line.IR_PENSION | Voluntary pension deducted | Retraite volontaire déduite | التقاعد الاختياري المخصوم
            aboveCap | above the exemption cap | au-delà du plafond | فوق سقف الإعفاء
            nonTaxable | non-taxable | non imposable | غير خاضع
            taxableGross | Taxable gross | Brut imposable | الإجمالي الخاضع
            grossTotal | Gross salaries (taxable and non-taxable) | Salaires bruts (imposable et non imposable) | الأجور الإجمالية (الخاضعة وغير الخاضعة)
            grossCnss | Gross subject to the CNSS | Brut soumis à la CNSS | الإجمالي الخاضع للضمان
            socialTotal | Total employee contributions | Total cotisations salariales | مجموع اشتراكات الأجير
            proExpenses | Professional expenses | Frais professionnels | المصاريف المهنية
            netTaxable | Net taxable | Net imposable | الصافي الخاضع للضريبة
            irBefore | Income tax before the family deduction | IR avant réduction pour charges de famille | الضريبة قبل الخصم العائلي
            familyDeduction | Family deduction | Réduction pour charges de famille | الخصم عن الأعباء العائلية
            ir | Income tax due | IR retenu | الضريبة المقتطعة
            deductionsTotal | Total advances, loans and deductions | Total avances, prêts et retenues | مجموع التسبيقات والقروض والاقتطاعات
            netPay | Net to pay | Net à payer | الصافي للأداء
            employerTotal | Total employer contributions | Total charges patronales | مجموع تحملات المشغل
            code | Code | Code | الرمز
            label | Item | Rubrique | البند
            base | Base | Base | الأساس
            rate | Rate | Taux | النسبة
            quantity | Quantity | Nombre | العدد
            amount | Amount | Montant | المبلغ
            side | Employee or employer | Salarié ou employeur | الأجير أو المشغل
            side.employee | Employee | Salarié | الأجير
            side.employer | Employer | Employeur | المشغل
            type | Type | Nature | النوع
            type.GAIN | Pay | Gain | أجر
            type.DEDUCTION | Deduction | Retenue | اقتطاع
            type.EMPLOYER | Employer contribution | Charge patronale | تحمل المشغل
            type.INFO | Subtotal or information | Sous-total ou information | مجموع جزئي أو معلومة
            group | Group | Groupe | المجموعة
            group.GROSS | Added to the gross | Ajouté au brut | يضاف إلى الإجمالي
            group.ADD_TO_NET | Added to the net | Ajouté au net | يضاف إلى الصافي
            group.DEDUCT_FROM_NET | Deducted from the net | Retenu sur le net | يقتطع من الصافي
            group.CONTRIBUTION | Contributions and IR | Cotisations et IR | الاشتراكات والضريبة
            paid | Paid | Versé | المدفوع
            deducted | Deducted | Retenu | المقتطع
            empRate | Employee rate | Taux salarial | نسبة الأجير
            erRate | Employer rate | Taux patronal | نسبة المشغل
            erShare | Employer share | Part patronale | حصة المشغل
            debit | Account debited | Compte débité | الحساب المدين
            credit | Account credited | Compte crédité | الحساب الدائن
            erCredit | Account credited (employer share) | Compte crédité (part patronale) | الحساب الدائن (حصة المشغل)
            email | Email | E-mail | البريد الإلكتروني
            phone | Phone | Téléphone | الهاتف
            address | Address | Adresse | العنوان
            employed | Employed | En poste | في العمل
            notes | Notes | Notes | ملاحظات
            housing | Company housing | Logement de fonction | السكن الوظيفي
            housing.NONE | Not housed | Non logé | غير مسكن
            housing.FREE | Housed free | Logé gratuitement | مسكن مجاناً
            housing.BENEFIT | Benefit in kind | Avantage en nature | امتياز عيني
            housing.ALLOWANCE | Housing allowance | Indemnité de logement | تعويض السكن
            housingAmount | Housing, monthly amount | Logement, montant mensuel | السكن، المبلغ الشهري
            insurer | Insurance | Assurance | التأمين
            policy | Policy number | N° d'adhésion | رقم الانخراط
            homeLoan | Home-loan interest per month (income tax) | Intérêts du prêt logement par mois (IR) | فوائد قرض السكن شهريًا (الضريبة)
            pension | Voluntary pension per month (income tax) | Retraite volontaire par mois (IR) | التقاعد الاختياري شهريًا (الضريبة)
            bank | Bank | Banque | البنك
            rib | RIB | RIB | رقم الحساب البنكي
            spouse | Spouse | Conjoint(e) | الزوج(ة)
            children | Children | Enfants | الأبناء
            counted | Relatives counted as dependants | Proches comptés à charge | الأقارب المحتسبون مُعالين
            employee | Employee | Salarié | الموظف
            employeeCin | Employee's CIN | CIN du salarié | رقم بطاقة الموظف
            relationship | Relationship | Lien | صلة القرابة
            relationship.SPOUSE | Spouse | Conjoint(e) | زوج(ة)
            relationship.CHILD | Child | Enfant | ابن(ة)
            relationship.ADOPTED_CHILD | Adopted child | Enfant adopté | ابن(ة) بالتبني
            relationship.OTHER | Other relative | Autre proche | قريب آخر
            birthDate | Birth date | Date de naissance | تاريخ الازدياد
            age | Age | Âge | السن
            married | Married on | Date du mariage | تاريخ الزواج
            ended | Ended on | Date de fin | تاريخ الانتهاء
            endReason | Reason it ended | Motif de fin | سبب الانتهاء
            end.DIVORCE | Divorce | Divorce | طلاق
            end.DEATH | Death | Décès | وفاة
            earlier | Earlier marriages | Mariages précédents | زيجات سابقة
            work | Work situation | Situation professionnelle | الوضع المهني
            work.WORKING | Works | Travaille | يعمل
            work.NOT_WORKING | Does not work | Ne travaille pas | لا يعمل
            work.RETIRED | Retired | À la retraite | متقاعد
            cover | Own health cover | Couverture médicale propre | تغطية صحية خاصة
            otherParent | Other parent | Autre parent | الوالد(ة) الآخر
            disabled | Disabled child | Enfant en situation de handicap | طفل في وضعية إعاقة
            approved | CNSS approval date | Date de l'accord de la CNSS | تاريخ موافقة الصندوق
            custody | Custody decision | Décision de garde | قرار الحضانة
            custody.EMPLOYEE | The employee | Le salarié | الموظف
            custody.OTHER_PARENT | The other parent | L'autre parent | الوالد(ة) الآخر
            custody.OTHER | Someone else | Une autre personne | شخص آخر
            custodyDate | Decision date | Date de la décision | تاريخ القرار
            custodyFinal | The decision is final | La décision est définitive | القرار نهائي
            atCharge | Dependant of the employee | À la charge du salarié | على عاتق الموظف
            tax | Income tax | Impôt sur le revenu | الضريبة على الدخل
            tax.COUNTED | Counts for income tax | Compte pour l'IR | محتسب في الضريبة
            tax.NEXT_MONTH | Counts from next month | Compte dès le mois prochain | يُحتسب من الشهر المقبل
            tax.NOT_AT_CHARGE | Not a dependant | Pas à charge | ليس مُعالًا
            tax.MARRIAGE_ENDED | Marriage ended | Mariage terminé | زواج منتهٍ
            tax.AGE_LIMIT | Over the age limit | Limite d'âge dépassée | تجاوز حد السن
            tax.LIMIT_UNKNOWN | Age limit to confirm | Limite d'âge à confirmer | حد السن يحتاج إلى تأكيد
            tax.NOT_COVERED | Does not count | Ne compte pas | غير محتسب
            note | Note | Note | ملاحظة
            qualification | Diploma or certification | Diplôme ou certification | الدبلوم أو الشهادة
            category | Category | Catégorie | الفئة
            category.RECRUITMENT | Reason for recruitment | Motif de recrutement | سبب التوظيف
            category.PERSONAL | Personal | Personnel | شخصي
            category.COMPANY | Financed by the company | Financé par l'entreprise | ممول من الشركة
            school | School | Établissement | المؤسسة
            level | Level | Niveau | المستوى
            specialty | Specialty | Spécialité | التخصص
            mention | Honours | Mention | الميزة
            obtainedOn | Date obtained | Date d'obtention | تاريخ الحصول
            obtainedYear | Year obtained | Année d'obtention | سنة الحصول
            comment | Comment | Commentaire | تعليق
            proof | Proof | Justificatif | الإثبات
            sheet.due | Due and paid | Dû et payé | المستحق والمؤدى
            sheet.summary | Summary | Récapitulatif | الملخص
            sheet.byEmployee | By employee | Par salarié | حسب الموظف
            sheet.detail | Detail | Détail | التفاصيل
            sheet.declarations | Declarations | Déclarations | التصريحات
            sheet.months | Months | Mois | الأشهر
            sheet.payments | Ledger payments | Paiements au grand livre | الأداءات في دفتر الأستاذ
            title.contributions | Contributions and income tax: | Cotisations et IR : | الاشتراكات والضريبة:
            title.paidSource | Paid: the payments recorded on the CNSS and IR declarations in Bento. One CNSS payment covers CNSS, AMO, family allowances and the training tax. | Payé : les paiements enregistrés sur les déclarations CNSS et IR dans Bento. Un paiement CNSS couvre la CNSS, l'AMO, les prestations familiales et la taxe de formation. | المؤدى: الأداءات المسجلة على تصريحات الضمان الاجتماعي والضريبة في Bento. أداء واحد للصندوق يشمل الضمان الاجتماعي والتأمين الصحي والتعويضات العائلية ورسم التكوين.
            title.unknownSource | Payment not known: no payment record exists (CIMR), or the amount entered on the declaration does not cover it in full. | Paiement non connu : aucun paiement ne peut être enregistré (CIMR), ou le montant saisi sur la déclaration ne couvre pas tout. | أداء غير معروف: لا يوجد سجل للأداء (CIMR)، أو أن المبلغ المدخل على التصريح لا يغطي الكل.
            title.draftSource | Provisional: months still in draft, nothing is due until they are validated. | Provisoire : mois encore en brouillon, rien n'est dû avant leur validation. | مؤقت: أشهر ما زالت مسودة، لا شيء مستحق قبل المصادقة عليها.
            title.paymentsSource | Payments posted on these accounts, up to the month after the period. Bento does not know which month each one settles. | Paiements passés sur ces comptes, jusqu'au mois qui suit la période. Bento ne sait pas quel mois chacun règle. | الأداءات المسجلة على هذه الحسابات إلى غاية الشهر الموالي للفترة. لا يعرف Bento الشهر الذي يخصه كل أداء.
            item.CNSS | CNSS | CNSS | الضمان الاجتماعي (CNSS)
            item.AMO | AMO | AMO | التأمين الصحي (AMO)
            item.AMO_SOLIDARITY | AMO, solidarity | AMO, solidarité | التأمين الصحي (AMO)، التضامن
            item.CIMR | CIMR | CIMR | CIMR
            item.IR | Income tax (IR) | IR | الضريبة على الدخل (IR)
            item.FAMILY_ALLOWANCE | Family allowances | Prestations familiales | التعويضات العائلية
            item.TRAINING_TAX | Professional training tax | Taxe de formation professionnelle | رسم التكوين المهني
            band.month | Month | Mois | الشهر
            band.bases | Bases | Bases | الأسس
            band.employeePart | Employee share | Part salariale | حصة الأجير
            band.employerPart | Employer share | Part patronale | حصة المشغل
            band.payment | Due and paid | Dû et payé | المستحق والمؤدى
            band.period | Whole period | Toute la période | الفترة كاملة
            band.byMonth | Total by month | Total par mois | المجموع حسب الشهر
            band.typed | Totals typed in (no detail by employee) | Totaux saisis (sans détail par salarié) | مجاميع مدخلة (بدون تفصيل حسب الموظف)
            month | Month | Mois | الشهر
            monthStatus | Payroll | Paie | الأجور
            monthStatus.VALIDATED | Validated | Validée | مصادق عليها
            monthStatus.DRAFT | Draft | Brouillon | مسودة
            monthStatus.TYPED | Totals typed in | Totaux saisis | مجاميع مدخلة
            monthStatus.NONE | No payroll | Pas de paie | لا توجد أجور
            contribution | Contribution | Cotisation | الاشتراك
            contributionBase | Contribution base | Base de cotisation | أساس الاشتراك
            ceiling | Monthly ceiling | Plafond mensuel | السقف الشهري
            ceilingApplied | Ceiling applied | Plafond appliqué | تطبيق السقف
            erAmount | Employer amount | Montant patronal | مبلغ المشغل
            eeAmount | Employee amount | Montant salarial | مبلغ الأجير
            bothAmount | Total | Total | المجموع
            marginalRate | Rate of the tax bracket | Taux de la tranche d'IR | نسبة شريحة الضريبة
            spouseNow | Spouse (family records today) | Conjoint(e) (famille enregistrée à ce jour) | الزوج(ة) (سجلات الأسرة حاليًا)
            childrenNow | Children (family records today) | Enfants (famille enregistrée à ce jour) | الأبناء (سجلات الأسرة حاليًا)
            due | Due | Dû | المستحق
            provisional | Provisional (draft month) | Provisoire (mois en brouillon) | مؤقت (شهر مسودة)
            duePaid | Paid | Payé | المؤدى
            remaining | Remaining | Reste à payer | الباقي
            unknown | Payment not known | Paiement non connu | أداء غير معروف
            payStatus | Payment | Paiement | الأداء
            pay.PAID | Paid | Payé | مؤدى
            pay.UNPAID | Not paid | Non payé | غير مؤدى
            pay.FILED | Filed, not paid | Déposé, non payé | مودع، غير مؤدى
            pay.PARTIAL | Paid in part, not split by contribution | Payé en partie, sans répartition par cotisation | مؤدى جزئيًا، بدون توزيع حسب الاشتراك
            pay.NO_AMOUNT | Paid, amount not entered | Payé, montant non saisi | مؤدى، المبلغ غير مدخل
            pay.NO_RECORD | Bento keeps no payment record | Bento ne garde pas ce paiement | لا يحتفظ Bento بسجل لهذا الأداء
            pay.NOT_VALIDATED | Month not validated | Mois non validé | الشهر غير مصادق عليه
            paidOn | Paid on | Payé le | تاريخ الأداء
            dueDate | Deadline | Échéance | آخر أجل
            declaration | Declaration | Déclaration | التصريح
            declaration.CNSS | CNSS | CNSS | الضمان الاجتماعي
            declaration.IR | Income tax (IR) | IR | الضريبة على الدخل
            covers | Covers | Couvre | يشمل
            declarationStatus | Status | Statut | الحالة
            declared.TO_PREPARE | To prepare | À préparer | للإعداد
            declared.FILED | Filed | Déposée | مودع
            declared.PAID | Paid | Payée | مؤدى
            overdue | Overdue | En retard | متأخر
            declarationDue | Due for the whole declaration | Dû pour toute la déclaration | المستحق عن التصريح كاملًا
            principal | Amount paid (principal) | Montant payé (principal) | المبلغ المؤدى (الأصل)
            difference | Due less paid | Dû moins payé | المستحق ناقص المؤدى
            penalty | Penalty | Pénalité | الغرامة
            surcharge | Late surcharge | Majoration de retard | زيادة التأخير
            filedOn | Filed on | Déposée le | تاريخ الإيداع
            method | Payment method | Mode de paiement | طريقة الأداء
            method.ES | Cash | Espèces | نقدًا
            method.CH | Cheque | Chèque | شيك
            method.SIR | Simpl-IR | Simpl-IR | Simpl-IR
            reference | Reference | Référence | المرجع
            receipt | Receipt number | N° de quittance | رقم الوصل
            headcount | Employees | Salariés | عدد الموظفين
            typedEmployee | Employee contributions (CNSS, AMO, CIMR together) | Cotisations salariales (CNSS, AMO, CIMR ensemble) | اشتراكات الأجراء (مجتمعة)
            typedEmployer | Employer contributions (together) | Charges patronales (ensemble) | تحملات المشغل (مجتمعة)
            typedTax | Income tax | IR | الضريبة على الدخل
            date | Date | Date | التاريخ
            account | Account | Compte | الحساب
            accountName | Account name | Intitulé du compte | اسم الحساب
            settles | Contributions on this account | Cotisations de ce compte | اشتراكات هذا الحساب
            description | Description | Libellé | الوصف
            """;

    private static final Map<String, String[]> WORDS = new HashMap<>();

    static {
        for (String line : TABLE.split("\n")) {
            String[] p = line.strip().split(" \\| ");
            if (p.length != 4 || WORDS.put(p[0], new String[]{p[1], p[2], p[3]}) != null) {
                throw new IllegalStateException("Export wording: " + line);
            }
        }
    }

    private final int at;
    private final String language;

    /** An unknown or missing language gives French, the language of the payslips. */
    PayrollExportTexts(String lang) {
        String asked = lang == null ? "" : lang.trim().toLowerCase(Locale.ROOT);
        language = LANGUAGES.contains(asked) ? asked : "fr";
        at = LANGUAGES.indexOf(language);
    }

    String t(String key) {
        String[] w = WORDS.get(key);
        if (w == null) throw new IllegalArgumentException("No export wording for " + key);
        return w[at];
    }

    boolean has(String key) {
        return WORDS.containsKey(key);
    }

    /** The word for a stored code (contract type, marital status…); the code itself when it is a new one. */
    String code(String family, String code) {
        if (code == null) return null;
        String key = family + "." + code;
        return WORDS.containsKey(key) ? t(key) : code;
    }

    String yesNo(Boolean v) {
        return v == null ? null : t(v ? "yes" : "no");
    }

    boolean rightToLeft() {
        return "ar".equals(language);
    }

    Locale locale() {
        return Locale.forLanguageTag(rightToLeft() ? "ar-MA" : language);
    }
}
