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

COMMENT ON TABLE flows IS '流程定义及历史版本记录';
COMMENT ON COLUMN flows.key IS '流程版本记录唯一标识';
COMMENT ON COLUMN flows.tenant_id IS '所属企业标识';
COMMENT ON COLUMN flows.id IS '流程业务标识';
COMMENT ON COLUMN flows.revision IS '流程版本号';
COMMENT ON COLUMN flows.value IS '流程结构与配置内容';
COMMENT ON COLUMN flows.source_code IS '流程原始定义文本';
COMMENT ON COLUMN flows.draft IS '是否为草稿版本';
COMMENT ON COLUMN flows.disabled IS '是否已禁用';
COMMENT ON COLUMN flows.deleted IS '是否已删除';
COMMENT ON COLUMN flows.updated_at IS '最后更新时间';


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

COMMENT ON TABLE executions IS '流程执行实例及运行结果记录';
COMMENT ON COLUMN executions.key IS '执行实例记录唯一标识';
COMMENT ON COLUMN executions.tenant_id IS '所属企业标识';
COMMENT ON COLUMN executions.id IS '执行实例业务编号';
COMMENT ON COLUMN executions.flow_id IS '所属流程标识';
COMMENT ON COLUMN executions.flow_revision IS '所依据的流程版本号';
COMMENT ON COLUMN executions.kind IS '执行实例类型（普通执行、子流程执行、循环执行）';
COMMENT ON COLUMN executions.state_current IS '当前执行状态';
COMMENT ON COLUMN executions.parent_execution_id IS '直接上级或重放来源的执行实例编号';
COMMENT ON COLUMN executions.original_execution_id IS '最初发起的源执行实例编号';
COMMENT ON COLUMN executions.parent_task_run_id IS '触发本次子执行的上级步骤执行编号';
COMMENT ON COLUMN executions.queued_seq IS '排队等待顺序号';
COMMENT ON COLUMN executions.awaiting_caller IS '是否有外部调用方正在同步等待执行结果';
COMMENT ON COLUMN executions.pending_actions IS '待派发的后续流转动作清单';
COMMENT ON COLUMN executions.recent_event_ids IS '近期已处理的流转事件记录';
COMMENT ON COLUMN executions.value IS '执行过程详情（含步骤进度、输入参数与流程变量）';
COMMENT ON COLUMN executions.outputs IS '流程结束后的最终输出内容';
COMMENT ON COLUMN executions.start_date IS '执行开始时间';
COMMENT ON COLUMN executions.end_date IS '执行结束时间';
COMMENT ON COLUMN executions.updated_at IS '最后更新时间';
COMMENT ON COLUMN executions.deleted IS '是否已删除';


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

COMMENT ON TABLE task_outputs IS '流程步骤单次执行的产出与结果记录';
COMMENT ON COLUMN task_outputs.key IS '步骤产出记录唯一标识';
COMMENT ON COLUMN task_outputs.tenant_id IS '所属企业标识';
COMMENT ON COLUMN task_outputs.execution_id IS '所属执行实例编号';
COMMENT ON COLUMN task_outputs.task_id IS '步骤定义标识';
COMMENT ON COLUMN task_outputs.task_run_id IS '步骤执行记录编号';
COMMENT ON COLUMN task_outputs.attempt IS '步骤执行的尝试序号';
COMMENT ON COLUMN task_outputs.outcome_state IS '本次步骤执行的最终结果状态';
COMMENT ON COLUMN task_outputs.value IS '本次步骤执行产生的输出内容';
COMMENT ON COLUMN task_outputs.error_message IS '步骤执行失败或异常时的原因说明';
COMMENT ON COLUMN task_outputs.created_at IS '产出记录生成时间';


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

COMMENT ON TABLE triggers IS '流程触发规则配置及多条件汇聚状态记录';
COMMENT ON COLUMN triggers.key IS '触发器记录唯一标识';
COMMENT ON COLUMN triggers.tenant_id IS '所属企业标识';
COMMENT ON COLUMN triggers.flow_id IS '所属流程标识';
COMMENT ON COLUMN triggers.trigger_id IS '触发器业务标识';
COMMENT ON COLUMN triggers.record_type IS '记录分类（触发规则配置或条件汇聚窗口）';
COMMENT ON COLUMN triggers.window_key IS '条件汇聚窗口标识（规则配置类记录使用默认占位值）';
COMMENT ON COLUMN triggers.temporal_schedule_id IS '关联的外部定时调度计划编号';
COMMENT ON COLUMN triggers.disabled IS '触发规则是否已禁用';
COMMENT ON COLUMN triggers.last_triggered_at IS '最近一次触发时间';
COMMENT ON COLUMN triggers.window_expire_at IS '条件汇聚窗口过期截止时间';
COMMENT ON COLUMN triggers.value IS '触发规则配置详情或已达成的上游条件明细';
COMMENT ON COLUMN triggers.updated_at IS '最后更新时间';
