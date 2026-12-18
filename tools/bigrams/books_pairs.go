package main

import (
	"bufio"
	"compress/gzip"
	"fmt"
	"os"
	"strconv"
	"strings"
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
	minYear, _ := strconv.Atoi(os.Args[2])
	zr, err := gzip.NewReader(bufio.NewReaderSize(os.Stdin, 1<<20))
	if err != nil { panic(err) }
	r := bufio.NewReaderSize(zr, 1<<20)
	counts := map[string]int64{}
	for {
		line, err := r.ReadString('\n')
		if len(line) > 0 {
			tab := strings.IndexByte(line, '\t')
			if tab > 0 {
				ng := line[:tab]
				if !strings.Contains(ng, "_") {
					sp := strings.IndexByte(ng, ' ')
					if sp > 0 {
						a := strings.ReplaceAll(strings.ToLower(ng[:sp]), "ё", "е")
						b := strings.ReplaceAll(strings.ToLower(ng[sp+1:]), "ё", "е")
						if dict[a] && dict[b] {
							var total int64
							for _, rec := range strings.Split(strings.TrimRight(line[tab+1:], "\n"), "\t") {
								c1 := strings.IndexByte(rec, ',')
								if c1 < 0 { continue }
								y, _ := strconv.Atoi(rec[:c1])
								if y < minYear { continue }
								rest := rec[c1+1:]
								c2 := strings.IndexByte(rest, ',')
								if c2 < 0 { continue }
								m, _ := strconv.ParseInt(rest[:c2], 10, 64)
								total += m
							}
							if total > 0 { counts[a+"\t"+b] += total }
						}
					}
				}
			}
		}
		if err != nil { break }
	}
	w := bufio.NewWriter(os.Stdout)
	for k, v := range counts {
		if v >= 20 { fmt.Fprintf(w, "%s\t%d\n", k, v) }
	}
	w.Flush()
}
