"""web/handler.py by subject: class H from six modules. handler_split.py <repo>
Only whole methods and unbroken runs of do_GET's and do_POST's own statements move, so every address is still tried in
the same order; at the end the pieces are put together again and compared with the original."""
import ast, copy, re, sys
W = sys.argv[1] + "/server/tubehaus/web/"
src = open(W + "handler.py", encoding="utf8").read(); L = src.split("\n"); tree = ast.parse(src)
cls = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "H")
meth = {n.name: n for n in cls.body if isinstance(n, ast.FunctionDef)}
def span(nodes, first):               # a node with the comments above it
    a = first
    return "\n".join(L[a:nodes[-1].end_lineno])
def text_of(body, i, start):          # lines of body[i], from the end of what stands before it
    return "\n".join(L[(body[i - 1].end_lineno if i else start):body[i].end_lineno]).strip("\n")

FILES = {
 "request": ("Request", "Reading a request and sending an answer: what every address uses.",
   "handle_one_request send_file_range send_page send do_OPTIONS qs client_ip secure send_cookie picture end_headers do_HEAD log_message".split()),
 "access": ("Access", "Who asks, and whether they may: accounts, passwords, other sites, limits.",
   "basic_guard needs_sign_in top_page cross_site over_limit admin_password cookie_value cookie_user _session_user basic_user ask_sign_in".split()),
 "account_routes": ("AccountRoutes", "The addresses for signing in, accounts and the server's settings.", ["app_page"]),
 "library_routes": ("LibraryRoutes", "The addresses for the library, Home, Shorts, music, casting and saved videos.", []),
 "media_routes": ("MediaRoutes", "The addresses for videos, live streams, subtitles, pictures and YouTube's data.", ["link_preview", "captions_clean", "image", "videos_api"]),
 "stream_out": ("StreamOut", "A video's bytes on their way to the player, and downloads.", ["_pipe_resume", "stream", "sabr_stream", "download"]),
 "live_out": ("LiveOut", "DASH and HLS lists, and live streams.", ["dash", "hls", "sabr_live", "live"]),
}
moved = [m for _, _, ms in FILES.values() for m in ms]
assert sorted(moved + ["do_GET", "do_POST"]) == sorted(meth), set(meth) ^ set(moved + ["do_GET", "do_POST"])
def at(body, needle, after=0):        # the one top-level statement whose first line holds this
    hit = [i for i, n in enumerate(body) if i >= after and needle in L[n.lineno - 1]]
    assert hit, needle
    return hit[0]
G, P = meth["do_GET"].body, meth["do_POST"].body
RUNS = {      # name: (file, arguments, statements from, up to, what they are)
 "do_GET": [
  ("get_sign_in", "account_routes", "p", at(G, 'p.endswith("/api/p/auth/check")'), at(G, 'if p == "/watch"'), "before the check for other sites: pages a browser is sent to while it signs in"),
  ("get_account", "account_routes", "p", at(G, 'auth/app/poll'), at(G, "if self.over_limit(p)"), "the account and the server's settings"),
  ("get_library", "library_routes", "p", at(G, '"/yt/feed"') , at(G, 'if "/hls/" in p'), "everything under /yt/"),
  ("get_media", "media_routes", "p", at(G, 'if "/hls/" in p'), at(G, 'self.send(404, {"error": "not found"})'), "streams, subtitles, pictures and data"),
 ],
 "do_POST": [
  ("post_account", "account_routes", "p, body, body_bytes", at(P, "/api/p/server/setup"), at(P, "if self.over_limit(p)"), "signing in, accounts and the server's settings"),
  ("post_library", "library_routes", "p, body", at(P, '"/yt/export"'), at(P, 'self.send(404, {"error": "not found"})'), "everything under /yt/"),
 ]}
