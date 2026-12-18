-- HR plan step 4a: access management.
-- A user's rights come from a job role (for example "Financial Analyst"), which carries a default set of access roles
-- (Accounts payable, Bank, HR...). An admin can add or remove access roles for one user. A user with no row in
-- access_user keeps the rights of their Bento role (app_user.role), so nothing changes until an admin assigns one.
-- Additive only: app_user and its role rule are not touched.

CREATE TABLE access_job_role (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    -- Built-in job roles keep Bento's code (FINANCIAL_ANALYST...); a job role an admin creates has a code of its own.
    code VARCHAR(60) NOT NULL,
    -- NULL on a built-in job role: the screen shows its translated name.
    name VARCHAR(120),
    description VARCHAR(500),
    -- Access role codes, comma separated (see AccessCatalog).
    access_roles TEXT NOT NULL DEFAULT '',
    built_in BOOLEAN NOT NULL DEFAULT FALSE,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by UUID,
    UNIQUE (organization_id, code)
);

CREATE TABLE access_user (
    user_id UUID PRIMARY KEY REFERENCES app_user(id),
    organization_id UUID NOT NULL REFERENCES organization(id),
    job_role_id UUID NOT NULL REFERENCES access_job_role(id),
    -- Access roles added to, or removed from, the job role's defaults for this user only. Comma separated.
    added_roles TEXT NOT NULL DEFAULT '',
    removed_roles TEXT NOT NULL DEFAULT '',
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by UUID
);
CREATE INDEX idx_access_user_org ON access_user (organization_id);
CREATE INDEX idx_access_user_job_role ON access_user (job_role_id);

-- Every change to a user's access or to a job role: who, when, and what changed.
CREATE TABLE access_audit (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organization(id),
    actor_id UUID,
    -- USER_ACCESS, JOB_ROLE_CREATED, JOB_ROLE_CHANGED, JOB_ROLE_ARCHIVED, JOB_ROLE_RESET
    action VARCHAR(30) NOT NULL,
    user_id UUID,
    job_role_id UUID,
    before_value TEXT,
    after_value TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_access_audit_org ON access_audit (organization_id, created_at DESC);
