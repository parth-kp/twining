const {invoke}=__TAURI__.core,{listen}=__TAURI__.event;
const $=i=>document.getElementById(i),c=$('c'),g=c.getContext('2d'),stage=$('stage');
const calm=matchMedia('(prefers-reduced-motion:reduce)').matches;
const END=10,BAR=2,STEP=.25,TAU=Math.PI*2;
const cl=(x,a=0,b=1)=>Math.min(b,Math.max(a,x)),mix=(a,b,k)=>a+(b-a)*k,ease=x=>{x=cl(x);return x*x*(3-2*x)},out=x=>1-(1-cl(x))**3;
const K=(t,k)=>{if(t<=k[0][0])return k[0][1];for(let i=1;i<k.length;i++)if(t<k[i][0])return mix(k[i-1][1],k[i][1],ease((t-k[i-1][0])/(k[i][0]-k[i-1][0])));return k[k.length-1][1]};
const hex=h=>[h>>16,h>>8&255,h&255],rgb=(a,b,k,o=1)=>{a=hex(a);b=hex(b);return`rgba(${a.map((v,i)=>Math.round(mix(v,b[i],k)))},${o})`};

/* ---------- score ---------- */
const hz=m=>440*2**((m-69)/12);
const CH=[[38,45,50,52],[38,45,50,54],[43,50,55,59],[35,47,50,54],[33,45,52,57]];
const SOLO={0:[62,-.7],2:[66,-.7],3:[74,.7],5:[71,.7],6:[64,-.5],7:[73,.5],8:[69,-.3],9:[71,.3],10:[73,0]};
function band(x){
  const master=x.createGain(),comp=x.createDynamicsCompressor(),wet=x.createGain(),dry=x.createGain(),rev=x.createConvolver();
  const n=Math.floor(x.sampleRate*3.2),ir=x.createBuffer(2,n,x.sampleRate);let r=7;const rnd=()=>(r=(r*16807)%2147483647)/1073741823.5-1;
  for(let ch=0;ch<2;ch++){const d=ir.getChannelData(ch);let lp=0;for(let i=0;i<n;i++){const k=i/n;lp+=(rnd()-lp)*(.5-.42*k);d[i]=lp*(1-k)**2.6}}
  rev.buffer=ir;master.gain.value=.8;wet.gain.value=.55;dry.gain.value=.8;comp.threshold.value=-16;comp.ratio.value=3;
  const bus=x.createGain();bus.connect(dry).connect(comp);bus.connect(rev).connect(wet).connect(comp);comp.connect(master).connect(x.destination);
  const nb=x.createBuffer(1,x.sampleRate,x.sampleRate),nd=nb.getChannelData(0);for(let i=0;i<nd.length;i++)nd[i]=rnd();
  const env=(at,a,peak,len)=>{const e=x.createGain();e.gain.setValueAtTime(.0001,at);e.gain.linearRampToValueAtTime(peak,at+a);e.gain.exponentialRampToValueAtTime(.0001,at+len);return e};
  const pan=p=>{const s=x.createStereoPanner();s.pan.value=p;s.connect(bus);return s};
  const osc=(type,f,at,len,to)=>{const o=x.createOscillator();o.type=type;o.frequency.value=f;o.connect(to);o.start(at);o.stop(at+len+.05);return o};
  const B={master,
    pluck(m,p,at,v=.2){const e=env(at,.004,v,2.2),f=x.createBiquadFilter();f.type='lowpass';f.frequency.setValueAtTime(hz(m)*7,at);f.frequency.exponentialRampToValueAtTime(hz(m)*1.4,at+.7);f.connect(e).connect(pan(p));osc('triangle',hz(m),at,2.2,f);const h=env(at,.002,v*.25,.5);h.connect(e);osc('sine',hz(m)*3.01,at,.5,h)},
    pad(ch,at,len,v=.05,cut=700){ch.forEach((m,i)=>{const e=x.createGain();e.gain.setValueAtTime(.0001,at);e.gain.linearRampToValueAtTime(v,at+len*.35);e.gain.linearRampToValueAtTime(.0001,at+len*1.35);const f=x.createBiquadFilter();f.type='lowpass';f.frequency.setValueAtTime(cut*.6,at);f.frequency.linearRampToValueAtTime(cut,at+len*.6);f.connect(e).connect(pan((i-1.5)*.35));for(const d of[-5,5]){osc('sawtooth',hz(m+12),at,len*1.35,f).detune.value=d}if(!i){const s=x.createGain();s.gain.value=1.6;s.connect(e);osc('sine',hz(m),at,len*1.35,s)}})},
    thump(at,v=.5){const e=env(at,.004,v,.38);e.connect(dry);const o=osc('sine',110,at,.4,e);o.frequency.setValueAtTime(110,at);o.frequency.exponentialRampToValueAtTime(43,at+.12)},
    air(at,len,f0,f1,v=.12,p0=0,p1=0){const s=x.createBufferSource();s.buffer=nb;s.loop=true;const f=x.createBiquadFilter();f.type='bandpass';f.Q.value=1.4;f.frequency.setValueAtTime(f0,at);f.frequency.exponentialRampToValueAtTime(f1,at+len);const e=x.createGain();e.gain.setValueAtTime(.0001,at);e.gain.linearRampToValueAtTime(v,at+len*.6);e.gain.linearRampToValueAtTime(.0001,at+len);const p=pan(p0);p.pan.linearRampToValueAtTime(p1,at+len);s.connect(f).connect(e).connect(p);s.start(at);s.stop(at+len)},
    bloom(at){B.thump(at,.8);[50,57,62,66,69,74,78,81].forEach((m,i)=>B.pluck(m,(i%2?1:-1)*i*.1,at+i*.035,.17))},
    ding(at,p=0){B.pluck(81,p,at,.13);B.pluck(86,p,at+.09,.13)},
    step(i,at,film){
      const bar=Math.floor(i/8),b=i%8;
      if(film){if(!b&&CH[bar])B.pad(CH[bar],at,BAR,bar?.05:.04,bar?1100:520);
        if(SOLO[i])B.pluck(SOLO[i][0],SOLO[i][1],at,.22);
        if(i===7)B.air(at,1.25,300,4200,.13,-.5,.5);if(i===12)B.bloom(at);
        if(i>13){const ch=CH[bar]||CH[1],o=[0,2,3,1,2,3,1,3][b];B.pluck(ch[o]+(b%3?24:12),b%2?.45:-.45,at,b%4?.085:.13);if(i<36){if(b%4===0)B.thump(at,.42);if(b%4===2)B.air(at,.07,6500,7500,.05)}}
      }
    }};return B}
