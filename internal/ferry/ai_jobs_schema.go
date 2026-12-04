package ferry

// A receipt survives loss of either acknowledgement. Only pending work has a
// payload; a claim atomically hands it off and discards the server-side copy.
// Client IDs are activation tombstones, not credentials: one client per
// generation at a time; retired IDs cannot be reused after clear/restore.
const aiJobsSchema = `
CREATE TABLE IF NOT EXISTS ai_clients (
 client TEXT PRIMARY KEY, generation TEXT NOT NULL, heartbeat INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ai_live_client ON ai_clients(generation) WHERE heartbeat>0;
CREATE TABLE IF NOT EXISTS ai_jobs (
 id TEXT PRIMARY KEY, timeline TEXT NOT NULL REFERENCES timelines(id) ON DELETE CASCADE,
 generation TEXT NOT NULL, owner TEXT NOT NULL, admission BLOB NOT NULL,
 kind TEXT NOT NULL CHECK(kind IN ('prompt','command','action')),
 state TEXT NOT NULL CHECK(state IN ('queued','claimed','completed','failed','cancelled','unknown')),
 source TEXT NOT NULL UNIQUE, origin TEXT NOT NULL DEFAULT '', origin_version INTEGER NOT NULL DEFAULT 0,
 payload TEXT, lease TEXT, client TEXT, publication BLOB, reply TEXT
);
CREATE INDEX IF NOT EXISTS ai_jobs_queue ON ai_jobs(generation,state,kind);
CREATE INDEX IF NOT EXISTS ai_jobs_origin ON ai_jobs(origin) WHERE origin<>'';
CREATE INDEX IF NOT EXISTS ai_jobs_owner ON ai_jobs(owner);
CREATE TABLE IF NOT EXISTS ai_replies (
 message TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE, job TEXT NOT NULL UNIQUE,
 version INTEGER NOT NULL DEFAULT 0, markup TEXT NOT NULL DEFAULT '', expires INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS ai_replies_expires ON ai_replies(expires) WHERE expires>0;
CREATE TABLE IF NOT EXISTS ai_choices (
 id TEXT PRIMARY KEY, message TEXT NOT NULL REFERENCES ai_replies(message) ON DELETE CASCADE,
 label TEXT NOT NULL, prompt TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS ai_choices_message ON ai_choices(message);

CREATE TRIGGER IF NOT EXISTS ai_generation_fence AFTER UPDATE OF generation ON ai_binding
WHEN NEW.generation<>OLD.generation BEGIN
 UPDATE ai_clients SET heartbeat=0 WHERE generation=OLD.generation AND heartbeat>0;
 UPDATE ai_jobs SET state=CASE state WHEN 'claimed' THEN 'unknown' ELSE 'cancelled' END,payload=NULL
 WHERE generation=OLD.generation AND state IN ('queued','claimed');
 INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id)
 SELECT m.id,'Agent',m.timeline_id FROM ai_replies a JOIN messages m ON m.id=a.message
 WHERE a.expires>0 AND m.history_starred IS NOT NULL;
 DELETE FROM ai_choices;
 UPDATE ai_replies SET markup='',expires=0 WHERE expires>0;
 -- Bulk clear records recall intents before changing generation, even if
 -- physical cleanup will need retry. Drop dedup hashes along with that
 -- history, not on an ordinary disable with live messages to preserve.
 DELETE FROM ai_jobs WHERE timeline=OLD.timeline_id AND NOT EXISTS (
   SELECT 1 FROM messages m WHERE m.timeline_id=OLD.timeline_id AND m.history_starred IS NOT NULL);
END;
CREATE TRIGGER IF NOT EXISTS ai_owner_removed AFTER DELETE ON devices BEGIN
 UPDATE ai_jobs SET state=CASE state WHEN 'claimed' THEN 'unknown' ELSE 'cancelled' END,payload=NULL
 WHERE owner=OLD.id AND state IN ('queued','claimed');
 INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id)
 SELECT m.id,'Agent',m.timeline_id FROM ai_jobs j JOIN ai_replies a ON j.id=a.job JOIN messages m ON m.id=a.message
 WHERE j.owner=OLD.id AND a.expires>0 AND m.history_starred IS NOT NULL;
END;
`

// Created after the additive media columns exist, on both upgrades and fresh installs.
const aiSourceSchema = `
CREATE VIEW IF NOT EXISTS ai_valid_sources AS
 SELECT j.id FROM ai_jobs j JOIN devices d ON d.id=j.owner
 JOIN messages m ON m.id=j.source AND m.timeline_id=j.timeline AND m.sender_device_id=d.id
 LEFT JOIN messages o ON o.id=j.origin AND o.timeline_id=j.timeline
 WHERE m.history_starred IS NOT NULL AND NOT EXISTS(SELECT 1 FROM message_edits e WHERE e.message_id=m.id)
 AND (j.origin='' OR (o.history_starred IS NOT NULL AND j.origin_version=COALESCE((SELECT sequence FROM message_edits WHERE message_id=o.id),0)))
 AND j.file_count=(SELECT count(*) FROM ai_job_files a JOIN messages f ON f.id=a.file_id
   WHERE a.job=j.id AND a.position<j.file_count AND a.stale=0 AND a.source_sequence=f.sequence AND f.sender_device_id=j.owner AND f.timeline_id=j.timeline AND ` + aiOriginalFile + `);

CREATE TRIGGER IF NOT EXISTS ai_message_edited AFTER INSERT ON message_edits BEGIN
` + aiInvalidateMessage + `END;
CREATE TRIGGER IF NOT EXISTS ai_recall_intent AFTER INSERT ON retractions BEGIN
` + aiInvalidateMessage + `END;
`

const aiInvalidateMessage = `
 UPDATE ai_jobs SET state=CASE state WHEN 'claimed' THEN 'unknown' ELSE 'cancelled' END,payload=NULL
 WHERE (source=NEW.message_id OR (origin<>'' AND origin=NEW.message_id) OR id IN
   (SELECT job FROM ai_job_files WHERE file_id=NEW.message_id)) AND state IN ('queued','claimed');
 UPDATE ai_job_files SET stale=1 WHERE file_id=NEW.message_id AND stale=0;
 DELETE FROM ai_choices WHERE message=NEW.message_id;
 UPDATE ai_replies SET markup='',expires=0 WHERE message=NEW.message_id;
`
