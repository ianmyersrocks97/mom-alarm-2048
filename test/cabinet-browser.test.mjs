import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {readFile,writeFile} from 'node:fs/promises';
import {resolve,extname} from 'node:path';
import {fileURLToPath} from 'node:url';

const {chromium} = createRequire(import.meta.url)('playwright');
const root = fileURLToPath(new URL('../app/src/main/assets/web/',import.meta.url));
const base = 'https://appassets.androidplatform.net/assets/web/';
const output = process.env.CABINET_EVIDENCE;
const mime = {'.js':'text/javascript', '.html':'text/html', '.css':'text/css', '.glb':'model/gltf-binary', '.png':'image/png', '.svg':'image/svg+xml','.json':'application/json'};
const sizes = [[320,480],[320,568],[360,640],[360,800],[390,844],[412,915],[320,1050],[568,320],[844,390],[620,1250]];

const framesToCheck = [...sizes,[350,758],[390,763],[390,740],[390,741],[390,742],[412,820],
  [474,262],[620,390],[620,1239],[620,1240],[370,568],[250,440],[260,450],[270,475],
  [320,607],[320,608],[340,285]];

async function open(t,{dpr=1,fail='',ring=null,ink=false}={}) {
  const browser = await chromium.launch({channel:process.env.PW_CHANNEL || undefined, headless:true,
    args:['--use-angle=swiftshader','--enable-unsafe-swiftshader','--enable-webgl']});
  t.after(() => browser.close());
  const page = await browser.newPage({viewport:{width:390,height:844}, deviceScaleFactor:dpr, hasTouch:true, reducedMotion:'reduce'});
  page.setDefaultTimeout(6500);
  const errors = [];
  page.on('pageerror', e => errors.push(String(e)));
  page.on('console', e => { if (e.text().includes('settings ui failed')) errors.push(e.text()); });
  t.after(() => assert.deepEqual(errors,[]));
  // Mirror WebViewAssetLoader. No test can contact an external site.
  await page.route('**/*', async route => {
    const url = route.request().url();
    if (!url.startsWith(base)) return route.abort();
    const name = url.slice(base.length).replace(/^stages\/(stage[1-4])\.webp$/, 'stage/$1.png');
    if (name.includes('..') || name.startsWith('/') || (fail === 'asset' && name.endsWith('.glb'))) return route.abort();
    try {
      let body=await readFile(resolve(root,name));
      if (name==='computer.js') {
        const draw='renderer.render(scene, camera);';
        const source=body.toString('utf8');
        assert.ok(source.includes(draw) && source.includes('makeCords(scene);'));
        body=source.replace('makeCords(scene);',ink?'':'makeCords(scene);')
          .replace(draw,draw+'window.renderedFov=camera.fov;'+(ink?'('+measureInk+')(canvas);':''));
      }
      await route.fulfill({body,contentType:mime[extname(name)]});
    }
    catch { await route.fulfill({status:404}); }
  });
  await page.addInitScript(({ring,fail}) => {
    if (fail === 'gl') {
      const context = HTMLCanvasElement.prototype.getContext;
      HTMLCanvasElement.prototype.getContext = function (id,...args) { return id.includes('webgl') ? null : context.call(this,id,...args); };
    }
    const rows = [], calls = [];
    window.synthetic = {ring, calls, rows};
    window.MomAlarmNative = {
      postMessage(raw) {
        const msg = JSON.parse(raw);
        calls.push(msg);
        let id = window.synthetic.ring;
        const body = {id:msg.id,ok:true,data:{}};
        const alarm = id && {occId:id,boardId:'board-'+id,token:'alarm-test'};
        if (msg.type === 'context' || msg.type === 'stage') {
          body.ctx = {stage:1,alarm,free:{token:'free-test'},alarms:rows};
        } else if (msg.type === 'snapshot') {
          body.data = {occId:id,stage:id ? 1 : null,offAllowed:true,reducedMotion:true,capabilities:{}};
        } else if (msg.type === 'emergency') {
          body.ok = !!id && id === msg.occId && msg.heldMs >= 3000;
          if (body.ok) window.synthetic.ring = null;
        } else if (msg.type === 'list' || msg.type === 'history') body.data = rows;
        else if (msg.type === 'save') {
          body.data = {reminder:{...msg.reminder,id:'fixture'}};
          rows.splice(0,rows.length,body.data.reminder);
        }
        queueMicrotask(() => this.onmessage({data:JSON.stringify(body)}));
      }
    };
  },{ring,fail});
  await page.goto(base+'index.html');
  await page.waitForSelector('#settings .ms',{state:'attached'});
  if (fail || !ring) await page.waitForFunction(() => document.body.classList.contains('flat') || document.querySelector('#app').classList.contains('integrated'));
  return page;
}
const frames = page => page.evaluate(() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(() => done())))));
const shot = (page,file) => output ? page.screenshot({path:resolve(output,'alarm-'+file+'.png')}) : Promise.resolve();
const resize = async (page,width,height) => { await page.setViewportSize({width,height}); await frames(page); };

