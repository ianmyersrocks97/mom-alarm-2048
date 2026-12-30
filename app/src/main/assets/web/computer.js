// Mini-computer stage for the MOM 2048 Alarm app (APK copy: bare `three` imports + model/console.glb; keep in step with the site's apps/alarm/computer.js).
// SOURCE (verbatim copies, marked below): D:/myr5-work/coach-run-hud-1029 @ 16618a6109a6aefb48bf3fae1441f436c431d279
//   modules/rooms/reminders-computer.mjs  (Coach Reminders mini-computer; asset pod/rooms/console.glb, 9885132 bytes)
// Reused: MODEL_* constants, prepareCabinet (+ mirrored lower arrow, dimmable endpoints), makeCords, releaseObject. screenProjection/matrix3d dropped: the camera now looks straight at the glass.
// projection maths. NOT imported: Coach sign-in, reminder form, power toggle, key overlays, rotation (D04: alarm time is the only setting).
import * as THREE from 'three';
import {GLTFLoader} from 'three/addons/loaders/GLTFLoader.js';
// WEB PORT: bare imports -> vendored relative paths; model URL relative to this file; context-restore + visibility redraw (the scene is static: no render loop).

// ---- verbatim from reminders-computer.mjs ----
const MODEL_CENTER=new THREE.Vector3(0,.515,.10668);

const keyLive={prev:{value:1},next:{value:1}};
function prepareCabinet(root){
 root.traverse(node=>{if(!node.isMesh)return;for(const mat of [].concat(node.material||[])){
  mat.onBeforeCompile=shader=>{
   shader.uniforms.uPrev=keyLive.prev;shader.uniforms.uNext=keyLive.next;
   shader.vertexShader='varying vec3 vCabinetPoint;\n'+shader.vertexShader.replace('#include <begin_vertex>','#include <begin_vertex>\nvCabinetPoint=position;');
   shader.fragmentShader='varying vec3 vCabinetPoint;\nuniform float uPrev;uniform float uNext;\nfloat cabinetLine(vec2 p,vec2 a,vec2 b){vec2 d=b-a;return length(p-a-d*clamp(dot(p-a,d)/dot(d,d),0.,1.));}\n'+shader.fragmentShader.replace('#include <map_fragment>',`#include <map_fragment>
    if(vCabinetPoint.x>.015&&vCabinetPoint.x<.245&&vCabinetPoint.y>.17&&vCabinetPoint.y<.37&&vCabinetPoint.z>.055){
     vec2 p=vCabinetPoint.xy;float d=1.;
     for(int i=0;i<2;i++){float y=.225+float(i)*.05;float m=i==0?1.:0.; // lower arrow (i=0) is mirrored: it bends down and ends pointing right
      float xa=mix(.145,.107,m),xb=mix(.107,.145,m),xh=mix(.119,.133,m);
      d=min(d,cabinetLine(p,vec2(xa,y+.016),vec2(xa,y)));
      d=min(d,cabinetLine(p,vec2(xa,y),vec2(xb,y)));
      d=min(d,cabinetLine(p,vec2(xb,y),vec2(xh,y+.012)));
      d=min(d,cabinetLine(p,vec2(xb,y),vec2(xh,y-.012)));
     }
     float ink=1.-smoothstep(.001,.0025,d);float grain=.0015*sin(p.y*5800.);
     float printMask=step(.075,p.x)*step(p.x,.235)*(step(.205,p.y)*step(p.y,.245)+step(.255,p.y)*step(p.y,.295));
     float live=p.y<.25?uNext:uPrev; // first/last tab: that key's arrow is visibly dimmed
     diffuseColor.rgb=mix(diffuseColor.rgb,vec3(.012,.009,.015)+grain,printMask);
     diffuseColor.rgb=mix(diffuseColor.rgb,vec3(.66,.51,.27)*mix(.3,1.,live),ink);
    }`);
  };mat.customProgramCacheKey=()=>'reminders-icon-keycaps-v2';mat.needsUpdate=true;
 }});
}

