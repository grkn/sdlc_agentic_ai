-- Apply once to the PostgreSQL database used for strategy search.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS strategy_embedding (
    project_id UUID NOT NULL,
    model_id TEXT NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    embedding vector(384) NOT NULL,
    PRIMARY KEY (project_id, model_id, content_hash)
);
