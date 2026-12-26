import sys, re
ROOT=sys.argv[1]; f=ROOT+"/server/tubehaus_server.py"; s=open(f,encoding="utf8").read().replace("\r\n","\n")
i=s.index("import os as _os"); j=s.index('if __name__ == "__main__":'); body=s[j:].split("\n",1)[1]
import ast; from layout import WHERE
parts=[e.value for n in ast.parse(s).body if isinstance(n,ast.Assign) and getattr(n.targets[0],"id","")=="PARTS" for e in n.value.elts]
import collections, textwrap
open(f,"w",encoding="utf8",newline="\n").write(s[:i]+'''from tubehaus.app import main

if __name__ == "__main__":
    main()
''')
names=[WHERE[p] for p in parts]
used={"setup_init":"accounts.server_settings"}
owner={}
for w in names:
    for n in ast.parse(open(ROOT+"/server/tubehaus/"+w+".py",encoding="utf8").read()).body:
        if isinstance(n,(ast.FunctionDef,ast.ClassDef)): owner[n.name]=w
        elif isinstance(n,ast.Assign):
            for t in ast.walk(n):
                if isinstance(t,ast.Name) and isinstance(t.ctx,ast.Store): owner[t.id]=w
need=collections.defaultdict(set)
body=body.replace("    import sys\n","")
for x in ast.walk(ast.parse(textwrap.dedent(body))):
    if isinstance(x,ast.Name) and x.id in owner and owner[x.id].split("/")[1]!=x.id: need[owner[x.id]].add(x.id)
    elif isinstance(x,ast.Name) and x.id in owner: need[owner[x.id]].add(x.id)
imp="\n".join(f"from .{w.replace('/','.')} import {', '.join(sorted(v))}" for w,v in sorted(need.items(),key=lambda t:names.index(t[0])))
mods=textwrap.fill(", ".join(f'"{w.replace("/",".")}"' for w in names),112,initial_indent="    ",subsequent_indent="    ")
open(ROOT+"/server/tubehaus/app.py","w",encoding="utf8",newline="\n").write(f'''"""Starting the server: the loops that run beside it, then the requests."""
import os
import sys
import threading

{imp}

# every module of the server, each after the ones its top imports from. (A module that needs a later one imports it
# inside the function that does.) The tests read this list
MODULES = (
{mods},
)


def main():
{body.rstrip()}
''')
