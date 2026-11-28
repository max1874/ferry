package ferry

import (
	"context"
	"database/sql"
	"fmt"
	"regexp"
	"strings"
	"unicode"
)

// Ferry validates the negotiated wire grammar, not backend commands. Membership, ticket
// expiry, confirmation, model availability and session ownership stay on the
// exclusive worker. In particular, never discover sessions on Ferry's host.
var aiCommands = []aiCommand{
	{"start", "Open the native panel"}, {"help", "Show all commands"},
	{"sessions", "Choose an active or archived session"}, {"new", "Create a session with confirmation"},
	{"disconnect", "Detach without deleting the conversation"}, {"status", "Show session status"},
	{"model", "Choose a model"}, {"thinking", "Set thinking level"},
	{"settings", "Open settings"}, {"queue", "Manage queued work"},
	{"name", "Rename the session"}, {"compact", "Compact context"},
	{"continue", "Queue a continuation"}, {"next", "Advance to next turn"},
	{"abort", "Interrupt the turn"}, {"stop", "Interrupt and clear waiting work"},
}

var (
	aiModelArg   = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$`)
	aiSessionArg = regexp.MustCompile(`^[A-Za-z0-9-]{8,80}$`)
	aiNumberArg  = regexp.MustCompile(`^[1-9][0-9]{0,2}$`)
)

func aiLegacyControl(text string) bool {
	for _, c := range aiLegacyCommands {
		if text == "/"+c.Command {
			return true
		}
	}
	return false
}

type aiControl struct{ text, lane string }

func parseAIControl(text string, registered bool) (aiControl, error) {
	bad := fmt.Errorf("%w: unsupported command or arguments", ErrInvalid)
	if len(text) > 256 || aiValidateText(text) != nil || strings.TrimSpace(text) != text || strings.ContainsFunc(text, func(r rune) bool {
		return unicode.IsControl(r) || (r != ' ' && unicode.IsSpace(r))
	}) {
		return aiControl{}, bad
	}
	stem, arg, hasArg := strings.Cut(text, " ")
	if hasArg && (arg == "" || strings.HasPrefix(arg, " ")) {
		return aiControl{}, bad
	}
	c := aiControl{text, "control"}
	switch stem {
	case "/pick", "/view":
		if !registered || !validID(arg) {
			return aiControl{}, bad
		}
		// The worker may issue /view only for read-only navigation. All
		// existing /pick tickets remain opaque, exclusive session boundaries.
		if stem == "/pick" {
			c.lane = "boundary"
		}
	case "/new", "/disconnect":
		if hasArg {
			return aiControl{}, bad
		}
		c.lane = "boundary"
	case "/sessions":
		switch {
		case !hasArg, arg == "active", arg == "archived":
		case strings.HasPrefix(arg, "page ") && aiNumberArg.MatchString(arg[5:]):
		case aiSessionArg.MatchString(arg), aiNumberArg.MatchString(arg):
			c.lane = "boundary"
		default:
			return aiControl{}, bad
		}
	case "/model":
		if hasArg && !aiModelArg.MatchString(arg) {
			return aiControl{}, bad
		}
	case "/thinking":
		switch arg {
		case "", "off", "minimal", "low", "medium", "high", "xhigh", "max":
		default:
			return aiControl{}, bad
		}
	case "/queue":
		if hasArg && arg != "clear" && !(registered && aiQueueCallback(text)) {
			return aiControl{}, bad
		}
	case "/name":
		if len(arg) > 80 {
			return aiControl{}, bad
		}
	case "/continue":
		if hasArg {
			return aiControl{}, bad
		}
		c.lane = "turn"
	case "/start", "/help", "/status", "/settings", "/compact", "/next", "/abort", "/stop":
		if hasArg {
			return aiControl{}, bad
		}
	default:
		return aiControl{}, bad
	}
	return c, nil
}

// Additive migration from prompt-only menus. Keep kind (execution authority)
// separate from lane (scheduling); a claimed job has already shed its payload.
func migrateAIControls(ctx context.Context, tx *sql.Tx) error {
	for _, col := range []struct{ table, name, decl string }{
		{"ai_clients", "controls_version", "INTEGER NOT NULL DEFAULT 1 CHECK(controls_version IN (1,2))"},
		{"ai_choices", "kind", "TEXT NOT NULL DEFAULT 'action' CHECK(kind IN ('action','command'))"},
		{"ai_jobs", "lane", "TEXT NOT NULL DEFAULT 'turn' CHECK(lane IN ('turn','control','boundary'))"},
	} {
		exists, err := columnExists(ctx, tx, col.table, col.name)
		if err != nil {
			return err
		}
		if !exists {
			if _, err = tx.ExecContext(ctx, "ALTER TABLE "+col.table+" ADD COLUMN "+col.name+" "+col.decl); err != nil {
				return err
			}
			if col.name == "lane" {
				if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET lane='control' WHERE kind='command'`); err != nil {
					return err
				}
			}
		}
	}
	if err := migrateAIQueueControls(ctx, tx); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `CREATE INDEX IF NOT EXISTS ai_claimed_boundaries ON ai_jobs(client) WHERE lane='boundary';
	 CREATE TRIGGER IF NOT EXISTS ai_job_keeps_kind BEFORE UPDATE OF kind,lane ON ai_jobs
	 WHEN OLD.kind<>NEW.kind OR OLD.lane<>NEW.lane BEGIN SELECT RAISE(ABORT,'immutable AI execution class'); END;`)
	return err
}
