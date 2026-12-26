"""server/parts (one namespace) -> server/tubehaus (real modules with imports). Run with Python 3.14 (positions in f-strings)."""
import ast, builtins, collections, os, re, shutil, subprocess, sys, textwrap
ROOT = sys.argv[1]; SRC = ROOT + "/server/parts/"; OUT = ROOT + "/server/tubehaus/"
main = open(ROOT + "/server/tubehaus_server.py", encoding="utf8").read()
PARTS = [e.value for n in ast.parse(main).body if isinstance(n, ast.Assign) and getattr(n.targets[0], "id", "") == "PARTS" for e in n.value.elts]
from layout import WHERE, DOC
assert set(WHERE) == set(PARTS) == set(DOC), set(PARTS) ^ set(WHERE)
rank = {p: i for i, p in enumerate(PARTS)}
text = {p: open(SRC + p + ".py", encoding="utf8").read().replace("\r\n", "\n") for p in PARTS}

def sub(p, a, b):
    assert text[p].count(a) == 1, (p, text[p].count(a), a); text[p] = text[p].replace(a, b)
# the two functions a later part put its own version over: the first ones get the name they had there
sub("hls", "\ndef _video_json(vid):", "\ndef _video_json_whole(vid):")
sub("hls", "\ndef _companion_url(url):", "\ndef _companion_url_plain(url):")
sub("workers", "_companion_url_plain = _companion_url\n\n\n", "")
sub("workers", "_video_json_whole = _video_json\n\n\n", "")
sub("engine_video", 'os.path.join(os.path.dirname(os.path.abspath(__file__)), "sabr")', 'os.path.join(SERVER_DIR, "sabr")')
sub("engine_tv", 'os.path.join(os.path.dirname(os.path.abspath(__file__)), "ejs")', 'os.path.join(SERVER_DIR, "ejs")')
m = re.search(r"\nfrom http\.server import [^\n]*\n", text["base"])
text["base"] = text["base"][:m.end()] + "\nSERVER_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))      # server/, with sabr/ and ejs/\n" + text["base"][m.end():]
PRIVATE = {"_gv_lk"}        # two parts' own locks, for their own tables

# ---- the plain imports at the top of the parts: each module gets the ones it uses
STD = {}
def strip_imports(p):
    t = ast.parse(text[p]); lines = text[p].split("\n"); drop = set()
    for n in t.body:
        if isinstance(n, ast.Import):
            for a in n.names:
                k = a.asname or a.name.split(".")[0]
                STD.setdefault(k, set()).add(f"import {a.name}" + (f" as {a.asname}" if a.asname else ""))
        elif isinstance(n, ast.ImportFrom):
            for a in n.names: STD.setdefault(a.asname or a.name, set()).add((n.module, a.name))
        else: continue
        assert n.lineno == n.end_lineno and not lines[n.lineno - 1][n.end_col_offset:].strip(), (p, lines[n.lineno - 1])
        drop.add(n.lineno - 1)
    text[p] = "\n".join(l for i, l in enumerate(lines) if i not in drop)
for p in PARTS: strip_imports(p)

# ---- scopes: which names are the module's
class Scope:
    def __init__(self, node, parent, kind): self.node, self.parent, self.kind = node, parent, kind; self.local, self.glob, self.nonl = set(), set(), set()