out = {f: [] for f in FILES}; keep = {}
order = [n.name for n in cls.body if isinstance(n, ast.FunctionDef)]
prev = {}
for a, b in zip(cls.body, cls.body[1:]): prev[id(b)] = a.end_lineno
for f, (_, _, ms) in FILES.items():
    for m in order:
        if m in ms: out[f].append("\n".join(L[prev[id(meth[m])]:meth[m].end_lineno]).strip("\n"))
for fn, runs in RUNS.items():
    body = meth[fn].body; lines = []; i = 0; cut = {r[3]: r for r in runs}
    while i < len(body):
        if i in cut:
            name, f, args, a, b, what = cut[i]
            stored = {n.id for s in body[a:b] for n in ast.walk(s) if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Store)}
            used = {n.id for s in body[b:] for n in ast.walk(s) if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Load)}
            need = {n.id for s in body[:a] for n in ast.walk(s) if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Store)} & {n.id for s in body[a:b] for n in ast.walk(s) if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Load)}
            for x in need - set(args.split(", ")):     # fine only where each statement sets it itself before reading it
                for s in body[a:b]:
                    ld = [n.lineno for n in ast.walk(s) if isinstance(n, ast.Name) and n.id == x and isinstance(n.ctx, ast.Load)]
                    st = [n.lineno for n in ast.walk(s) if isinstance(n, ast.Name) and n.id == x and isinstance(n.ctx, ast.Store)]
                    assert not ld or (st and min(st) <= min(ld)), (name, x, ld)
            redone = {n.id for s in body[b:] for n in ast.walk(s) if isinstance(n, ast.Name) and isinstance(n.ctx, ast.Store)}
            assert not (stored & set(args.split(", "))) and not ((stored & used) - redone), (name, stored & used)
            out[f].append(f'    def {name}(self, {args}):\n        """{what}; NEXT when it is none of these"""\n' + "\n".join(text_of(body, k, meth[fn].lineno) for k in range(a, b)) + "\n        return NEXT")
            lines.append(f"        if self.{name}({args}) is not NEXT:\n            return")
            i = b
        else:
            lines.append(text_of(body, i, meth[fn].lineno)); i += 1
    keep[fn] = L[meth[fn].lineno - 1] + "\n" + "\n".join(lines)
# imports: each module takes the ones it uses, spelled as handler.py had them
IMP = [n for n in tree.body if isinstance(n, (ast.Import, ast.ImportFrom))]
def head(code, extra=()):
    t = ast.parse(code); used = {n.id for n in ast.walk(t) if isinstance(n, ast.Name)}; std, own = [], []
    for n in IMP:
        if isinstance(n, ast.Import):
            for a in n.names:
                if a.name.split(".")[0] in used and (a.name.count(".") == 0 or a.name in code): std.append("import " + a.name)
        else:
            names = [a.name for a in n.names if a.name in used]
            if not names: continue
            mod = "." * n.level + (n.module or ""); line = f"from {mod} import " + ", ".join(names)
            if len(line) > 120:
                line, cur = f"from {mod} import (", "   "
                for x in names:
                    if len(cur) + len(x) + 2 > 118: line += "\n" + cur; cur = "   "
                    cur += " " + x + ","
                line += "\n" + cur.rstrip(",") + "\n)"
            (own if n.level else std).append(line)
    return "\n".join(std) + ("\n" if std else "") + ("\n" + "\n".join(own + list(extra)) + "\n" if own or extra else "")
for f, (c, doc, _) in FILES.items():
    body = f'class {c}:\n    """{doc}"""\n\n' + "\n\n".join(out[f]) + "\n"
    body = body.replace("H.ask_sign_in(self)", "Access.ask_sign_in(self)").replace("BaseHTTPRequestHandler.handle_one_request(self)", "super().handle_one_request()")
    ex = ["from .request import NEXT"] if "return NEXT" in body else []
    top = f'"""{doc}"""\n' + head(body, ex)
    if f == "request": top += "\nNEXT = object()     # a group of addresses says with this: not one of mine, try the next group\n"
    open(W + f + ".py", "w", encoding="utf8", newline="\n").write(top + "\n\n" + body)
