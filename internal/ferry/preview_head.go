package ferry

import (
	"html"
	"net/url"
	"regexp"
	"strings"
	"unicode"
)

const htmlSpace = " \t\n\r\f"

// This is a reader for a conservative subset of HTML head syntax, not an HTML
// renderer. Stop rather than search past malformed tags, an implicit body, or
// ambiguous constructs (e.g. templates). Only complete tokens contribute.
func readPreviewHead(data []byte, page *url.URL) (linkPreview, *url.URL) {
	var card linkPreview
	var titles, descriptions [3]string // Open Graph, Twitter, plain HTML
	var images [2]string
	base, sawBase := page, false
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
			switch strings.ToLower(html.UnescapeString(key)) {
			case "og:title":
				slot = &titles[0]
			case "twitter:title":
				slot = &titles[1]
			case "og:description":
				slot = &descriptions[0]
			case "twitter:description":
				slot = &descriptions[1]
			case "description":
				slot = &descriptions[2]
			case "og:image", "og:image:url":
				slot = &images[0]
			case "twitter:image", "twitter:image:src":
				slot = &images[1]
			}
			if slot != nil && *slot == "" {
				*slot = value
			}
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
			if tag == "title" && titles[2] == "" {
				titles[2] = html.UnescapeString(body)
			}
		default:
			break scan // includes </head>, <body>, plain text and EOF
		}
	}
	card.Title = previewDetail(titles, page, 200)
	card.Description = previewDetail(descriptions, page, 400)
	if strings.EqualFold(card.Title, card.Description) {
		card.Description = ""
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

func previewDetail(values [3]string, page *url.URL, limit int) string {
	for _, raw := range values {
		text := strings.Join(strings.FieldsFunc(raw, func(r rune) bool {
			return unicode.IsSpace(r) || unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
		}), " ")
		trim := strings.TrimRight(text, "/")
		if trim == "" || strings.EqualFold(trim, page.Host) || strings.EqualFold(trim, page.Scheme+"://"+page.Host) ||
			strings.EqualFold(trim, strings.TrimPrefix(page.Host, "www.")) ||
			strings.EqualFold(trim, strings.TrimRight(page.String(), "/")) || strings.EqualFold(trim, strings.TrimRight(page.Host+page.RequestURI(), "/")) {
			continue
		}
		runes := []rune(text)
		if len(runes) > limit {
			runes = runes[:limit]
		}
		return string(runes)
	}
	return ""
}