def analyse(tree):
    """[(Name node or (Global stmt), innermost function/None)] of every use of a module-level name"""
    uses, module = [], Scope(tree, None, "module")
    FN = (ast.FunctionDef, ast.AsyncFunctionDef, ast.Lambda); COMP = (ast.ListComp, ast.SetComp, ast.DictComp, ast.GeneratorExp)
    scopes = []
    def collect(n, s):
        """names bound in s"""
        if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)): s.local.add(n.name); [collect(d, s) for d in outer(n)]; return
        if isinstance(n, ast.Lambda): [collect(d, s) for d in outer(n)]; return
        if isinstance(n, COMP):
            collect(n.generators[0].iter, s)
            for x in ast.walk(n):
                if isinstance(x, ast.NamedExpr): s.local.add(x.target.id)
            return
        if isinstance(n, ast.Name) and isinstance(n.ctx, (ast.Store, ast.Del)): s.local.add(n.id)
        if isinstance(n, ast.Global): s.glob.update(n.names)
        if isinstance(n, ast.Nonlocal): s.nonl.update(n.names)
        if isinstance(n, (ast.Import, ast.ImportFrom)): s.local.update((a.asname or a.name).split(".")[0] for a in n.names)
        if isinstance(n, ast.ExceptHandler) and n.name: s.local.add(n.name)
        assert not isinstance(n, ast.Match), "match"
        for c in ast.iter_child_nodes(n): collect(c, s)
    def outer(n):
        o = list(getattr(n, "decorator_list", []))
        if isinstance(n, ast.ClassDef): return o + n.bases + [k.value for k in n.keywords]
        a = n.args
        o += a.defaults + [d for d in a.kw_defaults if d]
        o += [x.annotation for x in a.args + a.kwonlyargs + a.posonlyargs + [a.vararg, a.kwarg] if x is not None and x.annotation]
        if getattr(n, "returns", None): o.append(n.returns)
        return o
    def is_global(name, s):
        first = True
        while s.kind != "module":
            if name in s.glob: return True
            if name in s.nonl: s = s.parent; first = False; continue
            if name in s.local and (first or s.kind != "class"): return False
            s = s.parent; first = False
        return True
    def visit(n, s, fn):
        if isinstance(n, FN) or isinstance(n, ast.ClassDef):
            for d in outer(n): visit(d, s, fn)
            k = Scope(n, s, "class" if isinstance(n, ast.ClassDef) else "fn"); scopes.append(k)
            body = n.body if isinstance(n.body, list) else [n.body]
            if not isinstance(n, ast.ClassDef):
                a = n.args; k.local.update(x.arg for x in a.args + a.kwonlyargs + a.posonlyargs + [a.vararg, a.kwarg] if x is not None)
            for b in body: collect(b, k)
            for b in body: visit(b, k, n if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)) else fn)
            return
        if isinstance(n, COMP):
            visit(n.generators[0].iter, s, fn)
            k = Scope(n, s, "comp"); scopes.append(k)
            for g in n.generators:
                for x in ast.walk(g.target):
                    if isinstance(x, ast.Name): k.local.add(x.id)
            for i, g in enumerate(n.generators):
                visit(g.target, k, fn)
                if i: visit(g.iter, k, fn)
                for c in g.ifs: visit(c, k, fn)
            for e in ([n.key, n.value] if isinstance(n, ast.DictComp) else [n.elt]): visit(e, k, fn)
            return
        if isinstance(n, ast.Name) and is_global(n.id, s): uses.append((n, fn, s))
        if isinstance(n, ast.Global): uses.append((n, fn, s))
        for c in ast.iter_child_nodes(n): visit(c, s, fn)
    collect(ast.Module(tree.body, []), module)
    for b in tree.body: visit(b, module, None)
    return uses, module, scopes

A = {p: analyse(ast.parse(text[p])) for p in PARTS}
owner, rebound, dup = {}, set(), []
for p in PARTS:
    uses, mod, _ = A[p]
    for n in mod.local:
        if n in PRIVATE: continue
        if n in owner: dup.append((n, owner[n], p))
        owner.setdefault(n, p)
assert not dup, dup
for p in PARTS:
    for n, fn, s in A[p][0]:
        if isinstance(n, ast.Global):
            for x in n.names: rebound.add(x); owner.setdefault(x, p)
# (a module-level name also set again at module level by its own part is complete before anyone imports it)
print("module-level names:", len(owner), " set again while running:", len(rebound))

def path_of(p): return WHERE[p]                      # "youtube/video"
def rel(p, q):
    """(from-module text for names of q, for q itself) as seen from p"""
    a, b = path_of(p).split("/"), path_of(q).split("/")
    if a[0] == b[0]: return "." + b[1], "."
    return ".." + b[0] + "." + b[1], ".." + b[0]
def wrap(head, names, ind=""):
    one = f"{ind}{head} import {', '.join(names)}"
    if len(one) <= 120: return [one]
    body = textwrap.wrap(", ".join(names), 116 - len(ind), break_long_words=False)
    return [f"{ind}{head} import ("] + [f"{ind}    {l}" for l in body] + [f"{ind})"]