const FX=[[4.9,'air',.8,400,2200,.08,-.6,.6],[5.7,'ding',.6],[6.8,'air',.75,2200,500,.08,.6,-.6],[7.55,'ding',-.6],[7.8,'air',.8,300,2400,.09,-.6,.6],[8.6,'ding',.6]];
let ax,bd,on=true;const now=()=>ax.currentTime;
const wake=()=>{if(!ax){ax=new(self.AudioContext||self.webkitAudioContext)();bd=band(ax)}ax.resume().catch(()=>{});bd.master.gain.setTargetAtTime(on?.8:0,now(),.05)};
const fx=(k,...a)=>bd&&on&&bd[k](now()+.02,...a);

/* ---------- state ---------- */
const CUES=[[.25,1.75,'Your PC. Your phone.'],[1.85,2.85,'So close.'],[3.05,4.35,'Twining'],[4.55,6.4,'Copy here. Paste there.'],[6.6,8.55,'Photos and files too.'],[8.7,9.9,'No server. No account.']];
const CARGO=[[4.9,5.7,1,'text'],[6.8,7.55,-1,'photo'],[7.8,8.6,1,'file']];
const film=t=>({hL:K(t,[[0,0],[1.1,.36],[1.95,.6],[2.35,.36],[2.5,.36],[3,1]]),hR:K(t,[[.6,0],[1.4,.34],[1.95,.6],[2.35,.36],[2.5,.36],[3,1]]),
  tw:K(t,[[2.7,0],[3.1,1]]),amp:K(t,[[2.7,.17],[3.1,.12],[4,.12],[4.7,.055],[8.6,.055],[9,.022],[9.4,.022],[10,.1]]),dev:K(t,[[4,0],[4.8,1],[9.3,1],[9.75,0]]),
  day:K(t,[[0,0],[2.8,.12],[3.15,1]]),q:K(t,[[9.6,0],[10,0]]),ink:1,tiny:0});
