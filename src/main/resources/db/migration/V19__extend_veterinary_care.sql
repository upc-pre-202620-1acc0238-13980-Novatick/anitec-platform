-- Expand the clinical model without rewriting records created by earlier clients.
ALTER TABLE care_treatments ADD COLUMN name VARCHAR(150)
    CHECK (name IS NULL OR btrim(name) <> '');
ALTER TABLE care_vaccinations ADD COLUMN observations TEXT
    CHECK (observations IS NULL OR btrim(observations) <> '');
ALTER TABLE care_records ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);

CREATE TABLE care_items (
    id UUID PRIMARY KEY,
    care_record_id UUID NOT NULL REFERENCES care_records(id),
    content TEXT NOT NULL CHECK (btrim(content) <> ''),
    author_id UUID NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX idx_care_items_record_order ON care_items(care_record_id, created_at DESC, id DESC);

CREATE TABLE care_record_edit_history (
    care_record_id UUID NOT NULL REFERENCES care_records(id),
    version BIGINT NOT NULL CHECK (version >= 0),
    title VARCHAR(150) NOT NULL,
    description TEXT,
    attention_date DATE NOT NULL,
    edited_by UUID NOT NULL,
    edited_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (care_record_id, version)
);

CREATE INDEX idx_care_records_owner ON care_records(owner_id, id);
