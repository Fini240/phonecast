// Browser-to-browser file transfer ("/share"). The server only relays two AES-GCM encrypted SDP blobs
// (offer, answer) in a Durable Object for max 10 min; the secret lives in the URL fragment and never
// reaches us. Server-visible values (id, sender token) are one-way hashes of that secret.
// Worker: guest(req, env) -> Response | null. Binding: env.GUESTS (class Guest).
// API: POST /share/api/<id32hex>/offer {ct} (x-tok=sender token, first write wins, creates session)
//      GET  .../offer -> {ct,exp,taken}   POST .../answer {ct} (first wins, else 409 = link used)
//      GET  .../answer (x-tok=sender) -> {ct|null}   DELETE .../offer (x-tok=sender) burns the session.
// "cloudflare:workers" is absent under node, so tests fall back to an empty base class.
const { DurableObject } = await import("cloudflare:workers").catch(() => ({ DurableObject: class {} }));

const TTL = 600000, MAX_BODY = 16384;
const J = (o, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { "content-type": "application/json", "cache-control": "no-store", "x-content-type-options": "nosniff" } });
const eq = (a, b) => { // length-checked, branch-free compare
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let d = 0; for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i); return d === 0;
};
const okTok = (t) => typeof t === "string" && /^[0-9a-f]{64}$/.test(t);
const okCt = (b) => b && typeof b.ct === "string" && b.ct.length >= 24 && b.ct.length <= 12000 && /^[A-Za-z0-9+/=]+$/.test(b.ct);

// Pure session logic (st: get/put/delete). Returns [status, json].
export async function session(st, now, method, part, tok, body) {
  let s = await st.get("s");
  if (s && now > s.exp) { await st.delete("s"); s = undefined; }
  if (part === "offer" && method === "POST") {
    if (s) return [409, { error: "exists" }];
    if (!okTok(tok) || !okCt(body)) return [400, { error: "bad" }];
    await st.put("s", { ts: tok, off: body.ct, ans: null, exp: now + TTL });
    return [200, { exp: now + TTL }];
  }
  if (!s) return [404, { error: "gone" }];
  if (part === "offer" && method === "GET") return [200, { ct: s.off, exp: s.exp, taken: !!s.ans }];
  if (part === "answer" && method === "POST") {
    if (s.ans) return [409, { error: "used" }];
    if (!okCt(body)) return [400, { error: "bad" }];
    s.ans = body.ct; await st.put("s", s); return [200, {}];
  }
  if (part === "answer" && method === "GET") return eq(tok, s.ts) ? [200, { ct: s.ans }] : [403, { error: "denied" }];
  if (part === "offer" && method === "DELETE") {
    if (!eq(tok, s.ts)) return [403, { error: "denied" }];
    await st.delete("s"); return [200, {}];
  }
  return [405, { error: "method" }];
}

export class Guest extends DurableObject {
  async fetch(req) {
    const part = new URL(req.url).pathname.split("/").pop();
    let body = null;
    if (req.method === "POST") {
      const t = await req.text();
      if (t.length > MAX_BODY) return J({ error: "big" }, 413);
      try { body = JSON.parse(t); } catch { return J({ error: "bad" }, 400); }
    }
    const [s, o] = await session(this.ctx.storage, Date.now(), req.method, part, req.headers.get("x-tok"), body);
    if (s === 200 && part === "offer" && req.method === "POST") await this.ctx.storage.setAlarm(Date.now() + TTL + 1000);
    return J(o, s);
  }
  async alarm() { await this.ctx.storage.deleteAll(); }
}

export async function guest(req, env) {
  const u = new URL(req.url);
  if (u.pathname !== "/share" && !u.pathname.startsWith("/share/")) return null;
  if (u.pathname === "/share" || u.pathname === "/share/") {
    if (req.method !== "GET" && req.method !== "HEAD") return J({ error: "method" }, 405);
    const n = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(16))));
    return new Response(req.method === "HEAD" ? null : page(n), { headers: {
      "content-type": "text/html; charset=utf-8", "cache-control": "no-store", "referrer-policy": "no-referrer",
      "x-content-type-options": "nosniff", "x-frame-options": "DENY",
      "content-security-policy": `default-src 'none'; script-src 'nonce-${n}'; style-src 'nonce-${n}'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'` } });
  }
  const m = /^\/share\/api\/([0-9a-f]{32})\/(offer|answer)$/.exec(u.pathname);
  if (!m || !["GET", "POST", "DELETE"].includes(req.method)) return J({ error: "not found" }, 404);
  if (Number(req.headers.get("content-length") || 0) > MAX_BODY) return J({ error: "big" }, 413);
  if (req.method === "POST" && !req.headers.has("content-length")) return J({ error: "length" }, 411);
  if (req.method === "POST" && m[2] === "offer" && env.GUEST_LIMIT) {
    const limit = await env.GUEST_LIMIT.limit({key:req.headers.get("cf-connecting-ip") || "unknown"});
    if (!limit.success) return J({ error: "too many links" }, 429);
  }
  return env.GUESTS.get(env.GUESTS.idFromName(m[1])).fetch(req);
}

