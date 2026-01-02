
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS source_media (
    id SERIAL PRIMARY KEY,
    type TEXT,                   -- 'image' or 'video_segment'
    file_path TEXT,
    factual_summary TEXT,
    creative_summary TEXT,
    salience INT,
    motion JSONB,
    embedding VECTOR(1536),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS match_video (
    id SERIAL PRIMARY KEY,
    file_path TEXT,
    factual_summary TEXT,
    creative_summary TEXT,
    embedding VECTOR(1536),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS match_segment (
    id SERIAL PRIMARY KEY,
    match_video_id INT REFERENCES match_video(id) ON DELETE CASCADE,
    start_time FLOAT,
    end_time FLOAT,
    salience INT,
    motion JSONB,
    description TEXT,
    embedding VECTOR(1536)
);
