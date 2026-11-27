package ferry

import "net/http"

// Keep the two content surfaces identical, not two API implementations. Routes
// without a timeline ID always mean Default for existing apps and exporters.
// Devices, join settings, and bearerless download grants are never replicated.
func (s *server) registerTimelineRoutes(api *http.ServeMux) {
	api.HandleFunc("GET /api/v1/timelines", s.listTimelines)
	api.HandleFunc("POST /api/v1/timelines", s.createTimeline)
	api.HandleFunc("GET /api/v1/timelines/{timeline_id}", s.timelineDetail)
	api.HandleFunc("POST /api/v1/timelines/{timeline_id}/clear", s.clearTimeline)
	api.HandleFunc("DELETE /api/v1/timelines/{timeline_id}", s.deleteTimeline)

	for _, route := range []struct {
		method, path string
		handle       http.HandlerFunc
	}{
		{"GET", "/messages", s.listMessages},
		{"GET", "/search", s.searchMessages},
		{"GET", "/export", s.exportTimeline},
		{"POST", "/export/zip-link", s.createZIPLink},
		{"POST", "/export/group-zip-link", s.createGroupZIPLink},
		{"DELETE", "/messages/{message_id}", s.retractMessage},
		{"PUT", "/messages/{message_id}/text", s.editText},
		{"POST", "/messages/{message_id}/link-preview", s.linkPreview},
		{"PUT", "/messages/{message_id}/favorite", s.updateFavorite},
		{"POST", "/messages/text", s.createText},
		{"POST", "/messages/file", s.createFile},
		{"GET", "/files/{message_id}", s.downloadFile},
		{"POST", "/files/{message_id}/link", s.createDownloadLink},
	} {
		api.HandleFunc(route.method+" /api/v1"+route.path, route.handle)
		api.HandleFunc(route.method+" /api/v1/timelines/{timeline_id}"+route.path, s.inTimeline(route.handle))
	}
}

func writeTimelineNotFound(w http.ResponseWriter) {
	writeError(w, http.StatusNotFound, "timeline_not_found", "timeline was not found")
}

func (s *server) inTimeline(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("timeline_id")
		if id != defaultTimelineID && !validID(id) {
			writeTimelineNotFound(w)
			return
		}
		available, err := s.store.timelineAvailable(r.Context(), id)
		if err != nil {
			s.internalError(w, err)
			return
		}
		if !available {
			writeTimelineNotFound(w)
			return
		}
		next(w, r.WithContext(withTimeline(r.Context(), id)))
	}
}
