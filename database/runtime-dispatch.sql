BEGIN;
SELECT pg_advisory_xact_lock(90211407);

CREATE TABLE IF NOT EXISTS node_task_dispatch (
    dispatch_id varchar(64) PRIMARY KEY,
    execution_id varchar(64) NOT NULL UNIQUE REFERENCES agent_execution(execution_id),
    task_id varchar(64) NOT NULL REFERENCES task(task_id),
    node_id varchar(64) NOT NULL REFERENCES execution_node(node_id),
    repository_id varchar(64) NOT NULL REFERENCES repository(repository_id),
    dispatched_by varchar(64) NOT NULL REFERENCES member(member_id),
    task_version integer NOT NULL CHECK (task_version > 0),
    spec_revision_id varchar(64) REFERENCES feature_spec_revision(revision_id),
    base_commit varchar(64) NOT NULL CHECK (base_commit ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    version integer NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    acknowledged_at timestamptz
);

CREATE INDEX IF NOT EXISTS node_task_dispatch_node_queue ON node_task_dispatch(node_id, created_at);

COMMIT;
