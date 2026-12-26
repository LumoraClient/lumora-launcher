-- schema version 6: limits the founder changes without a new server, punishments with an end, deletion of accounts

-- only what differs from the default in the code
CREATE TABLE settings_global (
    key         VARCHAR(64) PRIMARY KEY,
    value       BIGINT      NOT NULL,
    changed_by  CHAR(32),
    changed     BIGINT      NOT NULL
);

-- no reference to users: a ban outlives the deletion of the account, until it ends
CREATE TABLE account_sanctions (
    id          BIGSERIAL   PRIMARY KEY,
    uuid        CHAR(32)     NOT NULL,
    kind        VARCHAR(16)  NOT NULL CHECK (kind IN ('warning', 'mute', 'ban')),
    reason      VARCHAR(500) NOT NULL,
    issued_by   CHAR(32),
    issued      BIGINT       NOT NULL,
    -- NULL: for good
    expires     BIGINT,
    lifted      BIGINT,
    lifted_by   CHAR(32)
);
CREATE INDEX account_sanctions_uuid ON account_sanctions (uuid, issued DESC);

CREATE TABLE deletion_jobs (
    uuid        CHAR(32)    PRIMARY KEY REFERENCES users (uuid) ON DELETE CASCADE,
    requested   BIGINT      NOT NULL,
    due         BIGINT      NOT NULL
);
CREATE INDEX deletion_jobs_due ON deletion_jobs (due);

INSERT INTO role_permissions (role, permission) VALUES
    ('team', 'lumora.social.moderate'),
    ('founder', 'lumora.social.moderate'),
    ('founder', 'lumora.social.settings');
