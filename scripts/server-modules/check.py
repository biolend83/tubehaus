"""Nothing lost: every definition, statement and comment of server/parts is in server/tubehaus, the same but for the
module names put in front, and every name used there is found. Exit 1 otherwise. python3.14 check.py <old parts dir> <repo>"""
import ast, builtins, collections, importlib.util, io, re, symtable, sys, tokenize, os
OLD, ROOT = sys.argv[1].rstrip("/") + "/", sys.argv[2]; NEW = ROOT + "/server/tubehaus/"
from layout import WHERE
bad = []; n = collections.Counter(); every = {}
def norm(node, mods, late):
    class T(ast.NodeTransformer):
        def visit_Attribute(self, x):
            self.generic_visit(x)
            if isinstance(x.value, ast.Name) and x.value.id in mods and x.attr in QUAL: return ast.Name(x.attr, x.ctx)
            return x
        def visit_ImportFrom(self, x):
            return None if x.level else x
        def visit_Global(self, x):
            return None if set(x.names) <= {"_CFG"} else ast.Global([y for y in x.names if y != "_CFG"])
    t = T().visit(node); return ast.dump(t)
REB = set()
for p in WHERE:
    for x in ast.walk(ast.parse(open(OLD + p + ".py", encoding="utf8").read())):
        if isinstance(x, ast.Global): REB |= set(x.names)
import json; QUAL = set(json.load(open("qualified.json"))) | REB
MODS = {w.split("/")[1] for w in WHERE.values()}
def stmts(t): return [x for x in t.body if not isinstance(x, (ast.Import, ast.ImportFrom)) and not (isinstance(x, ast.Expr) and isinstance(x.value, ast.Constant))]
def name(x): return getattr(x, "name", "") or ast.unparse(x)[:60]
def comments(s): return [t.string for t in tokenize.generate_tokens(io.StringIO(s).readline) if t.type == tokenize.COMMENT]
RENAMED = {("hls", "_video_json"): "_video_json_whole", ("hls", "_companion_url"): "_companion_url_plain"}
GONE = {("workers", "_companion_url_plain = _companion_url"), ("workers", "_video_json_whole = _video_json")}
for p, w in WHERE.items():
    a, b = open(OLD + p + ".py", encoding="utf8").read(), open(NEW + w + ".py", encoding="utf8").read()
    A, B = stmts(ast.parse(a)), stmts(ast.parse(b))
    if p == "base":
        assert ast.unparse(B[0]).startswith("SERVER_DIR = "); B = B[1:]
    A = [x for x in A if (p, ast.unparse(x)) not in GONE]
    if len(A) != len(B): bad.append((p, "statements", len(A), len(B)))
    for x, y in zip(A, B):
        n["statements"] += 1; n["functions"] += sum(isinstance(k, (ast.FunctionDef, ast.AsyncFunctionDef)) for k in ast.walk(x))
        if (p, name(x)) in RENAMED: x.name = RENAMED[p, name(x)]; n["renamed"] += 1
        dx, dy = norm(x, set(), 0), norm(y, MODS, 0)
        if dx != dy:
            if "__file__" in ast.unparse(x) and "SERVER_DIR" in ast.unparse(y): n["path"] += 1; continue
            bad.append((p, "differs", name(x)))
    ca, cb = comments(a)[1:], comments(b)
    if p == "base": cb = [c for c in cb if not c.startswith("# server/, with sabr/")]
    if sorted(ca) != sorted(cb): bad.append((p, "comments", list((collections.Counter(ca) - collections.Counter(cb)).items())[:3], list((collections.Counter(cb) - collections.Counter(ca)).items())[:3]))
    n["comments"] += len(ca); n["lines"] += len(a.splitlines())
# every global name a module uses is there once it is loaded; every module.name too
sys.path.insert(0, ROOT + "/server"); import tempfile
os.environ.update(HT_STATE=tempfile.mkdtemp(), HT_YT_PROXY="", HT_WARP_ROTATE="0")
import importlib
mods = {w: importlib.import_module("tubehaus." + w.replace("/", ".")) for w in WHERE.values()}
for w, m in mods.items():
    s = open(NEW + w + ".py", encoding="utf8").read()
    bound = {x.id for x in ast.walk(ast.parse(s)) if isinstance(x, ast.Name) and isinstance(x.ctx, ast.Store)}   # (in a comprehension, or on Linux only)
    def walk(t):
        for y in t.get_symbols():
            if y.get_name() not in bound and (t.get_type() == "module" or y.is_global()) and y.is_referenced() and not hasattr(m, y.get_name()) and not hasattr(builtins, y.get_name()):
                bad.append((w, "unknown name", y.get_name(), t.get_name()))
            n["names looked up"] += 1
        for c in t.get_children(): walk(c)
    walk(symtable.symtable(s, w, "exec"))
    pkg = m.__name__.rpartition(".")[0]
    for x in ast.walk(ast.parse(s)):
        if isinstance(x, ast.ImportFrom) and x.level:
            src = importlib.import_module("." * x.level + (x.module or ""), pkg)
            for y in x.names:
                n["imports checked"] += 1
                if not hasattr(src, y.name): bad.append((w, "import", x.module, y.name))
                if y.name in REB: bad.append((w, "a copy of a name that changes", y.name))
        if isinstance(x, ast.Attribute) and isinstance(x.value, ast.Name) and x.value.id in MODS and type(getattr(m, x.value.id, None)).__name__ == "module":
            if not hasattr(getattr(m, x.value.id), x.attr): bad.append((w, "attribute", x.value.id, x.attr))
print(dict(n)); print("PROBLEMS" if bad else "nothing missing", *bad, sep="\n  "); sys.stdout.flush(); os._exit(bool(bad))
