import re,subprocess,sys,os,time,ast
R=sys.argv[1]; os.chdir(R+"/tests"); py=sys.argv[2:] or [sys.executable]
ids=[]
for f in ("test_server","test_doctor_proxy","test_trusted_proxies","test_manifest"):
    t=ast.parse(open(f+".py",encoding="utf8").read())
    for c in t.body:
        if isinstance(c,ast.ClassDef): ids.append((sum(isinstance(m,ast.FunctionDef) and m.name.startswith("test") for m in c.body),f"{f}.{c.name}"))
ids=[x for x in ids if x[0]]; ids.sort(reverse=True); g=[[] for _ in range(4)]; w=[0]*4
for n,i in ids: k=w.index(min(w)); g[k].append(i); w[k]+=n
t=time.time(); ps=[subprocess.Popen(py+["-m","unittest",*x],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding="utf8",errors="replace",env=dict(os.environ,PYTHONIOENCODING="utf8")) for x in g]
for p in ps:
    o=p.communicate()[0]; 
    for b in re.split(r"\n={60,}\n",o)[1:]: print(b[:1300]); print("-----")
    print(re.findall(r"Ran .*|^OK.*|^FAILED.*",o,re.M) or o[-1500:])
print(round(time.time()-t),"s")