report = collections.Counter(); written = {}; QUAL = []
for p in PARTS:
    uses, mod, scopes = A[p]
    raw = text[p].encode().split(b"\n"); edits = []
    std, top, late, topmods, latemods = set(), collections.defaultdict(set), {}, set(), {}
    own = {n for n, q in owner.items() if q == p} | (PRIVATE & mod.local)
    for n, fn, s in uses:
        if isinstance(n, ast.Global):
            keep = [x for x in n.names if x in own]
            if keep != n.names:
                ln = raw[n.lineno - 1]
                edits.append((n.lineno - 1, n.col_offset, n.end_col_offset, ("global " + ", ".join(keep)).encode() if keep else None))
                assert keep or not ln[n.end_col_offset:].strip(b" "), ln
                report["global statements changed"] += 1
            continue
        x = n.id
        if x in own: continue
        if x in owner:
            q = owner[x]
            # (a later part's name in a lambda is looked up when that runs, maybe on another thread: through its module)
            k, lam = s, False
            while k.kind != "module" and k.node is not fn: lam |= isinstance(k.node, ast.Lambda); k = k.parent
            if x in rebound or (lam and rank[q] > rank[p]):
                base = path_of(q).split("/")[1]
                edits.append((n.lineno - 1, n.col_offset, n.col_offset, (base + ".").encode()))
                k = s
                while k.kind != "module":
                    assert base not in k.local, (p, x, base, n.lineno, "local of the same name")
                    k = k.parent
                assert base not in own, (p, base)
                report["qualified"] += 1; QUAL.append(x)
                if rank[q] < rank[p]: topmods.add(q)
                else: assert fn, (p, x); latemods.setdefault(fn, set()).add(q)
            elif rank[q] < rank[p]: top[q].add(x); assert isinstance(n.ctx, ast.Load), (p, x)
            else:
                assert fn, (p, x, n.lineno, "a later part's name at module level")
                late.setdefault(fn, collections.defaultdict(set))[q].add(x)
        elif x in STD: std.add(x)
        elif x != "__file__" and not hasattr(builtins, x): raise SystemExit(f"{p}:{n.lineno} unknown {x}")
    # each function brings in what it uses itself, an inner one too: read when it runs, as it was with one namespace
    inserts = {}
    for fn in {*late, *latemods}:
        ls = []
        body = fn.body; first = body[0]
        if isinstance(first, ast.Expr) and isinstance(first.value, ast.Constant) and isinstance(first.value.value, str) and len(body) > 1: first = body[1]
        at = min([first.lineno] + [d.lineno for d in getattr(first, "decorator_list", [])]) - 1
        ind = " " * (len(raw[at]) - len(raw[at].lstrip()))
        assert first.lineno != fn.lineno, (p, fn.name, "one line")
        for q in sorted(latemods.get(fn, set()), key=rank.get): ls += [f"{ind}from {rel(p, q)[1]} import {path_of(q).split('/')[1]}"]
        for q, xs in sorted(late.get(fn, {}).items(), key=lambda t: rank[t[0]]):
            ls += wrap("from " + rel(p, q)[0], sorted(xs), ind); report["imports inside a function"] += 1
        while raw[at - 1].strip().startswith(b"#"): at -= 1
        if ls: inserts.setdefault(at, []).extend(ls)
    for ln, a, b, new in sorted(edits, key=lambda e: (e[0], e[1]), reverse=True):
        l = raw[ln]
        if new is None: raw[ln] = None if not l[:a].strip() else l[:a] + b"pass" + l[b:]
        else: raw[ln] = l[:a] + new + l[b:]
    out = []
    for i, l in enumerate(raw):
        out += [x.encode() for x in inserts.get(i, [])]
        if l is not None: out.append(l)
    body = b"\n".join(out).decode()
    first, rest = body.split("\n", 1)
    assert first.startswith("# TubeHaus server, part "), (p, first)
    plain = sorted({i for k in std for i in STD[k] if isinstance(i, str)})
    frm = collections.defaultdict(set)
    for k in std:
        for i in STD[k]:
            if not isinstance(i, str): frm[i[0]].add(i[1])
    # "import urllib.request" and friends bind the same name: the submodules used here
    keep = []
    for i in plain:
        mname = i[7:].split(" as ")[0]
        if "." in mname and " as " not in i and not re.search(r"\b" + re.escape(mname) + r"\b", rest): continue
        keep.append(i)
    names = {k for k in std if any(isinstance(i, str) for i in STD[k])}
    bound = {(i.split(" as ")[1] if " as " in i else i[7:].split(".")[0]) for i in keep}
    assert names <= bound, (p, names - bound)
    head = ['"""' + DOC[p] + '"""'] + keep + [f"from {k} import {', '.join(sorted(v))}" for k, v in sorted(frm.items())]
    mine = []
    mods = collections.defaultdict(set)
    for q in topmods: mods[rel(p, q)[1]].add(path_of(q).split("/")[1])
    for k, v in sorted(mods.items()): mine += wrap("from " + k, sorted(v))
    for q in sorted(top, key=rank.get): mine += wrap("from " + rel(p, q)[0], sorted(top[q]))
    if mine: head += [""] * bool(len(head) > 1) + mine
    gap = "\n\n" if rest.lstrip("\n").startswith("#") or not rest.lstrip("\n").startswith(("def ", "class ", "@")) else "\n\n\n"
    written[p] = "\n".join(head) + gap + rest.lstrip("\n").rstrip("\n") + "\n"
shutil.rmtree(OUT, ignore_errors=True); os.makedirs(OUT)
for p, s in written.items():
    f = OUT + path_of(p) + ".py"; os.makedirs(os.path.dirname(f), exist_ok=True); open(f, "w", encoding="utf8", newline="\n").write(s)
from layout import PACKAGES
for d, doc in PACKAGES.items(): open(OUT + d + "/__init__.py", "w", encoding="utf8", newline="\n").write(f'"""{doc}"""\n')
import json; json.dump(sorted(set(QUAL)), open("qualified.json", "w"))
print(dict(report)); print("rebound:", sorted(rebound))
