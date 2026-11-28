package ferry

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestAIMediaSetInvalidation(t *testing.T) {
	for _, mode := range []string{"recall", "recall intent", "metadata", "edit caption", "revoke operator", "rotate", "disable", "clear", "missing sibling", "rewritten sibling"} {
		t.Run(mode, func(t *testing.T) {
			f := newJobsFixture(t)
			f.mediaStart()
			a := f.mediaFile(f.root, f.peer.Token, "", "one")
			b := f.mediaFile(f.root, f.peer.Token, "", "two")
			path := f.root + "/interactions"
			claimed := f.mediaInput("caption", a.ID, b.ID)
			f.req("POST", path, f.peer.Token, claimed, 201)
			job := f.mediaClaim()
			if job == nil || job.ID != claimed["id"] {
				t.Fatal("missing leased job")
			}
			waiting := f.mediaInput("queued", b.ID, a.ID)
			f.req("POST", path, f.peer.Token, waiting, 201)
			read := f.fileRequest(job, b.ID)
			check := f.leaseRequest(job)
			f.req("POST", aiCheckAttachmentPath, f.token, check, 200)
			f.req("POST", aiReadAttachmentPath, f.token, read, 200)
			wantClaimed, wantWaiting, status := "unknown", "cancelled", 409
			switch mode {
			case "recall":
				f.req("DELETE", f.root+"/messages/"+a.ID, f.owner.Token, nil, 200)
			case "recall intent":
				if _, err := f.store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES(?,?)`, a.ID, f.settings.TimelineID); err != nil {
					t.Fatal(err)
				}
				if _, err := os.Stat(filepath.Join(f.store.blobsDir, a.ID+".blob")); err != nil {
					t.Fatal("fixture needs pending blob", err)
				}
			case "metadata":
				// Even restoring the same filename cannot re-arm the old admission.
				for _, name := range []string{"different.bin", a.File.Name} {
					if _, err := f.store.db.Exec(`UPDATE messages SET file_name=? WHERE id=?`, name, a.ID); err != nil {
						t.Fatal(err)
					}
				}
			case "edit caption":
				for _, q := range []map[string]any{claimed, waiting} {
					var source string
					if err := f.store.db.QueryRow(`SELECT source FROM ai_jobs WHERE id=?`, q["id"]).Scan(&source); err != nil {
						t.Fatal(err)
					}
					f.req("PUT", f.root+"/messages/"+source+"/text", f.owner.Token, map[string]any{"text": "changed", "expected_edit_sequence": 0}, 200)
				}
			case "revoke operator":
				f.req("DELETE", "/api/v1/devices/"+f.peer.Device.ID, f.owner.Token, nil, 204)
			case "rotate":
				var fresh issuedIntegration
				decodeResponse(t, f.req("POST", integrationSettingsPath+"/"+f.grant+"/regenerate", f.owner.Token, nil, 200), &fresh)
				f.req("POST", aiReadAttachmentPath, f.token, read, 401)
				f.req("POST", aiCheckAttachmentPath, f.token, check, 401)
				f.token = fresh.Token
			case "disable":
				f.toggle(false)
			case "clear":
				detail := catalogGetDetail(t, f.h, f.owner.Token, f.settings.TimelineID, true)
				f.req("POST", f.root+"/clear", f.owner.Token, map[string]any{"confirmation": "Delete all", "revision": detail.Revision}, 200)
			case "missing sibling", "rewritten sibling":
				p := filepath.Join(f.store.blobsDir, a.ID+".blob")
				if mode == "missing sibling" {
					if err := os.Remove(p); err != nil {
						t.Fatal(err)
					}
				} else {
					if err := os.WriteFile(p, []byte("new"), 0600); err != nil {
						t.Fatal(err)
					}
					// Fixed distinct timestamp even on coarse filesystems.
					if err := os.Chtimes(p, time.Unix(10, 0), time.Unix(10, 0)); err != nil {
						t.Fatal(err)
					}
				}
				// No recall was recorded. Refuse even the other readable file and
				// all new output; do not claim this turn was cancelled by its owner.
				wantClaimed, wantWaiting = "claimed", "queued"
			}
			f.req("POST", aiReadAttachmentPath, f.token, read, status)
			f.req("POST", aiCheckAttachmentPath, f.token, check, status)
			f.publish(f.resultBody(job, "must not appear"), status)
			if mode == "clear" {
				catalogDBCount(t, f.store, 0, `SELECT COUNT(*) FROM ai_job_files`)
				return
			}
			for id, state := range map[string]string{job.ID: wantClaimed, waiting["id"].(string): wantWaiting} {
				catalogDBCount(t, f.store, 1, `SELECT COUNT(*) FROM ai_jobs WHERE id=? AND state=?`, id, state)
			}
			catalogDBCount(t, f.store, 0, `SELECT COUNT(*) FROM messages WHERE text_body='must not appear'`)
		})
	}
}

func TestAIMediaRecallAfterCompletionRevokesMenu(t *testing.T) {
	f := newJobsFixture(t)
	f.mediaStart()
	file := f.mediaFile(f.root, f.owner.Token, "", "data")
	q := f.mediaInput("caption", file.ID)
	f.req("POST", f.root+"/interactions", f.owner.Token, q, 201)
	j := f.mediaClaim()
	p := f.resultBody(j, "reply")
	p["inline_keyboard"] = aiTestChoices
	id := f.publish(p, 200)
	callback := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	f.req("DELETE", f.root+"/messages/"+file.ID, f.peer.Token, nil, 200)
	f.publish(p, 409)
	f.menu(id, 0, aiTestChoices, 409)
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("action", callback), 409)
	if f.history()[0].ReplyMarkup != nil {
		t.Fatal("stale source retained live menu")
	}
}
