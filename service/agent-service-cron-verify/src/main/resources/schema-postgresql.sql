-- PostgreSQL schema matching Python enterprise tables (reference/init only).
-- In an enterprise pod the tables already exist; do not run this automatically.
CREATE TABLE IF NOT EXISTS cron_job (
    id BIGSERIAL PRIMARY KEY,
    job_id VARCHAR(64) NOT NULL,
    group_id VARCHAR(256),
    bot_id VARCHAR(256),
    user_id VARCHAR(256),
    name VARCHAR(256) NOT NULL,
    description VARCHAR(4096),
    cron_expr VARCHAR(128) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    wake_offset_seconds INT NOT NULL DEFAULT 0,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    expired BOOLEAN NOT NULL DEFAULT FALSE,
    delete_after_run BOOLEAN NOT NULL DEFAULT FALSE,
    mode VARCHAR(32) NOT NULL DEFAULT 'agent',
    targets VARCHAR(256) NOT NULL,
    session_id VARCHAR(512),
    chat_type VARCHAR(32),
    next_run_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    data JSON,
    reserve1 VARCHAR(256),
    reserve2 BIGINT,
    reserve3 BIGINT,
    reserve4 TEXT,
    reserve5 JSON
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_cron_job_job_id ON cron_job(job_id);
CREATE INDEX IF NOT EXISTS ix_cron_job_group_bot ON cron_job(group_id, bot_id);
CREATE INDEX IF NOT EXISTS ix_cron_job_user ON cron_job(user_id);
CREATE INDEX IF NOT EXISTS ix_cron_job_due ON cron_job(enabled, expired, next_run_at);

CREATE TABLE IF NOT EXISTS cron_policy (
    id BIGSERIAL PRIMARY KEY,
    max_jobs_per_user INT NOT NULL DEFAULT 5,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    reserve1 VARCHAR(256),
    reserve2 BIGINT,
    reserve3 BIGINT,
    reserve4 TEXT,
    reserve5 JSON
);
