package main

import (
	"bufio"
	"compress/gzip"
	"fmt"
	"os"
	"strings"
	"unicode"
)

func main() {
	dict := map[string]bool{}
	f, _ := os.Open(os.Args[1])
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		w := strings.SplitN(sc.Text(), "\t", 2)[0]
		dict[strings.ReplaceAll(strings.ToLower(w), "ё", "е")] = true
	}
	f.Close()
	zr, err := gzip.NewReader(bufio.NewReaderSize(os.Stdin, 1<<20))
	if err != nil { panic(err) }
	r := bufio.NewReaderSize(zr, 1<<20)
	counts := map[string]int64{}
	var lines int64
	for {
		line, err := r.ReadString('\n')
		lines++
		prev := ""
		var cur []rune
		flush := func(boundary bool) {
			if len(cur) > 0 {
				w := strings.Trim(string(cur), "-")
				w = strings.ReplaceAll(strings.ToLower(w), "ё", "е")
				if dict[w] {
					if prev != "" { counts[prev+"\t"+w]++ }
					prev = w
				} else {
					prev = ""
				}
				cur = cur[:0]
			}
			if boundary { prev = "" }
		}
		for _, c := range line {
			if unicode.IsLetter(c) || (c == '-' && len(cur) > 0) {
				cur = append(cur, c)
			} else if c == ' ' || c == '\t' {
				flush(false)
			} else {
				flush(true)
			}
		}
		flush(true)
		if err != nil { break }
	}
	w := bufio.NewWriter(os.Stdout)
	for k, v := range counts {
		if v >= 3 { fmt.Fprintf(w, "%s\t%d\n", k, v) }
	}
	w.Flush()
	fmt.Fprintln(os.Stderr, "lines", lines)
}
