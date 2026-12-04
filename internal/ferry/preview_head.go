package ferry

import (
	"html"
	"net/url"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

const htmlSpace = " \t\n\r\f"

// Visit only complete metadata tags in a conservative subset of HTML head
// syntax. Stop at malformed tags, an implicit body or ambiguous constructs.
func scanPreviewHead(data []byte, visit func(tag string, attrs map[string]string, rawTitle string)) {
	s := strings.TrimPrefix(string(data), "\ufeff")
scan:
	for {
		s = strings.TrimLeft(s, htmlSpace)
		if strings.HasPrefix(s, "<!--") {
			comment, rest, ok := strings.Cut(s[4:], "--")
			if !ok || strings.HasPrefix(comment, ">") || strings.HasPrefix(comment, "->") || !strings.HasPrefix(rest, ">") {
				break
			}
			s = rest[1:]
			continue
		}
		if len(s) >= 15 && strings.EqualFold(s[:15], "<!doctype html>") {
			s = s[15:]
			continue
		}
		tag, attrs, rest := headTag(s)
		s = rest
		switch tag {
		case "html", "head", "link":
		case "base", "meta":
			visit(tag, attrs, "")
		case "script", "style", "title":
			end := rawEnd[tag].FindStringIndex(s)
			if end == nil {
				break scan
			}
			body := s[:end[0]]
			// Don't guess the end of a script with escaped/double-escaped states.
			if tag == "script" && strings.Contains(body, "<!--") {
				break scan
			}
			tail := strings.TrimLeft(s[end[0]+2+len(tag):], htmlSpace)
			if !strings.HasPrefix(tail, ">") {
				break scan
			}
			s = tail[1:]
			if tag == "title" {
				visit(tag, attrs, body)
			}
		default:
			break scan // includes </head>, <body>, plain text and EOF
		}
	}
}

func readPreviewHead(data []byte, page *url.URL) (linkPreview, *url.URL) {
	var card linkPreview
	var titles, descriptions [3]string // Open Graph, Twitter, plain HTML
	var images [2]string
	base, sawBase := page, false
	scanPreviewHead(data, func(tag string, attrs map[string]string, rawTitle string) {
		switch tag {
		case "title":
			if titles[2] == "" {
				titles[2] = pageDetail(html.UnescapeString(rawTitle), page, 200)
			}
		case "base":
			if raw, ok := attrs["href"]; ok && !sawBase {
				sawBase = true
				if raw != "" {
					base = previewImageURL(page, html.UnescapeString(raw))
				}
			}
		case "meta":
			key := attrs["property"]
			if key == "" {
				key = attrs["name"]
			}
			value := html.UnescapeString(attrs["content"])
			var slot *string
			limit := 0
			switch strings.ToLower(html.UnescapeString(key)) {
			case "og:title":
				slot, limit = &titles[0], 200
			case "twitter:title":
				slot, limit = &titles[1], 200
			case "og:description":
				slot, limit = &descriptions[0], 400
			case "twitter:description":
				slot, limit = &descriptions[1], 400
			case "description":
				slot, limit = &descriptions[2], 400
			case "og:image", "og:image:url":
				slot = &images[0]
			case "twitter:image", "twitter:image:src":
				slot = &images[1]
			}
			if slot != nil && *slot == "" {
				if limit != 0 {
					value = pageDetail(value, page, limit)
				}
				*slot = value
			}
		}
	})
	for _, title := range titles {
		if title != "" {
			card.Title = title
			break
		}
	}
	for _, desc := range descriptions {
		if desc != "" && !strings.EqualFold(desc, card.Title) {
			card.Description = desc
			break
		}
	}
	for _, raw := range images {
		raw = strings.Trim(raw, " ")
		origin := base
		if origin == nil {
			// An unsafe base disqualifies relative images, not absolute URLs.
			if previewURL(raw) == nil {
				continue
			}
			origin = page
		}
		if img := previewImageURL(origin, raw); img != nil {
			return card, img
		}
	}
	return card, nil
}

var rawEnd = map[string]*regexp.Regexp{
	"script": regexp.MustCompile(`(?i)</script[\t\n\f\r />]`),
	"style":  regexp.MustCompile(`(?i)</style[\t\n\f\r />]`),
	"title":  regexp.MustCompile(`(?i)</title[\t\n\f\r />]`),
}

func headTag(s string) (string, map[string]string, string) {
	if len(s) < 3 || s[0] != '<' {
		return "", nil, ""
	}
	i := strings.IndexAny(s[1:], htmlSpace+"/>")
	if i < 1 {
		return "", nil, ""
	}
	tag := strings.ToLower(s[1 : 1+i])
	s = s[1+i:]
	attrs := map[string]string{}
	for {
		s = strings.TrimLeft(s, htmlSpace)
		if strings.HasPrefix(s, "/>") {
			return tag, attrs, s[2:]
		}
		if strings.HasPrefix(s, ">") {
			return tag, attrs, s[1:]
		}
		i = strings.IndexAny(s, htmlSpace+`/=>"'<`)
		if i <= 0 {
			return "", nil, ""
		}
		key := strings.ToLower(s[:i])
		s = strings.TrimLeft(s[i:], htmlSpace)
		value := ""
		if strings.HasPrefix(s, "=") {
			s = strings.TrimLeft(s[1:], htmlSpace)
			if s == "" {
				return "", nil, ""
			}
			if q := s[0]; q == '\'' || q == '"' {
				end := strings.IndexByte(s[1:], q)
				if end < 0 {
					return "", nil, ""
				}
				value, s = s[1:1+end], s[2+end:]
			} else {
				end := strings.IndexAny(s, htmlSpace+`>"'<`)
				if end <= 0 {
					return "", nil, ""
				}
				value, s = s[:end], s[end:]
			}
		}
		switch key {
		case "name", "property", "content", "href":
			if _, seen := attrs[key]; !seen {
				attrs[key] = value
			}
		}
	}
}

func plainPreviewText(raw string) string {
	return strings.Join(strings.FieldsFunc(raw, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
	}), " ")
}

