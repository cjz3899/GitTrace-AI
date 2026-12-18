CREATE TABLE gittrace.git_repository (
    id uuid PRIMARY KEY,
    source_type text NOT NULL CHECK (source_type IN ('LOCAL', 'GITHUB')),
    source_key text NOT NULL,
    source_value text NOT NULL,
    display_name text NOT NULL,
    requested_ref text,
    tracked_ref text,
    current_revision bigint,
    state text NOT NULL CHECK (state IN ('IMPORTING', 'READY', 'FAILED')),
    model_access boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (source_type, source_key)
);

CREATE TABLE gittrace.task_job (
    id uuid PRIMARY KEY,
    repo_id uuid NOT NULL REFERENCES gittrace.git_repository(id),
    type text NOT NULL CHECK (type IN ('IMPORT', 'SYNC')),
    state text NOT NULL CHECK (state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 3 CHECK (max_attempts > 0),
    available_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    lease_token uuid,
    version bigint NOT NULL DEFAULT 0,
    phase text NOT NULL DEFAULT 'QUEUED',
    retryable boolean NOT NULL DEFAULT false,
    error_code text,
    result_revision bigint,
    changed boolean,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (repo_id, id),
    CHECK ((state = 'RUNNING') = (lease_until IS NOT NULL AND lease_token IS NOT NULL))
);

CREATE UNIQUE INDEX task_job_one_active_per_repo ON gittrace.task_job(repo_id)
    WHERE state IN ('QUEUED', 'RUNNING');
CREATE INDEX task_job_queued ON gittrace.task_job(available_at, id) WHERE state = 'QUEUED';
CREATE INDEX task_job_expired ON gittrace.task_job(lease_until, id) WHERE state = 'RUNNING';
CREATE INDEX task_job_repo_recent ON gittrace.task_job(repo_id, created_at DESC, id DESC);

CREATE TABLE gittrace.repository_snapshot (
    repo_id uuid NOT NULL REFERENCES gittrace.git_repository(id),
    revision bigint NOT NULL,
    generation bigint NOT NULL,
    tip_sha text NOT NULL CHECK (tip_sha ~ '^[0-9a-f]{40}$'),
    sync_job_id uuid NOT NULL,
    state text NOT NULL CHECK (state IN ('STAGING', 'PUBLISHED')),
    published_at timestamptz,
    PRIMARY KEY (repo_id, revision),
    FOREIGN KEY (repo_id, sync_job_id) REFERENCES gittrace.task_job(repo_id, id)
);
CREATE UNIQUE INDEX repository_snapshot_one_staging ON gittrace.repository_snapshot(repo_id)
    WHERE state = 'STAGING';
ALTER TABLE gittrace.git_repository ADD FOREIGN KEY (id, current_revision)
    REFERENCES gittrace.repository_snapshot(repo_id, revision);
ALTER TABLE gittrace.task_job ADD FOREIGN KEY (repo_id, result_revision)
    REFERENCES gittrace.repository_snapshot(repo_id, revision);

CREATE TABLE gittrace.git_ref (
    repo_id uuid NOT NULL,
    revision bigint NOT NULL,
    ref_name text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('BRANCH', 'TAG')),
    target_oid text NOT NULL CHECK (target_oid ~ '^[0-9a-f]{40}$'),
    peeled_commit_sha text CHECK (peeled_commit_sha ~ '^[0-9a-f]{40}$'),
    PRIMARY KEY (repo_id, revision, ref_name),
    FOREIGN KEY (repo_id, revision) REFERENCES gittrace.repository_snapshot(repo_id, revision) ON DELETE CASCADE
);
CREATE INDEX git_ref_page ON gittrace.git_ref(repo_id, revision, kind, ref_name);

CREATE TABLE gittrace.git_commit (
    repo_id uuid NOT NULL REFERENCES gittrace.git_repository(id),
    sha text NOT NULL CHECK (sha ~ '^[0-9a-f]{40}$'),
    tree_sha text NOT NULL CHECK (tree_sha ~ '^[0-9a-f]{40}$'),
    parent_shas text[] NOT NULL,
    committed_at timestamptz NOT NULL,
    authored_at timestamptz NOT NULL,
    author_name text NOT NULL,
    subject text NOT NULL,
    message text NOT NULL,
    message_truncated boolean NOT NULL,
    PRIMARY KEY (repo_id, sha)
);

CREATE TABLE gittrace.timeline_entry (
    repo_id uuid NOT NULL,
    generation bigint NOT NULL,
    sha text NOT NULL,
    committed_at timestamptz NOT NULL,
    introduced_revision bigint NOT NULL,
    PRIMARY KEY (repo_id, generation, sha),
    FOREIGN KEY (repo_id, sha) REFERENCES gittrace.git_commit(repo_id, sha),
    FOREIGN KEY (repo_id, introduced_revision)
        REFERENCES gittrace.repository_snapshot(repo_id, revision) ON DELETE CASCADE
);
CREATE INDEX timeline_entry_page ON gittrace.timeline_entry(repo_id, generation, committed_at DESC, sha DESC);
CREATE INDEX timeline_entry_scope ON gittrace.timeline_entry(repo_id, sha, introduced_revision);
CREATE INDEX timeline_entry_revision ON gittrace.timeline_entry(repo_id, introduced_revision);

CREATE TABLE gittrace.api_idempotency (
    route_scope text NOT NULL,
    request_key text NOT NULL,
    body_hash text NOT NULL,
    repo_id uuid NOT NULL REFERENCES gittrace.git_repository(id),
    job_id uuid REFERENCES gittrace.task_job(id),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (route_scope, request_key)
);
CREATE INDEX api_idempotency_expiry ON gittrace.api_idempotency(expires_at);
