package com.bento.crm.dataimport;

import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.ImportColumn.Choice;
import com.bento.crm.dataimport.ImportColumn.Kind;
import com.bento.crm.task.dto.CreateTaskRequest;
import com.bento.crm.task.model.Task;
import com.bento.crm.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.util.List;
import java.util.UUID;

/** Tasks, created as {@code POST /tasks} creates them; the person who imports is the one who assigned them. */
@Component
@RequiredArgsConstructor
class TaskImporter implements EntityImporter {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("title", true, 255, "Title", "Titre", "العنوان", "task", "tâche", "name", "nom", "subject", "objet"),
            ImportColumn.text("description", false, 8000, "Description", "Description", "الوصف", "details", "détails", "notes"),
            ImportColumn.choice("status", "Status", "Statut", "الحالة", List.of("state", "état"),
                    Choice.of("TODO", "To do", "À faire", "للإنجاز", "todo", "open", "ouverte", "a faire"),
                    Choice.of("IN_PROGRESS", "In progress", "En cours", "قيد الإنجاز", "doing", "started"),
                    Choice.of("DONE", "Done", "Terminée", "منجزة", "completed", "closed", "terminé", "fait", "faite"),
                    Choice.of("BLOCKED", "Blocked", "Bloquée", "معلقة", "bloqué", "on hold", "en attente")),
            ImportColumn.choice("priority", "Priority", "Priorité", "الأولوية", List.of(),
                    Choice.of("URGENT", "Urgent", "Urgente", "عاجلة", "high", "haute", "élevée"),
                    Choice.of("MEDIUM", "Medium", "Moyenne", "متوسطة", "normal", "normale"),
                    Choice.of("LOW", "Low", "Basse", "منخفضة", "faible")),
            ImportColumn.of("dueDate", Kind.DATE, false, "Due date", "Échéance", "تاريخ الاستحقاق", "due", "deadline", "date",
                    "date d'échéance", "date limite"),
            ImportColumn.of("assignedTo", Kind.PERSON, false, "Assigned to", "Responsable", "المسؤول", "assignee", "owner",
                    "assigné à", "attribuée à"),
            ImportColumn.of("company", Kind.COMPANY, false, "Company", "Société", "الشركة", "client", "customer", "partner",
                    "partenaire"));

    private final TaskService tasks;
    private final BeanCheck check;

    @Override
    public String entity() {
        return "TASKS";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public List<List<String>> examples() {
        return List.of(
                List.of("Rappeler pour le devis", "Relance après la visite", "TODO", "URGENT", "15/01/2027", "", ""),
                List.of("Préparer le dossier de consultation", "", "IN_PROGRESS", "MEDIUM", "29/01/2027", "", ""));
    }

    @Override
    public boolean mayImport() {
        return CurrentUser.hasAuthority("TASKS_CREATE");
    }

    @Override
    public boolean mayUndo() {
        return CurrentUser.hasAuthority("TASKS_DELETE");
    }

    @Override
    public Prepared prepare(ImportRow row, ImportContext ctx) {
        CreateTaskRequest r = new CreateTaskRequest();
        r.setTitle(row.text("title"));
        r.setDescription(row.text("description"));
        String status = row.choice("status");
        String priority = row.choice("priority");
        r.setDueDate(row.date("dueDate"));
        r.setAssignedToUserId(row.person("assignedTo"));
        UUID partnerId = row.company("company");
        if (!row.problems().isEmpty()) return null;

        r.setStatus(status == null ? Task.TaskStatus.TODO : Task.TaskStatus.valueOf(status));
        r.setPriority(priority == null ? null : Task.Priority.valueOf(priority));
        r.setAssignedByUserId(CurrentUser.idOrNull());
        if (partnerId != null) {
            r.setRelatedEntityType(RelatedEntityType.PARTNER);
            r.setRelatedEntityId(partnerId);
        }

        // The same task: same title, same due date, for the same company.
        Boolean exists = ctx.jdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM task WHERE organization_id = ? AND deleted_at IS NULL AND lower(title) = lower(?)
                    AND due_date IS NOT DISTINCT FROM CAST(? AS date) AND related_entity_id IS NOT DISTINCT FROM CAST(? AS uuid))
                """, Boolean.class, ctx.organizationId(), r.getTitle(), r.getDueDate() == null ? null : Date.valueOf(r.getDueDate()),
                partnerId);
        String key = ImportColumn.norm(r.getTitle()) + "|" + r.getDueDate() + "|" + partnerId;
        return new Prepared(key, Boolean.TRUE.equals(exists), r);
    }

    @Override
    public UUID create(Object request) {
        check.valid(request);
        return tasks.createTask((CreateTaskRequest) request).getId();
    }

    @Override
    public Undone undo(UUID id) {
        try {
            tasks.deleteTask(id);
        } catch (ResourceNotFoundException e) {
            return Undone.GONE;
        }
        return Undone.REMOVED;
    }
}
