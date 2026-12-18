-- Projects (the "mission" table): one per won deal, parent of the deal's customer and vendor invoices,
-- tasks and tickets, and a cost center of its own.

-- 1. One project per deal. Where a deal already has several, the oldest keeps the link; the others
--    lose it (nothing is deleted) and say which deal they came from.
WITH ranked AS (
    SELECT id, deal_id, ROW_NUMBER() OVER (PARTITION BY organization_id, deal_id ORDER BY created_at, id) AS n
    FROM mission WHERE deal_id IS NOT NULL AND deleted_at IS NULL
)
UPDATE mission m
SET description = LEFT('[Ancienne affaire ' || r.deal_id || ' : un seul projet par affaire] ' || COALESCE(m.description, ''), 2000),
    deal_id = NULL, updated_at = now()
FROM ranked r WHERE r.id = m.id AND r.n > 1;

CREATE UNIQUE INDEX uq_mission_deal ON mission (organization_id, deal_id) WHERE deal_id IS NOT NULL AND deleted_at IS NULL;

-- 2. A project for every won deal that has none (won = past OPEN and not lost).
INSERT INTO mission (organization_id, partner_id, name, status, fee_amount, deal_id)
SELECT d.organization_id, d.partner_id, LEFT(COALESCE(NULLIF(TRIM(d.title), ''), 'Projet'), 160), 'PLANNED',
       GREATEST(COALESCE(d.amount, (SELECT SUM(l.total) FROM deal_order_line l WHERE l.deal_id = d.id AND l.deleted_at IS NULL),
                         d.order_total_amount, 0) - COALESCE(d.discount, 0), 0),
       d.id
FROM deal d
WHERE d.deleted_at IS NULL AND d.partner_id IS NOT NULL AND d.stage NOT IN ('OPEN', 'CLOSED_LOST')
  AND NOT EXISTS (SELECT 1 FROM mission m WHERE m.organization_id = d.organization_id AND m.deal_id = d.id AND m.deleted_at IS NULL);

-- 3. Project links on invoices (customer and vendor, advances, credit notes), tasks and tickets.
ALTER TABLE invoice ADD COLUMN mission_id UUID;
ALTER TABLE invoice ADD CONSTRAINT fk_invoice_mission
    FOREIGN KEY (organization_id, mission_id) REFERENCES mission (organization_id, id) ON DELETE SET NULL (mission_id);
CREATE INDEX idx_invoice_mission ON invoice (organization_id, mission_id) WHERE mission_id IS NOT NULL;

ALTER TABLE task ADD COLUMN mission_id UUID;
ALTER TABLE task ADD CONSTRAINT fk_task_mission
    FOREIGN KEY (organization_id, mission_id) REFERENCES mission (organization_id, id) ON DELETE SET NULL (mission_id);
CREATE INDEX idx_task_mission ON task (organization_id, mission_id) WHERE mission_id IS NOT NULL;

ALTER TABLE ticket ADD COLUMN mission_id UUID;
ALTER TABLE ticket ADD CONSTRAINT fk_ticket_mission
    FOREIGN KEY (organization_id, mission_id) REFERENCES mission (organization_id, id) ON DELETE SET NULL (mission_id);
CREATE INDEX idx_ticket_mission ON ticket (organization_id, mission_id) WHERE mission_id IS NOT NULL;

-- Existing records follow their deal's project.
UPDATE invoice i SET mission_id = m.id
FROM mission m
WHERE i.mission_id IS NULL AND i.deal_id IS NOT NULL
  AND m.organization_id = i.organization_id AND m.deal_id = i.deal_id AND m.deleted_at IS NULL;

UPDATE task t SET mission_id = m.id
FROM mission m
WHERE t.mission_id IS NULL AND t.related_entity_type = 'DEAL'
  AND m.organization_id = t.organization_id AND m.deal_id = t.related_entity_id AND m.deleted_at IS NULL;

UPDATE ticket t SET mission_id = m.id
FROM mission m
WHERE t.mission_id IS NULL AND t.related_entity_type = 'DEAL'
  AND m.organization_id = t.organization_id AND m.deal_id = t.related_entity_id AND m.deleted_at IS NULL;

-- 4. Every project is a cost center: PRJ- and the start of its id, unless it already has one.
INSERT INTO ledger_cost_center (organization_id, code, name, is_active, mission_id)
SELECT m.organization_id, 'PRJ-' || UPPER(SUBSTRING(REPLACE(m.id::text, '-', '') FROM 1 FOR 8)), LEFT(m.name, 160), TRUE, m.id
FROM mission m
WHERE m.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM ledger_cost_center c WHERE c.organization_id = m.organization_id AND c.mission_id = m.id
                  AND c.deleted_at IS NULL)
ON CONFLICT (organization_id, code) WHERE deleted_at IS NULL DO NOTHING;
