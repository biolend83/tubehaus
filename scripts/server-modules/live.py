"""the old and the new server side by side: the same requests, the same kind of answers"""
import subprocess,sys,os,tempfile,json,urllib.request as u,urllib.error,time,threading,re
def start(root,port,extra={}):
    e={k:v for k,v in os.environ.items() if not k.startswith(("HT_","TUBEHAUS"))}
    e.update(HT_PORT=str(port),HT_STATE=tempfile.mkdtemp(),HT_YT_PROXY="",HT_WARP_ROTATE="0",HT_SABR_PORT=str(port+500),HT_SABR_DIR=tempfile.mkdtemp().replace("\\","/"),PYTHONIOENCODING="utf8",**extra)
    log=open(f"log{port}.txt","w",encoding="utf8"); return subprocess.Popen([sys.executable,"-u",root+"/server/tubehaus_server.py"],env=e,stdout=log,stderr=subprocess.STDOUT)
def ask(port,m,path,body=None,h={}):
    r=u.Request(f"http://127.0.0.1:{port}{path}",data=None if body is None else json.dumps(body).encode(),method=m,headers={"Content-Type":"application/json",**h})
    try: a=u.urlopen(r,timeout=40)
    except urllib.error.HTTPError as x: a=x
    except Exception as x: return ("ERR "+type(x).__name__,"",b"",{})
    return (a.status,a.headers.get("Content-Type",""),a.read(400000),a.headers)
def shape(x,d=0):
    if isinstance(x,dict): return {re.sub(r"^HP[0-9a-f]{16}$","HP#",k):shape(v,d+1) for k,v in sorted(x.items())} if d<3 else "dict"
    if isinstance(x,list): return [shape(x[0],d+1)] if x else []
    return type(x).__name__
V="jNQXAC9IVRw"; C="UC4QobU6STFB0P71PMvOGN5A"
G=["/api/p/health","/api/p/auth/me","/api/v1/videos/"+V,"/api/v1/search?q=me+at+the+zoo","/api/v1/channels/"+C,"/api/v1/channels/"+C+"/videos","/api/v1/comments/"+V,"/api/v1/playlists/PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI",
 "/api/p/yt/topic?t=music","/api/p/yt/heat?v="+V,"/api/p/yt/lib","/api/p/yt/hist","/api/p/yt/feed","/api/p/yt/mstate","/api/p/yt/music/search?q=iu","/api/p/yt/export?format=opml","/api/p/yt/export?format=tubehaus",
 "/api/p/yt/shorts/next","/api/p/yt/home","/api/p/yt/saved","/api/p/server","/api/p/yt/cast/devices","/api/manifest/dash/id/"+V,"/api/p/hls/"+V+".m3u8","/api/p/yt/thumb/"+V,"/vi/"+V+"/mqdefault.jpg","/watch?v="+V,"/nothing","/api/v1/captions/"+V,"/api/v1/search/suggestions?q=mu","/api/v1/trending"]
P=[("/api/p/yt/sub",{"id":C,"name":"jawed","on":True}),("/api/p/yt/pos",{"id":V,"pos":5,"len":19,"meta":{"id":V,"title":"Me at the zoo"}}),("/api/p/yt/list",{"list":"wl","id":V,"on":True,"meta":{"id":V,"title":"z"}}),("/api/p/yt/pl/new",{"title":"T"}),
 ("/api/p/yt/mstate",{"k":"likes","item":{"id":V,"title":"S"}}),("/api/p/yt/import",{"text":"Channel Id,Channel Url,Channel Title\nUC"+"b"*22+",x,Dogs\n","name":"a.csv"}),("/api/p/yt/rec",{"on":True}),("/api/p/yt/shorts/sig",{"id":V,"s":1}),("/api/p/yt/party/create",{"id":V,"name":"x"}),("/api/p/yt/cast/send",{"to":"x","cmd":"pause"}),("/api/p/auth/login",{"username":"a","password":"b"}),("/api/p/yt/nope",{})]
O,N=int(sys.argv[3]),int(sys.argv[3])+1
if len(sys.argv)>4: P=[x for x in P if 'rec' not in x[0]]; G=['/api/p/yt/lib','/api/p/yt/export?format=tubehaus','/api/p/health']
ps=[start(sys.argv[1],O),start(sys.argv[2],N)]
try:
    for p in (O,N):
        for _ in range(60):
            if ask(p,"GET","/api/p/health")[0]==200: break
            time.sleep(.5)
    diff=0
    for m,path,body in [("POST",a,b) for a,b in P]+[("GET",g,None) for g in G]:
        r=[None,None]
        def go(i,p): r[i]=ask(p,m,path,body)
        ts=[threading.Thread(target=go,args=x) for x in ((0,O),(1,N))]; [t.start() for t in ts]; [t.join() for t in ts]
        a,b=r; same=a[0]==b[0] and a[1]==b[1]; note=""
        if same and "json" in a[1]:
            try: ja,jb=json.loads(a[2]),json.loads(b[2]); 
            except Exception: ja=jb=None
            if shape(ja)!=shape(jb): same=False; note="shape"
        if not same: diff+=1
        print("same" if same else "DIFF",a[0],b[0],len(a[2]),len(b[2]),m,path[:60],note,"" if same else (a[2][:150],b[2][:150]))
    # the picture and the bytes: a stream through each server
    for p in (O,N):
        d=json.loads(ask(p,"GET","/api/v1/videos/"+V)[2]); f=[x for x in d.get("adaptiveFormats",[]) if "audio" in x.get("type","")][:1]
        if f:
            url=f[0]["url"]; url=re.sub(r"^https?://[^/]+","",url) if "/companion" in url else "/companion/videoplayback?"+url.split("?",1)[1]+"&host="+url.split("/")[2]
            t=ask(p,"GET",url,None,{"Range":"bytes=0-99999"}); print("stream",p,t[0],len(t[2]))
    print("differences:",diff)
finally:
    for p in ps: subprocess.run(["taskkill","/F","/T","/PID",str(p.pid)],capture_output=True)
for p in (O,N):
    s=open(f"log{p}.txt",encoding="utf8").read(); print(p,"Traceback" in s, [l for l in s.splitlines() if re.search(r"Error|Traceback",l)][:6])
