import os,re,sys,glob,collections,json
root=sys.argv[1]
def parse(path,depth=0,d=None):
    if d is None: d=collections.OrderedDict()
    base=os.path.dirname(path)
    try: txt=open(path,encoding='utf-8',errors='replace').read()
    except Exception as e: d['__err']=str(e); return d
    for line in txt.splitlines():
        s=line.strip()
        m=re.match(r'#reference\s+"([^"]+)"',s)
        if m:
            parse(os.path.normpath(os.path.join(base,m.group(1))),depth+1,d); continue
        s=re.sub(r'//.*','',s)
        if s.startswith('#') or '=' not in s: continue
        k,v=s.split('=',1); k=k.strip(); v=v.strip().strip('"').strip()
        if re.match(r'shader\d+$',k) or k in('textures',) or k in d.get('__texnames',[]):
            v=os.path.normpath(os.path.join(base,v)) if (re.match(r'shader\d+$',k) or k in d.get('__texnames',[])) else v
        if k=='textures': d['__texnames']=[t.strip() for t in v.split(';')]
        d[k]=v
    return d
out={}
for p in sorted(glob.glob(root+'/**/*.slangp',recursive=True)):
    if '/.git/' in p: continue
    d=parse(p)
    n=int(float(d.get('shaders','0') or 0))
    chain=tuple(os.path.relpath(d.get('shader%d'%i,'?'),root) for i in range(n))
    out[os.path.relpath(p,root)]=dict(n=n,chain=chain,tex={t:os.path.relpath(d.get(t,'?'),root) for t in d.get('__texnames',[])},err=d.get('__err'),nkeys=len(d),
      scale1=d.get('scale1'),scale_x1=d.get('scale_x1'),scale_y1=d.get('scale_y1'))
json.dump(out,open('/home/claude/kscripts/presets.json','w'),indent=1)
c=collections.Counter((v['n'],v['chain']) for v in out.values())
for (n,ch),k in c.most_common(): print(k,n,ch[:3],'...',ch[-1:] if ch else '')
print('errs',[k for k,v in out.items() if v['err']])
