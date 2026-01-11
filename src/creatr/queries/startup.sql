CREATE EXTENSION IF NOT EXISTS vector;

DROP TABLE IF EXISTS match_segment;
DROP TABLE IF EXISTS source_embedding; 
DROP TABLE IF EXISTS source_media;
DROP TABLE IF EXISTS match_video;
DROP TABLE IF EXISTS folders;
DROP TABLE IF EXISTS users;


CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS folders (
    id SERIAL PRIMARY KEY,
    user_id TEXT REFERENCES users(id),
    name TEXT,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(user_id, name)
);

CREATE TABLE IF NOT EXISTS source_media (
    id SERIAL PRIMARY KEY,
    user_id TEXT REFERENCES users(id),
    folder_id INT REFERENCES folders(id),
    type TEXT,                   -- 'image' or 'video_segment'
    file_path TEXT,
    
    factual_content TEXT,
    activity_state TEXT,
    setting_context TEXT,
    aesthetic TEXT,
    coloring TEXT,
    cinematography TEXT,
    intended_showcase TEXT,

    content_embedding VECTOR(1536),
    style_embedding VECTOR(1536),

    salience INT,
    motion JSONB,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);



CREATE TABLE IF NOT EXISTS match_video (
    id SERIAL PRIMARY KEY,
    user_id TEXT REFERENCES users(id),
    file_path TEXT,
    factual_summary TEXT,
    creative_summary TEXT,
    embedding VECTOR(1536),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS match_segment (
    id SERIAL PRIMARY KEY,
    match_video_id INT REFERENCES match_video(id) ON DELETE CASCADE,
    user_id TEXT REFERENCES users(id),
    start_time FLOAT,
    end_time FLOAT,
    salience INT,
    motion JSONB,
    
    factual_content TEXT,
    activity_state TEXT,
    setting_context TEXT,
    aesthetic TEXT,
    coloring TEXT,
    cinematography TEXT,
    intended_showcase TEXT,

    content_embedding VECTOR(1536),
    style_embedding VECTOR(1536)
);

CREATE TABLE IF NOT EXISTS timeline (
    id SERIAL PRIMARY KEY,
    match_video_id INT REFERENCES match_video(id) ON DELETE CASCADE,
    idx INT,
    beat TEXT,
    secondary_beat TEXT,
    salience INT,
    energy FLOAT,
    rel_duration FLOAT
);
