CREATE TABLE statistics_samples (
    measured_at TIMESTAMP WITH TIME ZONE PRIMARY KEY,
    database_bytes BIGINT,
    disk_total_bytes BIGINT,
    disk_used_bytes BIGINT,
    disk_available_bytes BIGINT,
    report TEXT NOT NULL
);

CREATE TABLE statistics_cleanup_runs (
    job_key VARCHAR(64) PRIMARY KEY,
    last_success_at TIMESTAMP WITH TIME ZONE NOT NULL
);