let phase='film',T=0,P=0,M=0,last=0,run=false,mode='Mac',app=null,seenAt=0,kind='text',v=film(0),hello=-9,helloDir=1,flash=-9,clock=0,plucks=[],si=0,fi=0,tried=false;
const GOAL={wait:{q:0,ink:1,dev:0,amp:.1,tw:1,day:1},pair:{q:1,ink:0,dev:0,amp:.1,tw:1,day:1},join:{q:0,ink:1,dev:0,amp:.13,tw:1,day:1},done:{q:0,ink:1,dev:1,amp:.055,tw:1,day:1}};
const TXT={pair:()=>['Now, yours.',app?.notice??'Open Twining on your phone and scan this code.'],join:()=>['Connected.',`Your PC and ${app?.devices?.[0]?.name??'phone'} are tied together.`],
  done:()=>['Try it.',tried?'That’s all there is to it.':'Copy anything here, then paste it on your phone.']};
let shown='';
function say(id,a,b){if(id===shown)return;shown=id;const el=$('say');el.textContent='';if(!a)return;const h=document.createElement('h1');a.split(' ').forEach((w,i,l)=>{const s=document.createElement('span');s.textContent=w+(i<l.length-1?' ':'');h.append(s)});el.append(h);if(b){const p=document.createElement('p'),s=document.createElement('span');s.style.whiteSpace='normal';s.textContent=b;p.append(s);el.append(p)}}
function words(inn,o=1){[...$('say').querySelectorAll('span')].forEach((s,i)=>{const k=out((inn-i*.06)/.45);s.style.opacity=k*o;s.style.transform=calm?'none':`translateY(${(1-k)*26-(1-o)*14}px)`})}
function buttons(){$('act').hidden=phase!=='done';$('skip').hidden=phase!=='film'}
function go(p){phase=p;P=0;if(p==='pair')tried=false;if(p==='join'){fx('bloom');flash=clock+.35}buttons()}
function setCode(q){if(!q)return;const same=QN===q.n&&mods.length;QN=q.n;mods.length=0;let r=11;const rn=()=>(r=(r*16807)%2147483647)/2147483647;for(let i=0;i<q.bits.length;i++)if(q.bits[i]==='1')mods.push([i%QN,Math.floor(i/QN),rn(),rn()])}
function update(n){const old=app;app=n;if(n.code&&n.code.bits!==old?.code?.bits)setCode(n.code);const l=n.last;if(old&&l&&l.at!==seenAt&&phase==='done'){hello=clock;helloDir=l.outgoing?1:-1;kind=l.kind==='image'?'photo':l.kind;tried=true;fx('air',1.5,400,2200,.09,-.5*helloDir,.5*helloDir);setTimeout(()=>fx('ding',.5*helloDir),1500)}seenAt=l?.at}

/* ---------- drawing ---------- */
let W=1,H=1,tall=false;
function size(){const d=Math.min(devicePixelRatio||1,2),r=stage.getBoundingClientRect();W=stage.clientWidth;H=stage.clientHeight;c.width=W*d;c.height=H*d;g.setTransform(d,0,0,d,0,0);tall=H>W*1.05}
const rr=(x,y,w,h,r,f)=>{g.beginPath();g.roundRect(x,y,w,h,r);if(f){g.fillStyle=f;g.fill()}};
const lay=()=>tall?{mw:Math.min(W*.68,H*.36),mx:W*.5,my:H*.345,ph:H*.215,px:W*.5,py:H*.7}:{mw:Math.min(W*.33,H*.62),mx:W*.24,my:H*.57,ph:Math.min(H*.47,W*.34),px:W*.8,py:H*.57};
function ends(s){const L=lay(),mh=L.mw*.64,y=H*(tall?.5:.56),A0=[-W*.04,y],B0=[W*1.04,y],A1=tall?[L.mx,L.my+mh/2+8]:[L.mx+L.mw/2+4,L.my],B1=tall?[L.px,L.py-L.ph/2-2]:[L.px-L.ph*.245,L.py];
  let A=[mix(A0[0],A1[0],s.dev),mix(A0[1],A1[1],s.dev)],B=[mix(B0[0],B1[0],s.dev),mix(B0[1],B1[1],s.dev)];
  if(s.tiny){const m=mode==='Mac',X=m?W*.72:W*.5,Y=m?15:H*.5,w=m?14:62;A=[mix(A[0],X-w,s.tiny),mix(A[1],Y,s.tiny)];B=[mix(B[0],X+w,s.tiny),mix(B[1],Y,s.tiny)]}
  return[A,B]}
