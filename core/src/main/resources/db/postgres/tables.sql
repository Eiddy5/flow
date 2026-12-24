-- Flow PostgreSQL runtime tables. Self-contained DDL without custom types or functions.
-- Default to schema `flow` when executed directly on `public`; preserve an explicit non-public search_path.
DO $$
BEGIN
    IF current_schema() IS NULL OR current_schema() = 'public' THEN
        IF NOT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'flow') THEN
            CREATE SCHEMA flow;
        END IF;
        PERFORM set_config('search_path', 'flow', false);
    END IF;
END;
$$;

/* ----------------------- flows ----------------------- */
CREATE TABLE IF NOT EXISTS flows (
    key VARCHAR(250) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(250) NOT NULL,
    id VARCHAR(150) NOT NULL,
    revision INT NOT NULL,
    value JSONB NOT NULL,
    source_code TEXT NOT NULL,
    draft BOOL NOT NULL DEFAULT FALSE,
    disabled BOOL NOT NULL DEFAULT FALSE,
    deleted BOOL NOT NULL DEFAULT FALSE,
    updated_at BIGINT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_flows_tenant_id_revision
    ON flows (tenant_id, id, revision);
CREATE INDEX IF NOT EXISTS idx_flows_latest_published
    ON flows (tenant_id, id, revision DESC)
    WHERE deleted = FALSE AND draft = FALSE;


/* ----------------------- executions ----------------------- */
CREATE TABLE IF NOT EXISTS executions (
    key VARCHAR(250) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(250) NOT NULL,
    id VARCHAR(150) NOT NULL,
    flow_id VARCHAR(150) NOT NULL,
    flow_revision INT NOT NULL,
    kind VARCHAR(32) NOT NULL DEFAULT 'NORMAL',
    state_current VARCHAR(32) NOT NULL,
    parent_execution_id VARCHAR(150),
    original_execution_id VARCHAR(150),
    parent_task_run_id VARCHAR(150),
    queued_seq BIGINT,
    awaiting_caller BOOL NOT NULL DEFAULT FALSE,
    pending_actions JSONB NOT NULL DEFAULT jsonb_build_object(),
    recent_event_ids JSONB NOT NULL DEFAULT jsonb_build_array(),
    value JSONB NOT NULL,
    outputs JSONB,
    start_date BIGINT NOT NULL,
    end_date BIGINT,
    updated_at BIGINT NOT NULL,
    deleted BOOL NOT NULL DEFAULT FALSE
) WITH (fillfactor = 75);

CREATE UNIQUE INDEX IF NOT EXISTS uq_executions_tenant_id
    ON executions (tenant_id, id);
CREATE INDEX IF NOT EXISTS idx_executions_active_for_flow
    ON executions (tenant_id, flow_id)
    WHERE deleted = FALSE
      AND state_current IN ('CREATED', 'RUNNING', 'PAUSED', 'RESTARTED', 'RETRYING', 'KILLING');
CREATE INDEX IF NOT EXISTS idx_executions_queued_for_flow
    ON executions (tenant_id, flow_id, queued_seq ASC)
    WHERE deleted = FALSE AND state_current = 'QUEUED';
CREATE INDEX IF NOT EXISTS idx_executions_parent
    ON executions (tenant_id, parent_execution_id)
    WHERE parent_execution_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_executions_pending_actions
    ON executions (updated_at)
    WHERE pending_actions <> '{}'::jsonb;
CREATE INDEX IF NOT EXISTS idx_executions_tenant_flow_start
    ON executions (tenant_id, flow_id, start_date DESC)
    WHERE deleted = FALSE;
CREATE INDEX IF NOT EXISTS idx_executions_end_date
    ON executions (end_date)
    WHERE end_date IS NOT NULL;


/* ----------------------- task_outputs ----------------------- */
CREATE TABLE IF NOT EXISTS task_outputs (
    key VARCHAR(350) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(250) NOT NULL,
    execution_id VARCHAR(150) NOT NULL,
    task_id VARCHAR(256) NOT NULL,
    task_run_id VARCHAR(150) NOT NULL,
    attempt INT NOT NULL,
    outcome_state VARCHAR(32) NOT NULL,
    value JSONB,
    error_message TEXT,
    created_at BIGINT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_task_outputs_receipt
    ON task_outputs (tenant_id, task_run_id, attempt);
CREATE INDEX IF NOT EXISTS idx_task_outputs_exec_task_attempt
    ON task_outputs (tenant_id, execution_id, task_id, attempt DESC);
CREATE INDEX IF NOT EXISTS idx_task_outputs_exec
    ON task_outputs (tenant_id, execution_id);


/* ----------------------- triggers ----------------------- */
CREATE TABLE IF NOT EXISTS triggers (
    key VARCHAR(500) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(250) NOT NULL,
    flow_id VARCHAR(150) NOT NULL,
    trigger_id VARCHAR(256) NOT NULL,
    record_type VARCHAR(32) NOT NULL,
    window_key VARCHAR(256) NOT NULL DEFAULT '_',
    temporal_schedule_id VARCHAR(300),
    disabled BOOL NOT NULL DEFAULT FALSE,
    last_triggered_at BIGINT,
    window_expire_at BIGINT,
    value JSONB NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_triggers_identity
    ON triggers (tenant_id, flow_id, trigger_id, record_type, window_key);
CREATE INDEX IF NOT EXISTS idx_triggers_config_active
    ON triggers (tenant_id, record_type, disabled)
    WHERE record_type = 'CONFIG';
CREATE INDEX IF NOT EXISTS idx_triggers_window_expire
    ON triggers (window_expire_at)
    WHERE record_type = 'WINDOW';
