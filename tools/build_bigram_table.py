"""Mix large-corpus word pairs into ``app/src/main/assets/ru_bigrams.tsv``.

The keyboard used to ship 30 000 pairs counted from Tatoeba, a small corpus full of «Том», «Мэри»
and «Бостон». This script builds the table from two large corpora instead:

* Google Books Ngram (v3, 2020, Russian 2-grams, CC BY 3.0) for volume and correct case
  government («в Москве», «на работе»). ``tools/bigrams/books_pairs.go`` streams each of the
  69 shards and sums the counts since 1960 for pairs whose both words are in ``ru_dict.tsv``.
* OpenSubtitles 2018 (OPUS, Russian monolingual) for conversational phrases that matter in
  chats («спокойной ночи», «я тебе позвоню»). ``tools/bigrams/subtitle_pairs.go`` counts pairs of
  adjacent dictionary words inside one clause.

Both extractors write ``previous<TAB>next<TAB>count`` with ``ё`` folded to ``е``. Example::

    cd tools/bigrams && go build -o books_pairs books_pairs.go && go build -o subtitle_pairs subtitle_pairs.go
    curl -s https://storage.googleapis.com/books/ngrams/books/20200217/rus/2-00012-of-00069.gz \\
        | ./books_pairs ../../app/src/main/assets/ru_dict.tsv 1960 > books/00012.tsv   # all 69 shards
    curl -s https://object.pouta.csc.fi/OPUS-OpenSubtitles/v2018/mono/ru.txt.gz \\
        | ./subtitle_pairs ../../app/src/main/assets/ru_dict.tsv > subs.tsv
    python tools/build_bigram_table.py --books 'books/*.tsv' --subs subs.tsv

For every previous word the two corpora are turned into conditional probabilities
P(next | previous) and mixed (subtitles weigh more: the keyboard is used for messages). The
followers kept per word scale with how much evidence the word has, and each pair is stored as a
count out of 1 000 000, which is what the engine's normalisation expects.
"""
from __future__ import annotations

import argparse
import glob
from collections import defaultdict
from pathlib import Path

SUBS_WEIGHT = 0.6
BOOKS_WEIGHT = 0.4
MIN_BOOKS_EVIDENCE = 3000
MIN_SUBS_EVIDENCE = 200
MIN_PROBABILITY = 0.003
MIN_PROBABILITY_DEEP = 0.00005
SCALE = 1_000_000


def read_pairs(paths: list[str]) -> dict[str, dict[str, int]]:
    table: dict[str, dict[str, int]] = defaultdict(dict)
    for path in paths:
        with open(path, encoding="utf-8") as handle:
            for line in handle:
                parts = line.rstrip("\n").split("\t")
                if len(parts) != 3:
                    continue
                previous, following, count = parts[0], parts[1], int(parts[2])
                row = table[previous]
                row[following] = row.get(following, 0) + count
    return table


def conditional(table: dict[str, dict[str, int]], min_evidence: int) -> dict[str, dict[str, float]]:
    result: dict[str, dict[str, float]] = {}
    for previous, row in table.items():
        total = sum(row.values())
        if total < min_evidence:
            continue
        result[previous] = {word: count / total for word, count in row.items()}
    return result


def followers_limit(evidence: float) -> int:
    """More followers for words with more evidence: prepositions get hundreds, rare words a few."""
    if evidence >= 2.0:
        return 240
    if evidence >= 1.0:
        return 80
    if evidence >= 0.3:
        return 30
    return 12


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--books", required=True, help="glob of books_pairs outputs")
    parser.add_argument("--subs", required=True, help="subtitle_pairs output")
    parser.add_argument("--dict", default="app/src/main/assets/ru_dict.tsv")
    parser.add_argument("--output", default="app/src/main/assets/ru_bigrams.tsv")
    parser.add_argument("--max-pairs", type=int, default=400_000)
    args = parser.parse_args()

    known = set()
    with open(args.dict, encoding="utf-8") as handle:
        for line in handle:
            known.add(line.split("\t", 1)[0].lower().replace("ё", "е"))

    books_raw = read_pairs(sorted(glob.glob(args.books)))
    subs_raw = read_pairs([args.subs])
    books = conditional(books_raw, MIN_BOOKS_EVIDENCE)
    subs = conditional(subs_raw, MIN_SUBS_EVIDENCE)
    books_total = {word: sum(row.values()) for word, row in books_raw.items()}
    subs_total = {word: sum(row.values()) for word, row in subs_raw.items()}
    books_scale = max(books_total.values()) if books_total else 1
    subs_scale = max(subs_total.values()) if subs_total else 1

    rows: list[tuple[float, str, list[tuple[str, int]]]] = []
    for previous in set(books) | set(subs):
        if previous not in known:
            continue
        b = books.get(previous)
        s = subs.get(previous)
        if b and s:
            weights = ((b, BOOKS_WEIGHT), (s, SUBS_WEIGHT))
        else:
            weights = ((b or s, 1.0),)
        mixed: dict[str, float] = defaultdict(float)
        for row, weight in weights:
            for word, probability in row.items():
                mixed[word] += weight * probability
        # Evidence on a 0..~3 scale: log-ish share of the most frequent previous word.
        evidence = 0.0
        if previous in books_total:
            evidence += 3.0 * (books_total[previous] / books_scale) ** 0.25
        if previous in subs_total:
            evidence += 3.0 * (subs_total[previous] / subs_scale) ** 0.25
        evidence /= len(weights) if len(weights) == 2 else 1.0
        kept = sorted(
            (
                (word, p)
                for word, p in mixed.items()
                if p >= (MIN_PROBABILITY_DEEP if evidence >= 1.0 else MIN_PROBABILITY) and word in known
            ),
            key=lambda item: (-item[1], item[0]),
        )[: followers_limit(evidence)]
        scaled = [(word, round(p * SCALE)) for word, p in kept if round(p * SCALE) >= 2]
        if scaled:
            rows.append((evidence, previous, scaled))

    rows.sort(key=lambda item: (-item[0], item[1]))
    written = 0
    with open(args.output, "w", encoding="utf-8") as out:
        for _, previous, scaled in rows:
            if written >= args.max_pairs:
                break
            for word, count in scaled:
                out.write(f"{previous}\t{word}\t{count}\n")
                written += 1
    print(f"previous words: {len(rows)}, pairs written: {written}")


if __name__ == "__main__":
    main()