function releaseObject(root){
 const geometries=new Set(),materials=new Set(),textures=new Set(),images=new Set();
 root?.traverse?.(node=>{
  if(node.geometry)geometries.add(node.geometry);
  for(const material of [].concat(node.material||[]))if(material){materials.add(material);for(const value of Object.values(material))if(value?.isTexture)textures.add(value);}
 });
 for(const texture of textures){const image=texture.source?.data??texture.image;if(image&&typeof image.close==='function')images.add(image);texture.dispose();}
 for(const geometry of geometries)geometry.dispose();for(const material of materials)material.dispose();
 for(const image of images)try{image.close();}catch{}
}
function makeCords(scene){
 const colors=[0x52e4ff,0xff45d5,0xffc95c,0x9d78ff,0x52e4ff,0xff45d5,0xffc95c,0x4cc9e8,0xff6eac,0xa38aff,0xf3a765,0x53dfca,0x8cd6ff];
 const paths=[
  [[-.22,1.02,-.28],[-.35,.92,-.32],[-.4,.75,-.34],[-.31,.65,-.32],[-.29,.55,-.31],[-.39,.47,-.34],[-.37,.3,-.32],[-.29,.12,-.31]],
  [[.22,1,-.27],[.34,.9,-.32],[.4,.73,-.34],[.31,.63,-.32],[.29,.52,-.31],[.4,.43,-.34],[.37,.27,-.32],[.3,.08,-.31]],
  [[-.2,.83,-.32],[-.34,.78,-.35],[-.41,.67,-.36],[-.36,.59,-.34],[-.29,.64,-.32],[-.36,.72,-.34],[-.43,.63,-.36],[-.39,.48,-.34],[-.34,.23,-.31]],
  [[.2,.78,-.32],[.34,.73,-.35],[.42,.64,-.36],[.36,.55,-.34],[.29,.6,-.32],[.37,.69,-.34],[.44,.59,-.36],[.4,.42,-.34],[.34,.19,-.31]],
  [[-.3,.98,-.36],[-.43,.88,-.38],[-.42,.79,-.38],[-.32,.84,-.36],[-.26,.77,-.34],[-.42,.69,-.38],[-.44,.56,-.38],[-.33,.5,-.35]],
  [[.3,.96,-.36],[.43,.86,-.38],[.42,.77,-.38],[.32,.82,-.36],[.26,.74,-.34],[.43,.65,-.38],[.45,.51,-.38],[.34,.45,-.35]],
  [[-.48,1.08,-.42],[-.25,1.12,-.43],[0,1.06,-.44],[.24,1.12,-.43],[.48,1.04,-.42],[.4,.94,-.42],[.18,.98,-.43],[-.05,.93,-.43],[-.3,.99,-.42],[-.48,.9,-.42]],
  [[-.49,-.08,-.42],[-.28,-.14,-.43],[-.05,-.07,-.44],[.19,-.14,-.43],[.46,-.05,-.42],[.4,.05,-.42],[.16,-.01,-.43],[-.1,.06,-.43],[-.35,.01,-.42],[-.49,.12,-.42]],
  [[-.5,.74,-.45],[-.42,.98,-.46],[-.26,1.07,-.47],[-.15,.98,-.46],[-.3,.83,-.45],[-.45,.61,-.46],[-.43,.42,-.47],[-.25,.34,-.46],[-.14,.43,-.45],[-.35,.64,-.46],[-.5,.74,-.45]],
  [[.5,.71,-.45],[.42,.95,-.46],[.26,1.04,-.47],[.15,.95,-.46],[.3,.8,-.45],[.45,.58,-.46],[.43,.39,-.47],[.25,.31,-.46],[.14,.4,-.45],[.35,.61,-.46],[.5,.71,-.45]],
  [[-.48,1.03,-.5],[-.34,.94,-.51],[-.18,.82,-.52],[0,.66,-.52],[.18,.49,-.51],[.34,.31,-.51],[.49,.12,-.5]],
  [[.48,1.02,-.5],[.34,.91,-.51],[.18,.78,-.52],[0,.63,-.52],[-.18,.46,-.51],[-.34,.28,-.51],[-.49,.1,-.5]],
  [[-.52,.28,-.48],[-.36,.39,-.49],[-.18,.47,-.5],[0,.53,-.51],[.2,.61,-.5],[.38,.72,-.49],[.52,.86,-.48]]
 ];
 const radii=[.0032,.0038,.0028,.0034,.0026,.003,.0035,.0028,.0042,.003,.0028,.0036,.0034];
 if(paths.length!==colors.length||paths.length!==radii.length||radii.some(radius=>!Number.isFinite(radius)||radius<=0||radius>.01))throw new Error('Invalid Reminders cable layout.');
 for(let i=0;i<paths.length;i++){
  const points=paths[i].map(point=>new THREE.Vector3(...point));
  const curve=new THREE.CatmullRomCurve3(points,false,'centripetal');
  const radius=radii[i];
  const mesh=new THREE.Mesh(new THREE.TubeGeometry(curve,48,radius,5,false),new THREE.MeshBasicMaterial({color:colors[i],transparent:true,opacity:.72,depthWrite:false}));
  mesh.renderOrder=-1;scene.add(mesh);
 }
}