const SCRIPT = String.raw`
const $=i=>document.getElementById(i),enc=new TextEncoder(),dec=new TextDecoder(),MAX=64*1048576,CH=16384;
const b64=u=>{let s="";for(const c of u)s+=String.fromCharCode(c);return btoa(s)};
const unb64=s=>Uint8Array.from(atob(s),c=>c.charCodeAt(0));
const b64u=u=>b64(u).replace(/\+/g,"-").replace(/\//g,"_").replace(/=+$/,"");
const unb64u=s=>unb64(s.replace(/-/g,"+").replace(/_/g,"/"));
const hex=u=>[...u].map(x=>x.toString(16).padStart(2,"0")).join("");
const sha=async d=>new Uint8Array(await crypto.subtle.digest("SHA-256",d));
const size=n=>n<1048576?(n/1024).toFixed(1)+" KB":(n/1048576).toFixed(1)+" MB";
const safe=n=>String(n).normalize("NFC").replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff\\\/:*?"<>|]/g,"_").replace(/^[.\s]+|[.\s]+$/g,"").slice(0,100)||"file";
const say=(t,bad)=>{const e=$("st");e.textContent=t;e.className=bad?"bad":""};
const show=(...ids)=>{for(const e of document.querySelectorAll("section"))e.hidden=!ids.includes(e.id)};
const fail=t=>{say(t,1);for(const e of document.querySelectorAll("button"))e.disabled=true};
async function derive(k){const p=l=>sha(new Uint8Array([...enc.encode(l),...k]));
 return{id:hex(await p("id")).slice(0,32),ts:hex(await p("s")),key:await crypto.subtle.importKey("raw",await p("k"),"AES-GCM",false,["encrypt","decrypt"])}}
async function seal(key,o,aad){const iv=crypto.getRandomValues(new Uint8Array(12)),
 c=new Uint8Array(await crypto.subtle.encrypt({name:"AES-GCM",iv,additionalData:enc.encode(aad)},key,enc.encode(JSON.stringify(o))));
 return b64(new Uint8Array([...iv,...c]))}
async function open(key,s,aad){const u=unb64(s);return JSON.parse(dec.decode(await crypto.subtle.decrypt({name:"AES-GCM",iv:u.slice(0,12),additionalData:enc.encode(aad)},key,u.slice(12))))}
const api=async(id,part,method,tok,body)=>{const r=await fetch("/share/api/"+id+"/"+part,{method,headers:{"x-tok":tok||"","content-type":"application/json"},body:body?JSON.stringify(body):undefined,cache:"no-store",referrerPolicy:"no-referrer"});
 let j={};try{j=await r.json()}catch(e){}return[r.status,j]};
const mkpc=()=>new RTCPeerConnection({iceServers:[{urls:"stun:stun.cloudflare.com:3478"}]});
const ice=pc=>new Promise(r=>{if(pc.iceGatheringState==="complete")return r();const t=setTimeout(r,4000);
 pc.addEventListener("icegatheringstatechange",()=>{if(pc.iceGatheringState==="complete"){clearTimeout(t);r()}})});
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
let busy=false;
if(!window.RTCPeerConnection||!crypto.subtle)fail("This browser or connection (HTTPS needed) cannot do direct transfers.");
else if(location.hash.length>1)receive();else sendUI();

function sendUI(){show("snd");let file;
 const pick=f=>{if(busy||!f)return;file=null;$("mk").disabled=true;if(!f.size||f.size>MAX){say(f.size?"File is larger than 64 MB.":"File is empty.",1);return}
  file=f;say(safe(f.name)+" · "+size(f.size));$("mk").disabled=false};
 $("pick").onchange=e=>pick(e.target.files[0]);
 document.body.ondragover=e=>e.preventDefault();document.body.ondrop=e=>{e.preventDefault();pick(e.dataTransfer.files[0])};
 $("mk").onclick=async()=>{if(busy||!file)return;busy=true;$("mk").disabled=true;say("Preparing link…");
  try{const k=crypto.getRandomValues(new Uint8Array(32)),d=await derive(k),pc=mkpc(),dc=pc.createDataChannel("f",{ordered:true});
   dc.binaryType="arraybuffer";await pc.setLocalDescription(await pc.createOffer());await ice(pc);
   const [s,j]=await api(d.id,"offer","POST",d.ts,{ct:await seal(d.key,{sdp:pc.localDescription.sdp,name:safe(file.name),size:file.size},"offer")});
   if(s!==200)throw 0;const link=location.origin+"/share#"+b64u(k);
   $("lnk").value=link;show("lk");say("Share privately with one person. Keep this page open. The link expires in 10 minutes.");
   $("cp").onclick=()=>navigator.clipboard.writeText(link).then(()=>say("Link copied. Keep this page open while the receiver connects."));
   if(navigator.share)$("sh").hidden=false,$("sh").onclick=()=>navigator.share({url:link}).catch(()=>{});
   let ans;while(!ans){if(Date.now()>j.exp){fail("Link expired. Reload to start again.");return}
    await sleep(2000);const [a,r]=await api(d.id,"answer","GET",d.ts);if(a===404){fail("Link expired. Reload to start again.");return}if(r.ct)ans=r.ct}
   const an=await open(d.key,ans,"answer");show("go");say("Someone opened your link. Confirm it’s the right person before sending "+safe(file.name)+" ("+size(file.size)+"). Click Send.");
   $("go").querySelector("button").onclick=async e=>{e.target.disabled=true;if(Date.now()>j.exp){pc.close();return fail("Link expired. Reload to start again.")}say("Connecting…");
    try{await pc.setRemoteDescription({type:"answer",sdp:String(an.sdp)});await xfer(dc,file)}catch(x){fail("Transfer failed. Reload to try again.")}
    api(d.id,"offer","DELETE",d.ts);pc.close()}}
  catch(e){fail("Could not create the link. Reload to try again.")}}}

async function xfer(dc,file){
 await new Promise((ok,no)=>{if(dc.readyState==="open")return ok();dc.onopen=ok;dc.onclose=()=>no();setTimeout(no,45000)});
 const buf=await file.arrayBuffer();$("bar").hidden=false;dc.bufferedAmountLowThreshold=262144;
 const res=new Promise(ok=>{dc.onmessage=e=>ok(e.data==="ok");dc.onclose=()=>ok(false)});
 for(let o=0;o<buf.byteLength;o+=CH){if(dc.bufferedAmount>1048576)await new Promise((ok,no)=>{
   const timer=setTimeout(no,45000);dc.addEventListener("bufferedamountlow",()=>{clearTimeout(timer);ok()},{once:true})});
  if(dc.readyState!=="open")throw 0;dc.send(buf.slice(o,o+CH));$("bar").value=o/buf.byteLength;say("Sending "+Math.floor(100*o/buf.byteLength)+"%")}
 dc.send(JSON.stringify({end:1,size:buf.byteLength,sha:hex(await sha(buf))}));
 if(!await Promise.race([res,sleep(45000).then(()=>false)]))throw 0;$("bar").value=1;say("Delivered. The receiver verified the file.")}

async function receive(){show("rcv");let k,d,o;
 try{k=unb64u(location.hash.slice(1));if(k.length!==32)throw 0;d=await derive(k)}catch(e){return fail("This link is not valid.")}
 const [s,j]=await api(d.id,"offer","GET");
 if(s===404)return fail("Link not found or expired.");if(s!==200)return fail("Could not load the link.");
 if(j.taken)return fail("This link was already used.");
 try{o=await open(d.key,j.ct,"offer");if(!Number.isInteger(o.size)||o.size<1||o.size>MAX||typeof o.sdp!=="string")throw 0}catch(e){return fail("This link is damaged.")}
 const name=safe(o.name);$("fn").textContent=name;$("fs").textContent=size(o.size);say("Only accept files from someone you know. A direct connection shares your network address with the sender.");
 const t=setInterval(()=>{if(Date.now()>j.exp&&!busy){clearInterval(t);fail("Link expired.")}},1000);
 $("acc").onclick=async()=>{if(busy)return;busy=true;$("acc").disabled=true;say("Connecting…");
  try{const pc=mkpc(),parts=[];let got=0,done=false;
   pc.onconnectionstatechange=()=>{if(!done&&pc.connectionState==="failed")fail("Direct connection failed. Try another network.")};
   pc.ondatachannel=e=>{const dc=e.channel;dc.binaryType="arraybuffer";
    dc.onmessage=async m=>{try{if(typeof m.data!=="string"){$("bar").hidden=false;got+=m.data.byteLength;if(got>o.size)throw 0;parts.push(m.data);$("bar").value=got/o.size;say("Receiving "+Math.floor(100*got/o.size)+"%");return}
     const f=JSON.parse(m.data);const blob=new Blob(parts);
     if(got!==o.size||blob.size!==o.size||f.sha!==hex(await sha(await blob.arrayBuffer())))throw 0;
     done=true;dc.send("ok");const a=$("dl");a.href=URL.createObjectURL(blob);a.download=name;a.hidden=false;a.click();say("Received and verified: "+name)}
     catch(x){try{dc.send("bad")}catch(y){}fail("File was incomplete or corrupted. Ask for a new link.");pc.close()}}};
   await pc.setRemoteDescription({type:"offer",sdp:o.sdp});await pc.setLocalDescription(await pc.createAnswer());await ice(pc);
   const [a]=await api(d.id,"answer","POST","",{ct:await seal(d.key,{sdp:pc.localDescription.sdp},"answer")});
   if(a===409)return fail("This link was already used.");if(a!==200)throw 0;say("Waiting for the sender to start…");
   setTimeout(()=>{if(!got&&!done){pc.close();fail("Sender did not start in time.")}},180000)}
  catch(x){fail("Could not connect. Ask for a new link.")}}}
`;

