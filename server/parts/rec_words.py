# TubeHaus server, part "rec_words": loaded by tubehaus_server.py into its one namespace, in order
# ---------- a title's own words, for the recommendations (shorts_rec, home_rec) ----------
import unicodedata

# A title's own words cut exactly as the apps cut them: the same keys either way
REC_STOP = {"shorts", "short", "youtubeshorts", "viral", "fyp", "trending", "video", "youtube", "new", "official"}
# Everyday words that say nothing about a video (the years too, as in the apps)
REC_GENERIC = {
    "the", "and", "for", "with", "you", "your", "this", "that", "from", "are", "was", "how", "what", "why", "who", "when",
    "best", "top", "full", "part", "episode", "ep", "vs", "feat", "ft", "live", "music", "mv", "lyrics", "lyric", "audio",
    "hd", "4k", "1080p", "2024", "2025", "2026", "2027", "day", "time", "first", "last", "most", "ever", "all", "can", "will",
    "about", "just", "out", "not", "but", "one", "two", "my", "me", "we", "our", "his", "her", "they", "it", "is", "in", "on",
    "of", "to", "a", "an", "at", "by", "or", "be", "do", "so", "no", "up", "if", "as",
    "공식", "영상", "라이브", "풀버전", "하이라이트", "모음", "최신", "오늘", "이번", "그리고", "진짜", "너무", "정말", "가장",
    "하는", "있는", "없는", "되는", "하기", "보기", "합니다", "입니다", "ㅋㅋ", "ㅋㅋㅋ", "eng", "sub", "kor",
}
REC_PARTICLES = ("에서", "으로", "까지", "부터", "에게", "한테", "의", "를", "을", "이", "가", "은", "는", "에", "와", "과", "도", "로")


def _rec_runs(s):
    """The runs of letters and digits, as Learn.letterRuns: one Kotlin Char is one UTF-16 unit, so a
    character past U+FFFF is neither and ends a run."""
    out, run = [], []
    for c in s:
        if c <= "\uffff" and unicodedata.category(c) in ("Lu", "Ll", "Lt", "Lm", "Lo", "Nd"):
            run.append(c)
        elif run:
            out.append("".join(run))
            run = []
    if run:
        out.append("".join(run))
    return out


def _rec_word(w):
    """A Korean word without its particle: "아이유의", "아이유를" are "아이유"."""
    if not any("\uac00" <= c <= "\ud7a3" for c in w):
        return w
    p = next((p for p in REC_PARTICLES if len(w) > len(p) + 1 and w.endswith(p)), None)
    return w[:-len(p)] if p else w


def _rec_words(title):
    """A title's own words (its #hashtags are tokens already): lower case, particles and everyday words left out.
    As Learn.words in rec/Recommend.kt on the android-app branch."""
    t = re.sub(r"#[^ \t\n\x0b\f\r#]+", " ", str(title or "").lower())     # (\s in Kotlin is ASCII only)
    ws = (_rec_word(w) for w in _rec_runs(t))
    return list(dict.fromkeys(w for w in ws if len(w) >= 2 and w not in REC_GENERIC and w not in REC_STOP
                              and not all(unicodedata.category(c) == "Nd" for c in w)))[:12]
