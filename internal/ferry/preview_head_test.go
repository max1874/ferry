package ferry

import (
	"bytes"
	"image"
	"image/jpeg"
	"image/png"
	"strings"
	"testing"
)

func TestPreviewHeadReadsMetadataNotMarkupLookalikes(t *testing.T) {
	page := previewURL("https://news.publicsite.com/articles/one")
	const head = `<!DOCTYPE html><HtMl lang=en><HeAd>
		<!-- <meta property=og:title content=comment> -->
		<script type=application/javascript>let s="<meta property='og:title' content='fake'>";</SCRIPT >
		<style>.a:before {content:"<meta property=og:title content=style>"}</style>
		<link rel=icon title="ignored > <meta property=og:title content=attribute>">
		<title>Default &amp; more</title>
		<meta name=twitter:title content='Twitter'>
		<META content="The &quot;A &gt; B&quot; guide" property='og:title'>
		<meta name=description content='fallback desc'>
		<meta content='Birds&#x20;and\n    bees' name=twitter:description>
		<meta property=og:image content='//other.publicsite.com/card'>
		<meta name=twitter:image content=img.png?a=1&amp;b=2>
		</head><body><meta property=og:description content=body></body>`
	card, img := readPreviewHead([]byte(strings.ReplaceAll(head, `\n`, "\n")), page)
	if card.Title != `The "A > B" guide` || card.Description != "Birds and bees" || img == nil || img.String() != "https://news.publicsite.com/articles/img.png?a=1&b=2" {
		t.Fatalf("got %+v and %v", card, img)
	}
	for _, stop := range []string{`</head>`, `<body>`, `plain body text`, `<div>`, `<template>`, `<noscript>`, `<meta name='unfinished`, `<!-- unfinished`, `<script>`, `<style>`} {
		card, img := readPreviewHead([]byte(`<title>Fallback &amp; 🛶</title>`+stop+`<meta property=og:title content=wrong><meta property=og:image content=/wrong>`), page)
		if card.Title != "Fallback & 🛶" || img != nil {
			t.Errorf("parsed past %q: %+v %v", stop, card, img)
		}
	}
	text := `<meta property=og:title content='news.publicsite.com'><meta name=twitter:title content=Useful><base href='https://other.publicsite.com/'><meta property=og:image content=/elsewhere>`
	card, img = readPreviewHead([]byte(text), page)
	if card.Title != "Useful" || img != nil {
		t.Fatal(card, img)
	}
	_, img = readPreviewHead([]byte(`<base href='/pictures/'><meta property=og:image content=cover.png>`), page)
	if img == nil || img.String() != "https://news.publicsite.com/pictures/cover.png" {
		t.Fatal("same-origin base was not honored", img)
	}
	_, img = readPreviewHead([]byte(`<meta property=og:image content='&#10;/cover.png'>`), page)
	if img != nil {
		t.Fatal("image reference contained a control character")
	}
}

func TestPreviewHeadKeepsUsefulAlternatives(t *testing.T) {
	page := previewURL("https://www.xalalau.com/")
	const head = `<meta property=og:title content='https://xalalau.com/'>
		<meta property=og:title content='Walking the shoreline'>
		<meta property=og:description content='Walking the shoreline'>
		<meta name=description content='Field notes from xalalau.com'>`
	card, _ := readPreviewHead([]byte(head), page)
	if card.Title != "Walking the shoreline" || card.Description != "Field notes from xalalau.com" {
		t.Fatalf("discarded useful published text: %+v", card)
	}
	for _, label := range []string{"www.xalalau.com", "Xalalau", "HTTPS://xalalau.com", "xalalau.com/"} {
		card, _ := readPreviewHead([]byte("<title>"+label+"</title>"), page)
		if card.Title != "" {
			t.Errorf("repeated address as %q", card.Title)
		}
	}
}

func TestPreviewDetailLimitsUnicodeScalars(t *testing.T) {
	page := previewURL("https://news.publicsite.com/")
	for _, tc := range []struct {
		n    int
		want int
	}{{199, 199}, {200, 200}, {201, 200}} {
		text := `<title>` + strings.Repeat("🛶", tc.n) + `</title><meta name=description content='` + strings.Repeat("雪", tc.n+200) + `'>`
		card, _ := readPreviewHead([]byte(text), page)
		if card.Title != strings.Repeat("🛶", tc.want) || card.Description != strings.Repeat("雪", tc.want+200) {
			t.Fatal("incorrect scalar truncation")
		}
	}
}

func TestPreviewImageRequiresCompleteBoundedNativeRaster(t *testing.T) {
	for _, typ := range []string{"image/jpeg", "image/png"} {
		encode := func(w, h int) []byte {
			im := image.NewGray(image.Rect(0, 0, w, h))
			var b bytes.Buffer
			var err error
			if typ == "image/jpeg" {
				err = jpeg.Encode(&b, im, nil)
			} else {
				err = png.Encode(&b, im)
			}
			if err != nil {
				t.Fatal(err)
			}
			return b.Bytes()
		}
		valid := encode(8, 8)
		other := "image/jpeg"
		if typ == other {
			other = "image/png"
		}
		if decodePreviewImage(valid, other) != nil {
			t.Fatal("accepted mismatched type")
		}
		for _, bad := range [][]byte{nil, []byte("not an image"), valid[:len(valid)/2], encode(2049, 1), encode(1500, 1500), bytes.Repeat([]byte{1}, previewByteLimit+1)} {
			if decodePreviewImage(bad, typ) != nil {
				t.Fatalf("accepted invalid %s (%d bytes)", typ, len(bad))
			}
		}
		const trailing = "non-image metadata must not escape"
		got := decodePreviewImage(append(valid, trailing...), typ)
		if got == nil || got.Type != typ || bytes.Contains(got.Data, []byte(trailing)) {
			t.Fatal("failed to sanitize valid raster")
		}
		if im, _, err := image.Decode(bytes.NewReader(got.Data)); err != nil || im.Bounds() != image.Rect(0, 0, 8, 8) {
			t.Fatal("could not decode returned raster", err)
		}
	}
}
