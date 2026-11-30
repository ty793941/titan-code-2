BEGIN;
SELECT pg_advisory_xact_lock(90211407);

ALTER TABLE retry_job ADD COLUMN IF NOT EXISTS previous_execution_id varchar(64) REFERENCES agent_execution(execution_id);

CREATE TABLE IF NOT EXISTS task_execution_lease (
    lease_id varchar(64) PRIMARY KEY,
    task_id varchar(64) NOT NULL REFERENCES task(task_id),
    node_id varchar(64) NOT NULL REFERENCES execution_node(node_id),
    execution_id varchar(64) NOT NULL UNIQUE REFERENCES agent_execution(execution_id),
    spec_revision_id varchar(64) REFERENCES feature_spec_revision(revision_id),
    worktree_id varchar(64) NOT NULL REFERENCES worktree(worktree_id),
    version integer NOT NULL DEFAULT 1 CHECK (version > 0),
    status varchar(16) NOT NULL CHECK (status IN ('active','completed','expired')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    ended_at timestamptz
);

CREATE UNIQUE INDEX IF NOT EXISTS task_execution_active_lease ON task_execution_lease(task_id)
    WHERE status = 'active';
CREATE UNIQUE INDEX IF NOT EXISTS worktree_node_active_path ON worktree(node_id, path)
    WHERE status = 'active';
CREATE UNIQUE INDEX IF NOT EXISTS worktree_node_active_branch ON worktree(node_id, branch_name)
    WHERE status = 'active' AND branch_name <> 'HEAD';

CREATE TABLE IF NOT EXISTS node_event_gap (
    node_id varchar(64) NOT NULL REFERENCES execution_node(node_id),
    first_sequence bigint NOT NULL CHECK (first_sequence > 0),
    last_sequence bigint NOT NULL CHECK (last_sequence >= first_sequence),
    status varchar(16) NOT NULL DEFAULT 'manual' CHECK (status IN ('manual','resolved')),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (node_id, first_sequence, last_sequence)
);

COMMIT;
