"""Rebuild the offline selection vocabulary from WordNet 3.0 and WordLearning spellings."""
import argparse
import hashlib
import re
import sqlite3
import zipfile
from collections import defaultdict
from pathlib import Path

WORDNET_SHA256 = "cbda5ea6eef7f36a97a43d4a75f85e07fccbb4f23657d27b4ccbc93e2646ab59"
ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
TOKEN = r"[a-z]+(?:['-][a-z]+)*"
TERM = re.compile(rf"{TOKEN}(?: {TOKEN}){{1,5}}")
# Common constructions missing from WordNet's tagged senses.
ADDITIONS = """
a bunch of
a long time ago
a lot of
a pair of
as far as
as if
as long as
as soon as
as well as
at night
at the end of
because of
each other
even if
even though
far away
good morning
in front of
in the middle of
in order to
instead of
next to
on top of
once upon a time
out of
right away
right now
such as
""".strip().splitlines()
PARTICLES = set("about across ahead along apart around aside away back by down in off on out over through together up".split())
EXTRA_VERBS = ("look forward to", "look up to", "look out for", "run out of", "take care of")
# Reviewed surface forms supplement WordNet's exception list, which omits regular inflections.
VERB_FORMS = """
ask asks asked asking
be am is are was were been being
break breaks broke broken breaking
bring brings brought bringing
call calls called calling
carry carries carried carrying
catch catches caught catching
check checks checked checking
come comes came coming
cut cuts cutting
do does did done doing
dress dresses dressed dressing
drop drops dropped dropping
eat eats ate eaten eating
fall falls fell fallen falling
feel feels felt feeling
fill fills filled filling
find finds found finding
get gets got gotten getting
give gives gave given giving
go goes went gone going
grow grows grew grown growing
hang hangs hung hanging
have has had having
head heads headed heading
hold holds held holding
jump jumps jumped jumping
keep keeps kept keeping
kick kicks kicked kicking
knock knocks knocked knocking
lay lays laid laying
leave leaves left leaving
let lets letting
lie lies lay lain lying
listen listens listened listening
live lives lived living
look looks looked looking
make makes made making
move moves moved moving
pass passes passed passing
pay pays paid paying
pick picks picked picking
play plays played playing
point points pointed pointing
pull pulls pulled pulling
push pushes pushed pushing
put puts putting
reach reaches reached reaching
read reads reading
ride rides rode ridden riding
roll rolls rolled rolling
run runs ran running
say says said saying
see sees saw seen seeing
set sets setting
shake shakes shook shaken shaking
show shows showed shown showing
shut shuts shutting
sit sits sat sitting
sleep sleeps slept sleeping
slow slows slowed slowing
speak speaks spoke spoken speaking
stand stands stood standing
start starts started starting
stay stays stayed staying
step steps stepped stepping
stop stops stopped stopping
take takes took taken taking
talk talks talked talking
tell tells told telling
think thinks thought thinking
throw throws threw thrown throwing
try tries tried trying
turn turns turned turning
wait waits waited waiting
wake wakes woke woken waking
walk walks walked walking
watch watches watched watching
wear wears wore worn wearing
work works worked working
write writes wrote written writing
""".strip().splitlines()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wordnet_zip", type=Path)
    parser.add_argument("words_db", type=Path, help="read-only WordLearning words table")
    args = parser.parse_args()
    if hashlib.sha256(args.wordnet_zip.read_bytes()).hexdigest() != WORDNET_SHA256:
        parser.error("Expected the pinned WordNet 3.0 archive")
    terms = set(ADDITIONS)
    verbs = set(EXTRA_VERBS)
    forms = defaultdict(set)
    with zipfile.ZipFile(args.wordnet_zip) as archive:
        for line in archive.read("wordnet/index.sense").decode().splitlines():
            sense, _, _, count = line.split()
            spelling, tag = sense.split("%")
            term = spelling.replace("_", " ")
            parts = term.split()
            phrasal_verb = tag.startswith("2:") and len(parts) == 2 and parts[1] in PARTICLES
            if (int(count) or phrasal_verb) and TERM.fullmatch(term):
                terms.add(term)
                if tag.startswith("2:"):
                    verbs.add(term)
        for line in archive.read("wordnet/verb.exc").decode().splitlines():
            inflected, *lemmas = line.split()
            for lemma in lemmas:
                forms[lemma].add(inflected)
        license_dir = ASSETS / "licenses"
        license_dir.mkdir(exist_ok=True)
        (license_dir / "WordNet-3.0.txt").write_bytes(archive.read("wordnet/LICENSE"))
    for line in VERB_FORMS:
        base, *inflections = line.split()
        forms[base].update(inflections)
    terms.update(verbs)
    with sqlite3.connect(args.words_db.resolve().as_uri() + "?mode=ro", uri=True) as db:
        for spelling, in db.execute("SELECT english FROM words WHERE english LIKE '% %'"):
            terms.add(" ".join(spelling.lower().replace("’", "'").split()))
    for term in verbs:
        head, rest = term.split(" ", 1)
        terms.update(f"{form} {rest}" for form in forms[head])
    valid = sorted(term for term in terms if TERM.fullmatch(term) and len(term) <= 64)
    (ASSETS / "reader-phrases.txt").write_text("\n".join(valid) + "\n", encoding="utf-8")
    print(f"{len(valid)} unique spellings")


if __name__ == "__main__":
    main()