function cargoNow(){if(phase==='film'){for(const k of CARGO)if(T>=k[0]&&T<=k[1]){const p=ease((T-k[0])/(k[1]-k[0]));return{u:k[2]>0?p:1-p,kind:k[3]}}}const h=(clock-hello)/1.5;if(h>=0&&h<=1){const p=ease(h);return{u:helloDir>0?p:1-p,kind}}return null}
function rope(s,load){
  const[A,B]=ends(s),dx=B[0]-A[0],dy=B[1]-A[1],len=Math.hypot(dx,dy),nx=-dy/len,ny=dx/len,U=Math.min(W,H*1.6),amp=s.amp*Math.min(H,W*.9)*mix(1,mode==='Mac'?.1:.55,s.tiny),N=150;
  const n=s.tiny>.5?2:s.dev>.5?(tall?2:4):tall?4:6,wd=mix(mix(Math.max(6,U*.0125),Math.max(4.5,U*.008),s.dev),2.2,s.tiny*(mode==='Mac'?1:.2)),spin=calm?0:clock*.55;
  const at=(k,u)=>{const e=ease(Math.min(u,1-u)*7),ph=n*Math.PI*u+(k?Math.PI:0)+spin;let o=s.tw*amp*Math.sin(ph)*mix(e,1,0);
    const w=clock*.8;o+=(1-s.tw)*amp*((k?1:-1)*.38+.55*Math.sin(u*5+w+(k?2:0))+.25*Math.sin(u*11-w*1.3));
    if(load){const d=(u-load.u)*len/46;{const q=Math.sin(ph);o+=q/(Math.abs(q)+.22)*(tall?20:30)*Math.exp(-d*d)*s.tw}}
    for(const p of plucks){const a=clock-p.t;o+=p.a*Math.exp(-a*3.2)*Math.sin(a*48)*(u<p.u?u/p.u:(1-u)/(1-p.u))}
    return[A[0]+dx*u+nx*o,A[1]+dy*u+ny*o,Math.cos(ph)*s.tw+(k?-.2:.2)*(1-s.tw)]};
  const cols=[rgb(0x9db0ff,0xffffff,s.day),'#ff8a68'],runs=[];
  for(let k=0;k<2;k++){const h=k?s.hR??1:s.hL??1;if(h<.004)continue;let r=null;for(let i=0;i<=N;i++){const f=i/N*h,u=k?1-f:f,p=at(k,u),z=p[2]>=0;if(!r||r.z!==z){if(r)r.p.push(p);r={k,z,p:[p]};runs.push(r)}else r.p.push(p)}
    if(h<.995){const p=at(k,k?1-h:h),q=g.createRadialGradient(p[0],p[1],0,p[0],p[1],wd*6);q.addColorStop(0,k?'#ff8a6890':'#b9c6ff90');q.addColorStop(1,'#0000');g.fillStyle=q;g.fillRect(p[0]-wd*6,p[1]-wd*6,wd*12,wd*12)}}
  g.lineCap=g.lineJoin='round';
  for(const z of[false,true])for(const r of runs)if(r.z===z){const path=()=>{g.beginPath();r.p.forEach((p,i)=>i?g.lineTo(p[0],p[1]):g.moveTo(p[0],p[1]))};
    g.globalAlpha=s.ink;path();g.lineWidth=wd;g.strokeStyle=cols[r.k];g.stroke();
    if(!z&&s.tw>.3){g.globalAlpha=s.ink*.28*s.tw;g.strokeStyle='#0a1466';g.stroke()}
    if(z&&wd>4){g.globalAlpha=s.ink*.5;g.save();g.translate(0,-wd*.22);path();g.lineWidth=wd*.2;g.strokeStyle='#fff';g.stroke();g.restore()}}
  g.globalAlpha=1;return{A,B,dx,dy,len}}