func boundedPreviewText(text string, limit int) string {
	runes := []rune(text)
	if len(runes) > limit {
		runes = runes[:limit]
	}
	return string(runes)
}

// An address (including a scheme-less host/path) isn't a second line of
// metadata. Don't reject actual prose that merely mentions an address.
func addressOnly(text string) bool {
	if strings.Contains(text, " ") {
		return false
	}
	u, err := url.Parse(text)
	if err == nil && (u.Scheme == "http" || u.Scheme == "https") && u.Host != "" {
		return true
	}
	u, err = url.Parse("//" + strings.TrimPrefix(text, "//"))
	return err == nil && publicHostname(strings.ToLower(u.Hostname()))
}

func pageDetail(raw string, page *url.URL, limit int) string {
	// A page that declares its charset only in a meta tag may not be UTF-8.
	if !utf8.ValidString(raw) {
		return ""
	}
	text := plainPreviewText(raw)
	trim := strings.TrimRight(text, "/")
	host := strings.TrimPrefix(page.Host, "www.")
	if trim == "" || strings.EqualFold(trim, page.Host) || strings.EqualFold(trim, host) ||
		strings.EqualFold(trim, strings.TrimRight(page.Host+page.RequestURI(), "/")) || addressOnly(text) {
		return ""
	}
	// On a bare homepage, the same single name as the visible domain adds
	// nothing (e.g. YouTube at www.youtube.com). Keep descriptive site titles.
	if label, tld, ok := strings.Cut(host, "."); ok && !strings.Contains(tld, ".") &&
		(page.Path == "" || page.Path == "/") && strings.EqualFold(trim, label) {
		return ""
	}
	return boundedPreviewText(text, limit)
}
