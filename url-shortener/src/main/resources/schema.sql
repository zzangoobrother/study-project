CREATE TABLE IF NOT EXISTS short_url (
    id           BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    short_key    VARCHAR(16)   CHARACTER SET ascii COLLATE ascii_bin NULL,
    original_url VARCHAR(2048) NOT NULL,
    created_at   DATETIME(6)   NOT NULL,
    CONSTRAINT uk_short_url_short_key UNIQUE (short_key)
);

CREATE TABLE IF NOT EXISTS key_range (
    name       VARCHAR(32) NOT NULL PRIMARY KEY,
    next_start BIGINT      NOT NULL
);
INSERT IGNORE INTO key_range (name, next_start) VALUES ('short_url', 0);

CREATE TABLE IF NOT EXISTS url_index (
    url_hash   BINARY(32)  NOT NULL PRIMARY KEY,
    short_key  VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL
);