function photo(x,y,w,h,r){g.save();rr(x,y,w,h,r);g.clip();const q=g.createLinearGradient(0,y,0,y+h);q.addColorStop(0,'#ffb27a');q.addColorStop(1,'#ffe3c2');g.fillStyle=q;g.fillRect(x,y,w,h);g.fillStyle='#fff6e6';g.beginPath();g.arc(x+w*.68,y+h*.38,h*.13,0,TAU);g.fill();g.fillStyle='#4a62d8';g.beginPath();g.moveTo(x,y+h*.72);g.quadraticCurveTo(x+w*.3,y+h*.3,x+w*.62,y+h*.74);g.lineTo(x+w,y+h);g.lineTo(x,y+h);g.fill();g.fillStyle='#2238a8';g.beginPath();g.moveTo(x+w*.25,y+h);g.quadraticCurveTo(x+w*.72,y+h*.42,x+w*1.1,y+h*.9);g.lineTo(x+w,y+h);g.fill();g.restore()}
function icon(kind,x,y,z){if(kind==='photo')return photo(x-z*.62,y-z*.47,z*1.24,z*.94,z*.14);rr(x-z*.42,y-z*.5,z*.84,z,z*.14,kind==='file'?'#ff8a68':'#fff');g.strokeStyle=kind==='file'?'#fff':'#2746e8';g.lineWidth=z*.075;for(const[i,l]of[[-.2,.5],[0,.5],[.2,.3]]){g.beginPath();g.moveTo(x-z*.25,y+z*i);g.lineTo(x-z*.25+z*l,y+z*i);g.stroke()}}
function devices(s,rp){
  const L=lay(),d=s.dev,o=ease(d*1.6-.6);if(o<=0)return;const t=phase==='film'?T:99,mh=L.mw*.64,x=L.mx-L.mw/2,y=L.my-mh/2+(1-o)*30,u=L.mw/100,F='system-ui,-apple-system,sans-serif';g.save();g.globalAlpha=o;
  g.fillStyle='#02062e55';g.beginPath();g.ellipse(L.mx,y+mh+u*5,L.mw*.6,u*3.2,0,0,TAU);g.fill();
  rr(x,y,L.mw,mh,u*4,'#0b0d1c');const q=g.createLinearGradient(x,y,x+L.mw,y+mh);q.addColorStop(0,'#c9d3ff');q.addColorStop(1,'#8fa3ff');rr(x+u*1.8,y+u*1.8,L.mw-u*3.6,mh-u*3.6,u*2.4,q);
  rr(x-u*6,y+mh,L.mw+u*12,u*3.4,u*1.7,'#141832');rr(L.mx-u*8,y+mh,u*16,u*1.3,u*.6,'#02041a');
  const by=y+mh-u*7.6;rr(x+u*1.8,by,L.mw-u*3.6,u*5.8,[0,0,u*2.4,u*2.4],'#ffffffb0');for(const[i,q]of['#2746e8','#7d8cf0','#ff8a68','#aab4e8'].entries())rr(L.mx+(i-2)*u*5+u*.7,by+u*1.1,u*3.6,u*3.6,u,q);
  g.lineWidth=u*.6;for(const k of[1,-1]){g.beginPath();for(let i=0;i<=20;i++)g[i?'lineTo':'moveTo'](x+L.mw-u*13+i*u*.35,by+u*2.9+k*Math.sin(i/20*TAU)*u*1.3);g.strokeStyle='#10143a';g.stroke()}
  const wx=x+u*8,wy=y+u*6.5,ww=u*50,wh=mh-u*20;rr(wx,wy,ww,wh,u*2.6,'#fff');g.fillStyle='#10143a';g.font=`650 ${u*4.4}px ${F}`;g.fillText('Notes',wx+u*4,wy+u*7.6);
  const sel=t>90?0:ease((t-4.65)/.3)*(1-ease((t-6)/.3));rr(wx+u*3,wy+u*12,(ww-u*6)*sel,u*7,u,'#b9c6ff');g.fillStyle='#10143a';g.font=`500 ${u*3.9}px ${F}`;g.fillText('Table for two, 7 pm',wx+u*4,wy+u*17);g.fillStyle='#d9ddf0';for(const[i,l]of[[23,38],[29,30]])rr(wx+u*4,wy+u*i,u*l,u*2.4,u*1.2,'#dde1f3');
  const pm=out((t-7.5)/.4);if(pm>0){const z=u*30*mix(.6,1,pm);g.globalAlpha=o*pm;rr(x+u*76-z/2-u*1.2,y+u*28-z*.38-u*1.2,z+u*2.4,z*.76+u*2.4,u*2.4,'#fff');photo(x+u*76-z/2,y+u*28-z*.38,z,z*.76,u*1.8);g.globalAlpha=o}
  const ph=L.ph,pw=ph*.49,X=L.px-pw/2,Y=L.py-ph/2+(1-o)*30,w=ph/100;rr(X-w*1.8,Y-w*1.8,pw+w*3.6,ph+w*3.6,w*9.5,'#0b0d1c');rr(X,Y,pw,ph,w*7.8,'#f5f6fd');rr(L.px-w*4,Y+w*2.4,w*8,w*2,w,'#0b0d1c');
  const ap=out((t-5.65)/.4);if(ap>0){g.globalAlpha=o*ap;rr(X+w*4,Y+w*12-(1-ap)*w*4,pw-w*8,w*12,w*4,'#2746e8');g.fillStyle='#fff';g.font=`550 ${w*4.1}px ${F}`;g.fillText('Table for two, 7 pm',X+w*6.6,Y+w*19.4-(1-ap)*w*4,pw-w*13);g.globalAlpha=o}
  const lift=t>90?0:ease((t-6.5)/.3)*(1-ease((t-7)/.3)),z=pw-w*8;g.save();g.translate(L.px,Y+w*41);g.scale(1+lift*.09,1+lift*.09);photo(-z/2,-w*12,z,w*24,w*4);g.restore();
  const af=out((t-8.55)/.35);if(af>0){g.globalAlpha=o*af;rr(X+w*4,Y+w*58,z,w*14,w*4,'#fff');icon('file',X+w*11,Y+w*65,w*8);g.fillStyle='#10143a';g.font=`600 ${w*4.1}px ${F}`;g.fillText('Holiday.mov',X+w*17,Y+w*64.4,z-w*15);g.fillStyle='#555a7c';g.font=`400 ${w*3.7}px ${F}`;g.fillText('4.2 GB',X+w*17,Y+w*69.4);g.globalAlpha=o}
  g.restore()}