// ---- end verbatim ----


// ---- CRT mount: straight-on camera, plain rects (no matrix3d) ----
// Model-space rects, measured from a straight-on render of console.glb (see tools notes in the lead's report).
import {framePlan, profile, KEYS} from './cabinet-layout.js';

export async function mountComputer(stage, els) {
 const canvas = stage.querySelector('canvas'), app = stage.parentElement;
 const scene = new THREE.Scene(), events = new AbortController();
 const {signal} = events;
 let renderer, ro, frame = 0, lost = false;
 const dispose = () => {
  events.abort(); cancelAnimationFrame(frame); ro?.disconnect();
  releaseObject(scene); renderer?.dispose();
 };
 try {
  const res = await fetch('model/console.glb');
  if (!res.ok) throw Error('console asset unavailable');
  const manager = new THREE.LoadingManager();
  manager.setURLModifier(url => { if (/^(?:data:|blob:)/i.test(url)) return url; throw Error('external dependency'); });
  const parsed = (await new GLTFLoader(manager).parseAsync(await res.arrayBuffer(), '')).scene;
  prepareCabinet(parsed);
  const model = new THREE.Group();
  model.position.copy(MODEL_CENTER); parsed.position.sub(MODEL_CENTER); model.add(parsed); scene.add(model);
  model.updateMatrixWorld(true);
  // Fit the actual transformed geometry once. Decorative cords have their own framing.
  const box = new THREE.Box3().setFromObject(model, true);
  if (box.isEmpty()) throw Error('empty cabinet');
  const v = new THREE.Vector3();
  let face;
  const bounds = profile(box, add => {
   model.traverse(node => {
    if (!node.isMesh) return;
    face ??= node;
    const count = node.geometry.attributes.position.count;
    for (let i=0;i<count;i++) {
     node.getVertexPosition(i,v).applyMatrix4(node.matrixWorld);
     add(v.x,v.y,v.z);
    }
   });
  });
  const points = Object.fromEntries(Object.entries(KEYS).map(([id,p]) => {
   v.set(p.x,p.y,p.z).applyMatrix4(face.matrixWorld);
   return [id,{...p,x:v.x,y:v.y,z:v.z}];
  }));
  makeCords(scene);
  renderer = new THREE.WebGLRenderer({canvas, alpha: true, antialias: true, powerPreference: 'low-power'});
  renderer.outputColorSpace = THREE.SRGBColorSpace; renderer.setClearColor(0, 0);
  scene.add(new THREE.HemisphereLight(0xe8f8ff, 0x241532, 2.1));
  const key = new THREE.DirectionalLight(0xffedcf, 2.5); key.position.set(-1.5, 2, 2.5); scene.add(key);
  const camera = new THREE.PerspectiveCamera();
  const place = (el,r) => {
   for (const prop of ['left','top','width','height']) el.style[prop] = r[prop].toFixed(2) + 'px';
  };
  function draw() {
   frame = 0;
   if (signal.aborted || lost || document.hidden) return;
   const room = app.getBoundingClientRect();
   const plan = framePlan(room.width,room.height,bounds,points);
   const integrated = !!plan?.integrated && !app.matches('.playing,.expanded,.ringing,.editing,.small');
   app.classList.toggle('integrated',integrated);
   app.classList.toggle('no-fit',!plan?.integrated);
   if (!integrated) return;
   const {width,height} = room;
   app.classList.toggle('compact-crt',plan.screen.width < 316 || plan.screen.height < 300);
   app.classList.toggle('short-crt',plan.screen.height < 190);
   app.classList.toggle('tiny-crt',plan.screen.height < 151 || plan.screen.width < 180);
   app.classList.toggle('mini-crt',plan.screen.height < 96 || plan.screen.width < 115);
   const dpr = Math.min(devicePixelRatio || 1, 1.5);
   if (renderer.getPixelRatio() !== dpr) renderer.setPixelRatio(dpr);
   if (canvas.width !== Math.floor(width * dpr) || canvas.height !== Math.floor(height * dpr)) renderer.setSize(width, height, false);
   // Three rounds the viewport but floors the drawing buffer. Match those two
   // exactly at fractional DPR so the top and right edges keep the full inset.
   renderer.setViewport(0, 0, canvas.width / dpr, canvas.height / dpr);
   camera.fov = plan.fov; camera.aspect = width / height; camera.near = plan.near; camera.far = plan.far;
   camera.position.set(plan.x, plan.y, plan.z); camera.lookAt(plan.x, plan.y, bounds.min.z);
   camera.updateProjectionMatrix(); camera.updateMatrixWorld();
   renderer.render(scene, camera);
   place(els.crt,plan.screen);
   for (const [id,r] of Object.entries(plan.keys)) {
    const el = els[id];
    place(el,r);
    el.style.setProperty('--gx',(r.cx-r.left)+'px');
    el.style.setProperty('--gy',(r.cy-r.top)+'px');
    el.style.setProperty('--gw',r.faceW+'px');
    el.style.setProperty('--gh',r.faceH+'px');
   }
  }
  const queue = () => { if (!frame && !signal.aborted) frame = requestAnimationFrame(draw); };
  ro = new ResizeObserver(queue); ro.observe(app); ro.observe(stage);
  document.fonts?.ready.then(queue);
  document.addEventListener('visibilitychange',queue,{signal});
  window.visualViewport?.addEventListener('resize',queue,{signal});
  window.addEventListener('resize',queue,{signal});
  canvas.addEventListener('webglcontextlost',e => {
   e.preventDefault(); lost = true; app.classList.remove('integrated'); document.body.classList.add('flat');
  },{signal});
  canvas.addEventListener('webglcontextrestored',() => {
   lost = false; document.body.classList.remove('flat'); queue();
  },{signal});
  draw();
  return {ok:true, dispose, layout:queue,
   setKeys(prevOk,nextOk) {
    if (keyLive.prev.value === +prevOk && keyLive.next.value === +nextOk) return;
    keyLive.prev.value = +prevOk; keyLive.next.value = +nextOk; queue();
   }};
 } catch (error) {
  dispose();
  console.warn('3D computer unavailable', error);
  return {ok:false,dispose() {}};
 }
}