attrs = "\n".join(L[cls.lineno:next(n for n in cls.body if isinstance(n, ast.FunctionDef)).lineno - 1]).strip("\n")
rest = "\n".join(L[cls.end_lineno:]).strip("\n") + "\n"
names = ", ".join(c for c, _, _ in FILES.values())
new = f"class H({names}, BaseHTTPRequestHandler):\n" + attrs + "\n\n" + keep["do_GET"] + "\n\n" + keep["do_POST"] + "\n\n\n" + rest
mixin = [f"from .{f} import {'NEXT, ' if f == 'request' else ''}{c}" for f, (c, _, _) in sorted(FILES.items())]
open(W + "handler.py", "w", encoding="utf8", newline="\n").write('"""Every request arrives here, and goes to the group of addresses it belongs to."""\n' + head(new, mixin) + "\n\n" + new)
A = W + "../app.py"; s = open(A, encoding="utf8").read(); old = '    "web.link_preview", "core.workers", "web.handler",\n'
assert old in s
s = s.replace(old, '    "web.link_preview", "core.workers", "web.request", "web.access", "web.account_routes", "web.library_routes",\n    "web.media_routes", "web.stream_out", "web.live_out", "web.handler",\n'); open(A, "w", encoding="utf8", newline="\n").write(s)

# ---- together again: the same class?
got = {}; comments = []
def com(t): return sorted(re.findall(r"#.*", t))
import tokenize, io
def comm(t): return sorted(x.string for x in tokenize.generate_tokens(io.StringIO(t).readline) if x.type == tokenize.COMMENT)
allt = ""
for f in list(FILES) + ["handler"]:
    t = open(W + f + ".py", encoding="utf8").read(); allt += t + "\n"
    for n in ast.parse(t).body:
        if isinstance(n, ast.ClassDef) and n.name != "Server":
            for m in n.body:
                if isinstance(m, ast.FunctionDef): assert m.name not in got, m.name; got[m.name] = m
class Back(ast.NodeTransformer):
    def visit_Call(self, n):
        self.generic_visit(n); u = ast.unparse(n)
        if u == "Access.ask_sign_in(self)": return ast.parse("H.ask_sign_in(self)").body[0].value
        if u == "super().handle_one_request()": return ast.parse("BaseHTTPRequestHandler.handle_one_request(self)").body[0].value
        return n
for fn, runs in RUNS.items():
    full = []
    for s in got[fn].body:
        u = ast.unparse(s); m = re.match(r"if self\.(\w+)\(([\w, ]+)\) is not NEXT:\n    return$", u)
        if m and m[1] in {r[0] for r in runs}:
            inner = got.pop(m[1]).body; assert ast.unparse(inner[-1]) == "return NEXT"; full += inner[1:-1]
        else: full.append(s)
    got[fn].body = full
assert set(got) == set(meth), set(got) ^ set(meth)
for m in meth: assert ast.dump(Back().visit(copy.deepcopy(got[m]))) == ast.dump(meth[m]), "changed: " + m
a, b = comm(src), comm(allt); b.remove("# a group of addresses says with this: not one of mine, try the next group")
assert a == b, set(a) ^ set(b)
import symtable, builtins
for f in list(FILES) + ["handler"]:
    t = open(W + f + ".py", encoding="utf8").read(); top = symtable.symtable(t, f, "exec"); known = set(top.get_identifiers()) | set(dir(builtins)) | {"__file__"}
    def walk(s):
        for x in s.get_symbols():
            if x.is_global() and x.is_referenced(): assert x.get_name() in known, (f, x.get_name())
        for c in s.get_children(): walk(c)
    walk(top); print(f"  web/{f}.py", t.count("\n"))
print("handler split:", len(meth), "methods,", len(a), "comments, all the same")
