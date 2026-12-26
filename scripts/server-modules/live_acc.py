"""old and new server as an accounts/public server: signing up, in and out, and what others may not do"""
import sys,json,time,re,tempfile,os,subprocess,threading,urllib.request as u,urllib.error
src=open("live.py",encoding="utf8").read(); exec(src[:src.index("V=")])
O,N=41410,41411; old,new=sys.argv[1:3]; bad=0
class NoRedir(u.HTTPRedirectHandler):
    def redirect_request(self,*a): return None
op=u.build_opener(NoRedir)
def ask(p,m,path,body=None,h={}):
    r=u.Request(f"http://127.0.0.1:{p}{path}",data=None if body is None else (body if isinstance(body,bytes) else json.dumps(body).encode()),method=m,headers={"Content-Type":"application/json",**h})
    try: a=op.open(r,timeout=40)
    except urllib.error.HTTPError as x: a=x
    except Exception as x: return "ERR "+type(x).__name__,b"",{}
    return a.status,a.read(300000),a.headers
A={"username":"anna","password":"long-test-pw-1"}; pw="long-test-pw-1"
for mode in ({"HT_ACCOUNTS":"1","HT_PUBLIC_MODE":"1","HT_ADMIN_TOKEN":"tok"*12},{"HT_ACCOUNTS":"1","HT_INVITE_ONLY":"1"},{"HT_ACCOUNTS":"1","HT_GUESTS":"1"}):
    ps=[start(old,O,mode),start(new,N,mode)]; ck={O:"",N:""}; n=0
    try:
        for p in (O,N):
            for _ in range(60):
                if ask(p,"GET","/api/p/health")[0]==200: break
                time.sleep(.5)
        S=[("POST","/api/p/auth/signup",{"username":"a","password":"b"}),("POST","/api/p/auth/signup",A),("POST","/api/p/auth/signup",A),("GET","/api/p/auth/me",None),("GET","/api/p/auth/check",None),("GET","/api/p/auth/signins",None),
           ("POST","/api/p/yt/sub",{"id":"UC"+"x"*22,"name":"n","on":True}),("GET","/api/p/yt/lib",None),("GET","/api/p/server/settings",None),("GET","/api/p/server/users",None),("POST","/api/p/server/invites",{}),("POST","/api/p/server/settings",{"name":"x"}),
           ("GET","/api/p/admin/stats",None),("GET!","/api/p/admin/stats",None),("GET","/watch?v=jNQXAC9IVRw",None),("GET","/shorts/jNQXAC9IVRw",None),("GET","/activate",None),("GET","/api/p/auth/app?c=ABCD",None),("POST","/api/p/auth/app/start",{"name":"tv"}),("GET","/api/p/auth/app/poll?c=NO",None),
           ("POST","/api/p/auth/code/start",{"name":"tv"}),("POST","/api/p/auth/app/allow",b"c=ABCD1234"),("GET","/api/p/yt/dl?job=x",None),("POST","/api/p/yt/dl",{"id":"jNQXAC9IVRw"}),("GET","/latest_version?id=jNQXAC9IVRw&itag=18&title=x",None),("GET","/api/p/yt/saved",None),("GET","/api/p/yt/feed?ch=",None),
           ("POSTX","/api/p/yt/sub",{"id":"UC"+"z"*22,"on":True}),("GETX","/api/p/yt/lib",None),("POST","/api/p/stat/play",{}),("POST","/api/p/auth/password",{"old":"no","password":"another-long-1"}),("POST","/api/p/auth/invite",{"invite":"abc"}),("OPTIONS","/api/p/yt/lib",None),("HEAD","/api/p/health",None),("GET","/api/p/plog?a=b",None),
           ("POST","/api/p/auth/logout",{}),("OUT","/api/p/yt/lib",None),("OUT","/api/v1/search?q=a",None),("OUT","/api/p/auth/check",None),("POST","/api/p/auth/login",{"username":"anna","password":"wrong-wrong"}),("POST","/api/p/auth/login",A),("GET","/api/p/yt/export?format=tubehaus",None),("POST","/api/p/auth/logout",{"all":True}),("GET","/api/p/yt/lib",None),("POST","/api/p/auth/login",A),("POST","/api/p/auth/delete",{"password":pw}),("GET","/api/p/auth/me",None),("POST","/api/p/nope",{}),("BIG","/api/p/yt/sub",None)]
        for m,path,body in S:
            r=[]
            for p in (O,N):
                h={"Cookie":ck[p]} if ck[p] and m!="OUT" else {}
                if m=="GET!": h["X-Admin-Token"]="tok"*12
                if m in("POSTX","GETX"): h.update({"Origin":"https://evil.example","Sec-Fetch-Site":"cross-site"})
                if m=="BIG": h["Content-Length"]="999999999999"
                a=ask(p,{"GET!":"GET","OUT":"GET","POSTX":"POST","GETX":"GET","BIG":"POST"}.get(m,m),path,body if m!="BIG" else b"x",h)
                c=a[2].get("Set-Cookie") if a[2] else None
                if c: ck[p]=c.split(";")[0]
                try: b=shape(json.loads(a[1]))
                except Exception: b=re.sub(rb"[0-9A-Za-z_-]{20,}|\b[A-Z0-9]{4}[- ]?[A-Z0-9]{4}\b|4141\d",b"#",a[1])[:3000]
                r.append((a[0],b,sorted((k,re.sub(r"=[^;]{8,}","=#",v)) for k,v in (a[2].items() if a[2] else ()) if k not in("Date","Content-Length"))))
            n+=1
            if r[0]!=r[1]: bad+=1; print("DIFF",m,path,r[0],r[1])
            else: print(r[0][0],end=" ")
        print("\n",list(mode),n,"requests")
    finally:
        [p.kill() for p in ps]
print("differences:",bad)
