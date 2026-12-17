"""Downloads Stitch screens and the design system to .superpowers/sdd/draco-app/stitch (git-ignored).

    python3 scripts/stitch-dl.py        every screen
    python3 scripts/stitch-dl.py 5 10b  only these screens

The key (sticth_key) is read from .env and never printed.
"""
import json,re,subprocess,os,sys,concurrent.futures as c
R=os.path.dirname(os.path.dirname(os.path.abspath(__file__))); O=R+'/.superpowers/sdd/draco-app/stitch'; P='5691860027293433438'
K=re.search(r'^\s*(?:export\s+)?sticth_key\s*=\s*(.*)$',open(R+'/.env').read(),re.M).group(1).strip().strip('"\'')
def call(n,a):
    r=subprocess.run(['curl','-sS','-m','60','-K','-','-H','Content-Type: application/json','-H','Accept: application/json, text/event-stream','-d',json.dumps({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":n,"arguments":a}}),'https://stitch.googleapis.com/mcp'],input=f'header = "X-Goog-Api-Key: {K}"\n',capture_output=True,text=True)
    r=json.loads(r.stdout)['result']
    return r.get('structuredContent') or json.loads(r['content'][0]['text'])
os.makedirs(O,exist_ok=True)
ds=call('list_design_systems',{'projectId':P})
open(O+'/design.md','w').write(ds['designSystems'][0]['designSystem']['theme']['designMd'])
def slug(t):
    n,r=t.split('.',1); m=re.match(r'(\d+)(\w*)',n)
    return f"{int(m[1]):02d}{m[2]}-"+re.sub(r'[^a-z0-9]+','-',r.lower()).strip('-')
def get(x):
    t=x['title']
    for _ in range(3):
        try:
            h=call('download_file',{'name':x['htmlCode']['name']}).get('html') or ''
            if h: open(f'{O}/{slug(t)}.html','w').write(h); return f"ok {len(h):6d} {slug(t)}"
        except Exception as e: err=type(e).__name__
    return f"FAIL {t}"
s=call('list_screens',{'projectId':P})['screens']
if sys.argv[1:]:
    s=[x for x in s if x['title'].split('.',1)[0] in sys.argv[1:]]
    if len(s)!=len(set(sys.argv[1:])): sys.exit('Screen not found in Stitch: '+' '.join(sys.argv[1:]))
with c.ThreadPoolExecutor(4) as p: L=sorted(p.map(get,s))
print('\n'.join(L)); bad=sum(l.startswith('FAIL') for l in L); print(len(s),'screens,',bad,'failed'); sys.exit(bool(bad))
