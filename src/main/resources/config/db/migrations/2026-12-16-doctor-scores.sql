-- 已有数据库启用医生评分前执行。仅创建统一评分表及有效记录唯一索引。
BEGIN;

CREATE TABLE IF NOT EXISTS doctor_scores (
    id BIGSERIAL PRIMARY KEY,
    type VARCHAR(32) NOT NULL,
    pid BIGINT NOT NULL REFERENCES patient_records(id),
    dept_id VARCHAR(255) NOT NULL,
    score_time TIMESTAMP NOT NULL,
    scored_by VARCHAR(255) NOT NULL,
    scored_by_account_name VARCHAR(255),
    eval_start_at TIMESTAMP,
    eval_end_at TIMESTAMP,
    total_score INT NOT NULL,          -- 评分不完整时为已知分
    complete BOOLEAN,
    assessment_pb TEXT NOT NULL,       -- DoctorScoreAssessmentPB 含量表明细及确认状态
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    deleted_by VARCHAR(255),
    deleted_by_account_name VARCHAR(255),
    deleted_at TIMESTAMP,
    created_by VARCHAR(255),
    created_at TIMESTAMP,
    modified_by VARCHAR(255),
    modified_at TIMESTAMP NOT NULL
);

COMMENT ON TABLE doctor_scores IS '医生评分';
CREATE UNIQUE INDEX IF NOT EXISTS idx_doctor_scores_pid_type_time
    ON doctor_scores (pid, type, score_time)
    WHERE is_deleted = FALSE;

COMMIT;
