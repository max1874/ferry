package ferry

import (
	"database/sql"
	"strings"
	"testing"
)

func TestAIControlArgumentGrammar(t *testing.T) {
	for _, text := range []string{"/sessions active", "/sessions archived", "/sessions page 2", "/sessions 1", "/sessions 0123-abcd", "/name", "/name Sala  café", "/thinking minimal", "/thinking xhigh", "/thinking max", "/model LoCal:2/1", "/queue clear"} {
		c, err := parseAIControl(text, false)
		if err != nil || c.text != text {
			t.Errorf("lost valid argument %q", text)
		}
	}
	for _, text := range []string{"/pick " + strings.Repeat("a", 32), "/session", "/shell ls", "/status\n/stop", "/sessions page 0", "/sessions page 1000", "/sessions 01", "/sessions x", "/sessions ", "/model http://local/a?b", "/model " + strings.Repeat("x", 129), "/thinking very", "/queue  clear", "/name a\tb", "/name a\u2028b", "/name a\u00a0b", "/name  a", "/name a ", "/name " + strings.Repeat("é", 41), "/settings wipe", "/new yes", "/continue now", "/NEXT"} {
		if _, err := parseAIControl(text, false); err == nil {
			t.Errorf("accepted invalid command %q", text)
		}
	}
	for _, text := range []string{"/pick", "/pick ABCD", "/pick " + strings.Repeat("A", 32)} {
		if _, err := parseAIControl(text, true); err == nil {
			t.Errorf("accepted malformed ticket %q", text)
		}
	}
}

func TestAIControlsAdditiveMigration(t *testing.T) {
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	tx, err := db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	// aiJobsSchema is the shipped, pre-controls schema. Only dependencies of
	// its trigger definitions are needed here (no generation/recall actions).
	_, err = tx.Exec(`CREATE TABLE ai_binding(generation TEXT); CREATE TABLE devices(id TEXT); CREATE TABLE messages(id TEXT); CREATE TABLE message_edits(message_id TEXT); CREATE TABLE retractions(message_id TEXT);` + aiJobsSchema + `
	 INSERT INTO ai_clients VALUES('old','generation',0);
	 INSERT INTO ai_choices VALUES('id','message','label','/stop');
	 INSERT INTO ai_jobs(id,timeline,generation,owner,admission,kind,state,source) VALUES('cmd','t','generation','owner',x'00','command','completed','x'),('p','t','generation','owner',x'01','action','completed','y');`)
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := migrateAIControls(t.Context(), tx); err != nil {
			t.Fatal(err)
		}
	}
	var ok bool
	err = tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM ai_clients WHERE client='old' AND controls_version=1 AND heartbeat=0)
	 AND EXISTS(SELECT 1 FROM ai_choices WHERE kind='action' AND prompt='/stop')
	 AND EXISTS(SELECT 1 FROM ai_jobs WHERE id='cmd' AND kind='command' AND lane='control' AND state='completed' AND admission=x'00')
	 AND EXISTS(SELECT 1 FROM ai_jobs WHERE id='p' AND kind='action' AND lane='turn' AND state='completed' AND admission=x'01')`).Scan(&ok)
	if err != nil || !ok {
		t.Fatalf("migration changed legacy authority, receipts or activation: %v", err)
	}
}