let QN=29;const mods=[];
function code(s){if(s.q<.01||!mods.length)return;const z=Math.min(H*.5,W*.62),cx=W/2,cy=H*(tall?.49:.6),m=z/QN,pad=m*2.4,b=ease(s.q*1.8-.8);
  g.globalAlpha=b;rr(cx-z/2-pad,cy-z/2-pad,z+pad*2,z+pad*2,m*3,'#fff');g.globalAlpha=1;
  for(const[x,y,a,d]of mods){const k=calm?ease(s.q):ease(cl(s.q*1.7-a*.7)),u=(x+d)/QN,sx=W*u,sy=H*(tall?.5:.56)+(a>.5?1:-1)*s.amp*H*Math.sin(u*6*Math.PI),X=mix(sx,cx-z/2+x*m,k),Y=mix(sy,cy-z/2+y*m,k)+Math.sin(k*Math.PI)*(a-.5)*H*.3;g.globalAlpha=cl(k*5);g.fillStyle=k>.98?'#10143a':rgb(a>.5?0xffffff:0xff8a68,0x10143a,ease(k*1.6-.6));g.fillRect(X,Y,m+.4,m+.4)}g.globalAlpha=1;
}
const dust=[...Array(70)].map((_,i)=>[(Math.sin(i*12.9898)*43758.5453%1+1)%1,(Math.sin(i*78.233)*24634.6345%1+1)%1,.5+(i%5)*.35,i%4]);
function draw(){
  const s=v,cx=W/2,cy=H*(tall?.5:.56),R=Math.max(W,H);
  g.fillStyle=rgb(0x0a0f45,0x2746e8,s.day);g.fillRect(0,0,W,H);
  const pool=(x,y,r,col)=>{const q=g.createRadialGradient(x,y,0,x,y,r);q.addColorStop(0,col);q.addColorStop(1,'#0000');g.fillStyle=q;g.fillRect(0,0,W,H)};
  pool(0,H*.9,R*.75,rgb(0x2746e8,0x5b78ff,s.day,.55*cl((s.hL??1)*3)));pool(W,H*.1,R*.6,rgb(0xf0522b,0xff8a68,s.day,.3*cl((s.hR??1)*3)));
  const fa=clock-flash;
  for(const[a,b,z,k]of dust){let x=((a+(calm?0:clock*.004*z))%1)*W,y=((b-(calm?0:clock*.003*z)+9)%1)*H;if(fa>=0&&fa<3){const e=out(fa/2)*(1-fa/3)*90/z;const d=Math.hypot(x-cx,y-cy)||1;x+=(x-cx)/d*e;y+=(y-cy)/d*e}g.globalAlpha=.16+.12*k;g.fillStyle=k===1?'#ffb49c':'#fff';g.beginPath();g.arc(x,y,z,0,TAU);g.fill()}g.globalAlpha=1;
  if(!calm&&fa>=0&&fa<1.8)for(const d of[0,.18]){const e=out((fa-d)/1.6);if(e>0){g.globalAlpha=(1-e)*.5;g.strokeStyle='#fff';g.lineWidth=mix(16,1,e);g.beginPath();g.arc(cx,cy,e*R*.55,0,TAU);g.stroke()}}g.globalAlpha=1;
  const load=cargoNow(),rp=s.ink>.01?rope(s,load):null;devices(s,rp);
  if(load&&rp){const p=load.u,x=rp.A[0]+rp.dx*p,y=rp.A[1]+rp.dy*p,k=cl(Math.min(p,1-p)*9,.3);g.save();g.shadowColor='#02062e80';g.shadowBlur=14;g.shadowOffsetY=5;icon(load.kind,x,y,36*k);g.restore()}
  code(s);
  if(phase==='film'){const q=CUES.find(q=>T>=q[0]-.05&&T<=q[1]);say(q?'f'+q[0]:'',q?.[2],q?.[3]);if(q)words(T-q[0],ease((q[1]-T)/.22))}
  else{const q=TXT[phase]();say(q.join('|'),...q);words(P-(phase==='pair'?.6:.1))}
}
function tick(dt){
  clock+=dt;P+=dt;plucks=plucks.filter(p=>clock-p.t<2);
  if(phase==='film'){T+=dt;M=T;if(T-dt<3&&T>=3)flash=clock;v=film(Math.min(T,END));if(T>=END)go('pair')}
  else{const G=GOAL[phase==='pair'&&!app?.code?'wait':phase];for(const k in G)v[k]=mix(v[k]??G[k],G[k],calm?1:1-Math.exp(-dt*(phase==='pair'&&k==='q'?1.5:k==='q'?3.4:2.6)));v.hL=v.hR=1;
    if(phase==='pair'&&app?.link==='connected')go('join');else if(phase==='join'&&P>2.4)go('done')}
  if(bd&&phase==='film'){while(si*STEP<M+.09){const at=now()+Math.max(0,si*STEP-M)+.02;if(on)bd.step(si,at,true);si++}while(fi<FX.length&&FX[fi][0]<T+.03){const[,k,...a]=FX[fi++];fx(k,...a)}}
}
function frame(n){const dt=Math.min(.05,(n-last)/1000||0);last=n;tick(dt);draw();requestAnimationFrame(frame)}