const visibleTargets = async (page,selector) => {
  const defects = await page.evaluate(selector => {
    const controls=[...document.querySelectorAll(selector)].filter(el=>el.getClientRects().length && getComputedStyle(el).visibility==='visible');
    const errors=[];
    for (const [index,button] of controls.entries()) {
      const r=button.getBoundingClientRect();
      const name=button.getAttribute('aria-label');
      if (!name || r.width<44 || r.height<44 || r.x<0 || r.y<0 || r.right>innerWidth || r.bottom>innerHeight)
        errors.push(['target',name,r.x,r.y,r.width,r.height]);
      for (const u of [.2,.5,.8]) {
        const hit=document.elementFromPoint(r.x+r.width*u, r.y+r.height*u);
        if (!button.contains(hit)) errors.push(['hit',name,hit?.className]);
      }
      for (const previous of controls.slice(0,index)) {
        const b=previous.getBoundingClientRect();
        if (r.left<b.right-.1 && b.left<r.right-.1 && r.top<b.bottom-.1 && b.top<r.bottom-.1)
          errors.push(['overlap',name,previous.getAttribute('aria-label')]);
      }
    }
    return errors;
  },selector);
  assert.deepEqual(defects,[]);
};
const bar='#keys button,.ms-rail button,.ms-top button';
const header='#playback,#stop,.al-swb,.gc-handle';
const typeCalls = (p,type) => p.evaluate(type=>window.synthetic.calls.filter(msg=>msg.type===type),type);
const press = async (p,selector) => {
  const box = await p.locator(selector).boundingBox();
  assert.ok(box);
  await p.mouse.move(box.x+box.width/2,box.y+box.height/2);
  await p.mouse.down();
};
// The harness omits only the deliberately off-screen cables. Read the transparent
// framebuffer immediately after the real draw, before WebGL discards the buffer.
function measureInk(canvas) {
  const gl=canvas.getContext('webgl2');
  const {width:w,height:h}=canvas, box=canvas.getBoundingClientRect();
  const pixels=new Uint8Array(w*h*4);
  gl.readPixels(0,0,w,h,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
  let l=w,r=w,b=h,t=h, expandGap=Infinity, count=0;
  const unitX=box.width/w,unitY=box.height/h;
  const btn=document.getElementById('expand').getBoundingClientRect();
  for (let y=0;y<h;y++) for (let x=0;x<w;x++) if(pixels[(y*w+x)*4+3]) {
    count++;
    l=Math.min(l,x);r=Math.min(r,w-1-x);b=Math.min(b,y);t=Math.min(t,h-1-y);
    expandGap=Math.min(expandGap,Math.max(btn.left-box.left-(x+1)*unitX,box.top+(h-1-y)*unitY-btn.bottom));
  }
  window.ink={width:box.width,height:box.height,pixels:[w,h],count,expandGap,edge:[l*unitX,t*unitY,r*unitX,b*unitY]};
}
for (const dpr of [1,1.1,1.25,1.5,2.75]) test('raster edge and Expand clearance at DPR '+dpr,async t=>{
  const page=await open(t,{dpr,ink:true}), report=[];
  for (const [w,h] of framesToCheck) {
    await resize(page,w,h);
    const row=await page.evaluate(()=>window.ink);
    assert.equal(row.width,Math.min(w,620),JSON.stringify(row));
    assert.equal(row.height,h,JSON.stringify(row));
    assert.ok(row.count>1000 && Math.min(...row.edge)>=2,JSON.stringify(row));
    assert.ok(row.expandGap>=1,JSON.stringify(row));
    report.push({dpr,...row});
  }
  if(output) await writeFile(resolve(output,'alarm-ink-'+dpr+'.json'),JSON.stringify(report,null,2));
});

for (const dpr of [1,2.75]) test('cabinet, native insets and keyboard resize at DPR '+dpr,async t=>{
  const p=await open(t,{dpr});
  await p.evaluate(()=>{window.original=document.querySelector('#crt');});
  const report=[];
  for (const [w,h] of sizes) {
    await resize(p,w,h);
    const row=await p.evaluate(()=>{
      const $=id=>document.getElementById(id),stage=$('stage').getBoundingClientRect();
      const canvas=$('stage').querySelector('canvas'), box=$('crt').getBoundingClientRect();
      const integrated=$('app').classList.contains('integrated');
      const clock=$('readout');
      return {
        flat:document.body.classList.contains('flat'),same:window.original===$('crt'),
        width:stage.width,height:stage.height,crt:[box.width,box.height],integrated,
        canvas:[canvas.width,canvas.height],clock:parseFloat(getComputedStyle(clock).fontSize),
        clockOverflow:clock.scrollWidth-clock.clientWidth,
        horizontal:Math.max(...[$('app'),$('crt'),document.querySelector('.ms-panel')].map(el=>el.scrollWidth-el.clientWidth))
      };
    });
    assert.ok(!row.flat && row.same && row.width>0 && row.height>0 && row.width<=620);
    assert.deepEqual(row.canvas,[Math.floor(row.width*Math.min(1.5,dpr)),Math.floor(row.height*Math.min(1.5,dpr))]);
    assert.equal(row.integrated,true,JSON.stringify(row));
    assert.equal(row.height,h);
    assert.equal(row.width,Math.min(620,w));
    assert.ok(row.clock>=14 && row.clockOverflow<=1,JSON.stringify(row));
    await measureKeys(p);
    if(w===320 && h===568) {
      assert.ok(row.crt[1]>=190 && row.crt[1]<=204,JSON.stringify(row));
      assert.ok(await p.evaluate(()=>{
        const sub=document.querySelector('.ms-sub').getBoundingClientRect();
        return !document.getElementById('app').classList.contains('short-crt') &&
          sub.height>=23 && document.querySelector('[data-k=add]').getBoundingClientRect().bottom<=sub.top+1 &&
          sub.bottom<=document.querySelector('.ms-rail').getBoundingClientRect().top+1;
      }));
    }
    await visibleTargets(p,'#keys button,.ms-rail button,.ms-top button,[data-k=add]');
    assert.equal(row.horizontal,0);
    await visibleTargets(p,bar);
    report.push({w,h,...row});
    if (dpr===1) await shot(p,w+'x'+h);
  }
  if (output) await writeFile(resolve(output,'alarm-matrix-'+dpr+'.json'),JSON.stringify(report,null,2));
  await resize(p,390,844);
  // Simulate the content rect below a union of safe cutouts, an update banner,
  // a battery card and a ring. Only native integration can verify WindowInsets.
  await p.locator('#app').evaluate(el=>el.style.inset='242px 10px 34px 10px');
  await frames(p);
  assert.deepEqual(await p.locator('#app').boundingBox(),{x:10,y:242,width:370,height:568});
  await visibleTargets(p,bar);
  if (dpr===1) await shot(p,'notch');
  await measureKeys(p);
  await p.click('#expand');
  await p.waitForSelector('#app.expanded');
  assert.ok(await p.evaluate(()=>window.original===document.getElementById('crt') && window.momBack()));
  await p.click('[data-k="add"]');
  await p.fill('[data-k="title"]','Synthetic check');
  await resize(p,390,555);
  await p.evaluate(()=>document.documentElement.style.fontSize='28px');
  await frames(p);
  assert.equal(await p.evaluate(()=>document.activeElement.dataset.k),'title');
  assert.equal(await p.inputValue('[data-k="title"]'),'Synthetic check');
  await p.locator('#app').evaluate(el=>el.style.removeProperty('inset'));
  await resize(p,320,480);
  await visibleTargets(p,bar);
  await p.click('[data-k=back]');
  await p.click('[data-k=add]');
  assert.equal(await p.inputValue('[data-k=title]'),'');
  await p.fill('[data-k=title]','Another check');
  for(const tab of ['sound','screen','challenge','devices','history','prefs','clock']){
    await p.click('[data-k="tab:'+tab+'"]');
    await frames(p);
    const drift = await p.locator('.ms-panel').evaluate(el=>el.scrollWidth-el.clientWidth);
    assert.equal(drift,0,tab+' overflow '+drift);
    await visibleTargets(p,bar);
  }
  assert.equal(await p.inputValue('[data-k=title]'),'Another check');
  await p.click('[data-key=next]');
  await p.click('.snd-b');
  await shot(p,'draft-ready');
  await p.click('[data-k=save]');
  await p.waitForSelector('[data-k="open:fixture"]');
  await shot(p,'saved');
  assert.equal((await typeCalls(p,'save')).length,1);
  await p.locator('[data-key=prev]').press('Enter');
});
test('play all choices and use the actual colour drawer without hiding Stop',async t=>{
  const p=await open(t,{ring:'alarm'});
  await p.waitForSelector('#stop');
  await resize(p,320,480);
  for (const [w,h] of [[320,480],[568,320],[390,844]]) {
    await resize(p,w,h);
    await visibleTargets(p,header);
    const board=await p.locator('#board').boundingBox();
    assert.ok(board.x>=0 && board.y>=50 && board.x+board.width<=w && board.y+board.height<h-42);
    await shot(p,'ring-'+w);
  }
  await p.click('.gc-handle');
  await p.click('.gc-sw');
  await visibleTargets(p,header);
  await p.click('.gc-close');
  const ids=await p.locator('.al-swl [data-g]').evaluateAll(items=>items.map(el=>el.dataset.g));
  assert.equal(new Set(ids).size,7);
  for(const id of ids.filter(id=>id!=='2048').concat('2048')) {
    await p.click('.al-swb');
    await p.click('[data-g="'+id+'"]');
    await p.waitForSelector(id==='2048' ? '#board' : '#gbox > *');
    await visibleTargets(p,header);
    assert.equal((await typeCalls(p,'emergency')).length,0);
  }
  await p.click('#playback');
  await p.waitForSelector('#keys .ms-stop');
  await visibleTargets(p,bar);
  await p.evaluate(()=>{window.synthetic.ring=null; window.momEvent('snapshot');});
  await p.waitForSelector('.ms-stop',{state:'hidden'});
  await p.click('[data-k=free]');
  await p.waitForSelector('#board');
  assert.equal(await p.isVisible('#stop'),false);
  const tiles = await p.locator('#board').textContent();
  await resize(p,320,480);
  assert.equal(await p.locator('#board').textContent(),tiles);
  assert.equal(await p.evaluate(()=>window.momBack()),true);
  assert.equal(await p.evaluate(()=>window.momBack()),false);
});
test('hold is continuous, foreground and bound to the displayed occurrence',async t=>{
  const p=await open(t,{ring:'first'});
  await p.waitForSelector('#stop');
  const icon=await p.innerHTML('#stop');
  await press(p,'#stop');
  await p.mouse.move(0,0);
  await p.mouse.up();
  await press(p,'#stop');
  await p.mouse.up();
  for (const event of ['blur','visibilitychange','pagehide']) {
    await press(p,'#stop');
    await p.evaluate(ev=>(ev==='visibilitychange' ? document : window).dispatchEvent(
      ev==='pagehide' ? new PageTransitionEvent(ev,{persisted:true}) : new Event(ev)),event);
    await p.mouse.up();
    assert.equal(await p.getAttribute('#stop','data-seconds'),null);
    assert.equal(await p.innerHTML('#stop'),icon);
  }
  await p.focus('#stop');
  await p.keyboard.down('Space');
  await p.keyboard.down('Space');
  await p.keyboard.up('Space');
  await p.keyboard.down('Enter');
  await p.focus('#playback');
  await p.keyboard.up('Enter');
  await press(p,'#stop');
  await p.evaluate(async()=>{window.synthetic.ring='second'; await window.momRefresh(); window.momEvent('snapshot');});
  await p.waitForTimeout(3100);
  await p.mouse.up();
  assert.deepEqual(await typeCalls(p,'emergency'),[]);
  await p.focus('#stop');
  await p.keyboard.down('Enter');
  await p.waitForSelector('#keys',{state:'visible'});
  await p.keyboard.up('Enter');
  await p.evaluate(()=>{window.synthetic.ring='third';window.momEvent('snapshot');});
  await p.waitForSelector('.ms-stop');
  await press(p,'.ms-stop');
  await p.evaluate(()=>{window.synthetic.ring='fourth';window.momEvent('snapshot');});
  await p.waitForTimeout(3100);
  await p.mouse.up();
  assert.equal((await typeCalls(p,'emergency')).length,1);
  await press(p,'.ms-stop');
  await p.waitForSelector('.ms-stop',{state:'hidden'});
  await p.mouse.up();
  const calls=await typeCalls(p,'emergency');
  assert.deepEqual(calls.map(c=>c.occId),['second','fourth']);
  assert.ok(calls.every(c=>c.heldMs>=3000));
});
test('WebGL is idle between layouts and recovers without replacing settings',async t=>{
  const p=await open(t);
  await frames(p);
  await p.evaluate(()=>{
    const gl=document.querySelector('#stage canvas').getContext('webgl2');
    window.ext=gl.getExtension('WEBGL_lose_context');
    window.before=document.getElementById('settings');
    window.draws=0;
    for (const method of ['drawArrays','drawElements']) {
      const original=gl[method].bind(gl);
      gl[method]=(...args)=>{window.draws++;return original(...args);};
    }
  });
  await p.waitForTimeout(450);
  assert.equal(await p.evaluate(()=>window.draws),0);
  await p.evaluate(()=>window.ext.loseContext());
  await p.waitForSelector('body.flat');
  await visibleTargets(p,bar);
  await resize(p,320,568);
  await p.evaluate(()=>window.ext.restoreContext());
  await p.waitForSelector('body:not(.flat)');
  await frames(p);
  await measureKeys(p);
  assert.ok(await p.evaluate(()=>window.draws>0 && window.before===document.getElementById('settings')));
});
for (const fail of ['asset','gl']) test('flat fallback for unavailable '+fail,async t=>{
  const p=await open(t,{fail});
  assert.equal(await p.isVisible('#stage'),false);
  await visibleTargets(p,bar);
  await p.tap('[data-k=free]');
  await p.waitForSelector('#board');
  await p.tap('#playback');
  await p.waitForSelector('[data-k=add]');
});

const glyphs = {
  up:[-.042094,.281882,.138014],down:[-.040300,.235333,.186508],
  prev:[.126,.275,.132104],next:[.126,.225,.186982]
};
// Independent of the button DOM and framePlan. Infer the lens from the measured
// glass plane and project the actual GLB gold marks through that same camera.
async function measureKeys(p) {
  const result = await p.evaluate(glyphs=>{
    const glass=document.querySelector('#crt').getBoundingClientRect();
    const stage=document.querySelector('#stage').getBoundingClientRect();
    const f=stage.height/(2*Math.tan(window.renderedFov*Math.PI/360));
    if(window.renderedFov !== (stage.height>=1.9*stage.width?16:31)) throw Error('Camera FOV mismatch');
    const u=stage.x+stage.width/2,v=stage.y+stage.height/2;
    const z=.115+f*.384/glass.width;
    const x=-.192-(glass.x-u)*.384/glass.width;
    const y=.698+(glass.y-v)*.384/glass.width;
    return Object.fromEntries(Object.entries(glyphs).map(([key,[px,py,pz]])=>{
      const scale=f/(z-pz-.000244140625);
      const ax=u+(px+.00028993189334869385-x)*scale,ay=v-(py-y)*scale;
      const hit=document.elementFromPoint(ax,ay);
      const target=hit?.closest('[data-key]'), r=target?.getBoundingClientRect();
      return [key,{x:ax,y:ay,hit:target?.dataset.key,margin:r?Math.min(ax-r.left,r.right-ax,ay-r.top,r.bottom-ay):0}];
    }));
  },glyphs);
  for (const [key,pt] of Object.entries(result)) {
    assert.equal(pt.hit,key,JSON.stringify({key,pt}));
    assert.ok(pt.margin>=3,JSON.stringify({key,pt}));
  }
  return result;
}
test('the four actual printed arrows accept natural taps, preserve focus and open the same live CRT',async t=>{
  const p=await open(t);
  await p.evaluate(()=>{
    window.original = document.getElementById('crt');
    for (let i=0;i<12;i++) window.synthetic.rows.push({id:'fake'+i,title:'Fixture '+i,time:'06:30',enabled:false});
    window.momPlay(null);
  });
  await p.waitForSelector('#board');
  await p.tap('#playback');
  await p.waitForSelector('[data-k="open:fake0"]');
  const report=[];
  for (const [w,h,cut] of [...framesToCheck,[390,844,'54px 20px 32px 20px']]) {
    await resize(p,w,h);
    await p.locator('#app').evaluate((el,inset)=>{el.style.inset=inset},cut||'');
    await frames(p);
    assert.ok(await p.isVisible('#stage'));
    const points=await measureKeys(p);
    const tap=async id=>{
      const pt=points[id];
      await p.touchscreen.tap(Math.round(pt.x),Math.round(pt.y));
      await frames(p);
    };
    const panel=p.locator('.ms-panel');
    const scroll=()=>panel.evaluate(el=>el.scrollTop);
    const section=()=>p.locator('.ms-rail [aria-selected="true"]').getAttribute('data-k');
    await panel.evaluate(el=>el.scrollTop=0);
    assert.equal(await section(),'tab:clock');
    const drift = await panel.evaluate(el=>el.scrollWidth-el.clientWidth);
    assert.equal(drift,0,w+'x'+h+' list width');
    if(w===320 && h===568) {
      await visibleTargets(p,bar+',.ms-panel .rem:first-of-type button,[data-k="open:fake0"]');
      const sub=await p.locator('.ms-sub').boundingBox();
      const first=await p.locator('[data-k="open:fake0"]').boundingBox();
      assert.ok(sub.height>=23 && first.y+first.height<=sub.y+1,JSON.stringify({first,sub}));
    }
    await shot(p,cut?'notch-list':w+'x'+h+'-list');
    await tap('down');
    assert.equal(await scroll(),64);
    await tap('up');
    assert.equal(await scroll(),0);
    await tap('next');
    assert.equal(await section(),'tab:devices');
    assert.equal(await panel.evaluate(el=>el.scrollWidth-el.clientWidth),0,w+'x'+h+' device panel');
    if(w===568 || w===390) await shot(p,w+'x'+h+'-devices');
    await tap('prev');
    assert.equal(await section(),'tab:clock');
    assert.ok(await p.evaluate(()=>window.original === document.getElementById('crt')));
    report.push({w,h,cut,points,scroll:[0,64,0],tabs:['clock','devices','clock']});
  }
  if(output) await writeFile(resolve(output,'alarm-physical-taps.json'),JSON.stringify(report,null,2));
  const down=(await measureKeys(p)).down;
  await p.mouse.move(down.x,down.y);
  await p.mouse.down();
  await p.waitForSelector('[data-key=down].pressed');
  await shot(p,'pressed');
  await p.mouse.up();
  assert.equal(await p.locator('.ck.pressed').count(),0);
  await p.tap('#expand');
  await p.waitForSelector('#app.expanded');
  await p.tap('#expand');
  await p.waitForSelector('#app.integrated');
  assert.ok(await p.evaluate(()=>window.original === document.getElementById('crt')));
});
