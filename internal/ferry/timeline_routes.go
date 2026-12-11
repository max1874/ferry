package ferry

import "net/http"

// Keep the two content surfaces identical, not two API implementations. Routes
// without a timeline ID always mean Default for existing apps and exporters.
// Devices, join settings, and bearerless download grants are never replicated.
func (s *server) registerTimelineRoutes(api *protectedAPI) {
	api.route("GET /api/v1/timelines", readContent, s.listTimelines)
	api.HandleFunc("POST /api/v1/timelines", s.createTimeline)
	api.HandleFunc("PATCH /api/v1/timelines/{timeline_id}", s.renameTimeline)
	api.route("GET /api/v1/timelines/{timeline_id}", readContent, s.timelineDetail)
	api.HandleFunc("POST /api/v1/timelines/{timeline_id}/clear", s.clearTimeline)
	api.HandleFunc("DELETE /api/v1/timelines/{timeline_id}", s.deleteTimeline)
	api.HandleFunc("GET /api/v1/timelines/{timeline_id}/retention", s.timelineRetention)
	api.HandleFunc("PUT /api/v1/timelines/{timeline_id}/retention", s.updateTimelineRetention)

	api.HandleFunc("POST /api/v1/timelines/{timeline_id}/interactions", s.inTimeline(s.aiInvoke))
	api.HandleFunc("GET /api/v1/timelines/{timeline_id}/interactions/{id}", s.inTimeline(s.aiReceipt))
	api.HandleFunc("GET /api/v1/timelines/{timeline_id}/ai/progress", s.inTimeline(s.aiProgressGet))

	for _, route := range []struct {
		method, path string
		grant        integrationGrant
		handle       http.HandlerFunc
	}{
		{"GET", "/messages", readContent, s.listMessages},
		{"GET", "/search", readContent, s.searchMessages},
		{"GET", "/favorites", readContent, s.listFavorites},
		{"GET", "/export", readContent, s.exportTimeline},
		{"POST", "/export/zip-link", deviceOnly, s.createZIPLink},
		{"POST", "/export/group-zip-link", deviceOnly, s.createGroupZIPLink},
		{"DELETE", "/messages/{message_id}", writeContent, s.retractMessage},
		{"PUT", "/messages/{message_id}/text", writeContent, s.editText},
		{"GET", "/messages/{message_id}/text-history", readContent, s.textHistory},
		{"POST", "/messages/{message_id}/link-preview", deviceOnly, s.linkPreview},
		{"PUT", "/messages/{message_id}/favorite", writeContent, s.updateFavorite},
		{"POST", "/messages/tags", writeContent, s.assignTags},
		{"POST", "/messages/text", writeContent, s.createText},
		{"POST", "/messages/file", writeContent, s.createFile},
		{"POST", "/messages/forward", writeContent, s.forwardMessage},
		{"GET", "/files/{message_id}", readContent, s.downloadFile},
		{"GET", "/files/{message_id}/preview", readContent, s.previewFile},
		{"GET", "/files/{message_id}/thumbnail", readContent, s.thumbnailFile},
		{"POST", "/files/{message_id}/link", deviceOnly, s.createDownloadLink},
	} {
		api.route(route.method+" /api/v1"+route.path, route.grant, route.handle)
		api.route(route.method+" /api/v1/timelines/{timeline_id}"+route.path, route.grant, s.inTimeline(route.handle))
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