/* ---------- controls ---------- */
const skip=()=>{if(bd){bd.master.gain.setTargetAtTime(0,now(),.08);const old=ax;ax=bd=null;setTimeout(()=>old.close(),600);wake()}v=film(END);go('pair')};
$('go').onclick=()=>invoke('finish_welcome');$('skip').onclick=skip;
$('snd').onclick=e=>{on=!on;e.target.textContent=on?'Sound on':'Sound off';e.target.setAttribute('aria-pressed',on);wake()};
addEventListener('contextmenu',e=>e.preventDefault());
let py=null;stage.addEventListener('pointermove',e=>{if(v.tw<.8||v.ink<.5||calm)return;const r=stage.getBoundingClientRect(),[A,B]=ends(v),x=e.clientX-r.left,y=e.clientY-r.top,dx=B[0]-A[0],dy=B[1]-A[1],l=dx*dx+dy*dy,u=((x-A[0])*dx+(y-A[1])*dy)/l,side=(x-A[0])*dy-(y-A[1])*dx;
  if(py!==null&&side*py<0&&u>.03&&u<.97){plucks.push({u,t:clock,a:Math.min(26,H*.03)});if(plucks.length>5)plucks.shift();if(bd&&on)bd.pluck([62,64,66,69,71,74,76,78,81][Math.floor(u*9)],u*1.4-.7,now()+.005,.16)}py=side});
stage.addEventListener('pointerleave',()=>py=null);
const ro=new ResizeObserver(size);ro.observe(stage);
size();buttons();listen('state',e=>update(e.payload));invoke('view').then(update);wake();if(calm)skip();requestAnimationFrame(frame);
self.demo={seek(t){T=t;si=99;fi=99;v=film(t);flash=t>3?clock-(t-3):-9;draw()},run(n){for(let i=0;i<n*60;i++)tick(1/60);draw()},phase:()=>phase};