const page = (n) => `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer"><title>PhoneCast Share</title>
<style nonce="${n}">:root{color-scheme:light dark;--bg:#fff;--fg:#1d1d1f;--mu:#6e6e73;--ln:#d2d2d7;--ac:#0071e3}
@media(prefers-color-scheme:dark){:root{--bg:#1c1c1e;--fg:#f5f5f7;--mu:#98989d;--ln:#3a3a3c;--ac:#0a84ff}}
body{margin:0;min-height:100vh;background:var(--bg);color:var(--fg);font:16px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI",system-ui,sans-serif}
main{max-width:30rem;margin:0 auto;padding:max(1.5rem,env(safe-area-inset-top)) 1.25rem 2rem}
h1{font-size:1.4rem;margin:0 0 1rem}section{margin:0 0 1rem}[hidden]{display:none!important}
label.drop{display:block;border:1px dashed var(--ln);border-radius:10px;padding:1.6rem 1rem;text-align:center;color:var(--mu);cursor:pointer}
input[type=file]{position:absolute;opacity:0;width:1px;height:1px}input:focus-visible+label,button:focus-visible,a:focus-visible{outline:2px solid var(--ac);outline-offset:2px}
button,a.btn{font:inherit;display:inline-block;padding:.55rem 1rem;border-radius:8px;border:1px solid var(--ln);background:none;color:var(--fg);cursor:pointer;text-decoration:none}
button.p{background:var(--ac);border-color:var(--ac);color:#fff}button:disabled{opacity:.45;cursor:default}
input[type=text]{width:100%;box-sizing:border-box;font:inherit;padding:.5rem;border:1px solid var(--ln);border-radius:8px;background:none;color:var(--fg);margin-bottom:.6rem}
progress{width:100%;height:6px;margin-top:.5rem}#st{color:var(--mu);min-height:1.5em;overflow-wrap:anywhere}#st.bad{color:#d70015}
@media(prefers-color-scheme:dark){#st.bad{color:#ff6961}}dl{margin:0 0 .8rem}dt{color:var(--mu);font-size:.85rem}dd{margin:0 0 .4rem;overflow-wrap:anywhere;font-weight:600}</style></head>
<body><main><h1>PhoneCast Share</h1>
<section id="snd" hidden><p>Send directly to another browser. Keep both pages open. Your private link works once and expires in 10 minutes.</p><input id="pick" type="file"><label class="drop" for="pick">Choose or drop a file (up to 64 MiB)</label>
<p><button id="mk" class="p" disabled>Create one-time link</button></p></section>
<section id="lk" hidden><input id="lnk" type="text" readonly aria-label="Link"><button id="cp">Copy link</button> <button id="sh" hidden>Share…</button></section>
<section id="go" hidden><button class="p">Send</button></section>
<section id="rcv" hidden><dl><dt>File</dt><dd id="fn"></dd><dt>Size</dt><dd id="fs"></dd></dl><button id="acc" class="p">Accept and download</button> <a id="dl" class="btn" hidden>Save again</a></section>
<p id="st" role="status" aria-live="polite"></p><progress hidden id="bar" value="0" max="1"></progress>
<noscript>JavaScript is required.</noscript></main><script nonce="${n}">${SCRIPT}</script></body></html>`;
