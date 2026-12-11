ALTER TABLE course_embedding
    ADD COLUMN vector_digest VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (SHA2(vector_json, 256)) STORED,
    ADD INDEX idx_course_embedding_vector_version (model, dimensions, course_id, vector_digest);
