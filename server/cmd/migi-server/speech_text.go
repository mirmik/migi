package main

import (
	"html"
	"regexp"
	"strings"
	"unicode"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	ext "github.com/yuin/goldmark/extension/ast"
	"github.com/yuin/goldmark/text"
)

type speechPart struct {
	paragraph int
	text      string
}

var (
	speechMarkdown = goldmark.New(goldmark.WithExtensions(extension.Table, extension.Strikethrough))
	speechFormula  = regexp.MustCompile(`(?s)\$\$.+?\$\$|\\\[.+?\\\]|\\\(.+?\\\)|\$[^$\n]+\$`)
	speechNoise    = regexp.MustCompile(`(?i)https?://\S+|\b[0-9a-f]{24,}\b|(?:[~.]?/|[a-z]:\\)[^\s]{30,}`)
)

// Keep paragraph boundaries independent of the model's shorter inference windows.
func speechParts(body string) []speechPart {
	source := []byte(body)
	doc := speechMarkdown.Parser().Parse(text.NewReader(source))
	var parts []speechPart
	var block strings.Builder
	paragraph := 0
	flush := func() {
		s := html.UnescapeString(block.String())
		block.Reset()
		s = speechFormula.ReplaceAllString(s, " Формула в тексте. ")
		s = strings.Join(strings.Fields(speechNoise.ReplaceAllString(s, " ")), " ")
		if strings.IndexFunc(s, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsNumber(r) }) < 0 {
			return
		}
		paragraph++
		for rest := []rune(s); len(rest) > 0; {
			n := min(len(rest), 180)
			cut := n
			for i := n - 1; i >= 0; i-- {
				if !unicode.IsSpace(rest[i]) {
					continue
				}
				if cut == n && i >= 80 {
					cut = i
				}
				if i >= 35 && strings.ContainsRune(".!?…", rest[i-1]) {
					cut = i
					break
				}
			}
			if n == len(rest) {
				cut = n
			}
			parts = append(parts, speechPart{paragraph, string(rest[:cut])})
			rest = rest[cut:]
			for len(rest) > 0 && unicode.IsSpace(rest[0]) {
				rest = rest[1:]
			}
		}
	}
	_ = ast.Walk(doc, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		switch n := node.(type) {
		case *ast.Paragraph, *ast.TextBlock, *ast.Heading:
			if !entering {
				flush()
			}
		case *ast.FencedCodeBlock, *ast.CodeBlock, *ext.Table:
			if entering {
				if _, ok := node.(*ext.Table); ok {
					block.WriteString("Таблица в тексте.")
				} else {
					block.WriteString("Код в тексте.")
				}
				flush()
			}
			return ast.WalkSkipChildren, nil
		case *ext.Strikethrough, *ast.AutoLink, *ast.RawHTML, *ast.HTMLBlock:
			return ast.WalkSkipChildren, nil
		case *ast.Text:
			if entering {
				block.Write(n.Segment.Value(source))
				if n.SoftLineBreak() || n.HardLineBreak() {
					block.WriteByte(' ')
				}
			}
		case *ast.String:
			if entering {
				block.Write(n.Value)
			}
		}
		return ast.WalkContinue, nil
	})
	return parts
}
