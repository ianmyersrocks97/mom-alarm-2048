import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {framePlan,profile,KEYS} from '../app/src/main/assets/web/cabinet-layout.js';

const data = await readFile(new URL('../app/src/main/assets/web/model/console.glb', import.meta.url));
const end = 20 + data.readUInt32LE(12);
const gltf = JSON.parse(data.subarray(20,end));
assert.equal(gltf.nodes.length,1);
const [node] = gltf.nodes;
assert.ok(!node.rotation && !node.matrix && !node.scale);
const position = gltf.accessors[gltf.meshes[node.mesh].primitives[0].attributes.POSITION];
const view = gltf.bufferViews[position.bufferView];
assert.equal(position.componentType,5126);
assert.equal(position.count,181946);
const min = {x:Infinity,y:Infinity,z:Infinity}, max = {x:-Infinity,y:-Infinity,z:-Infinity};
const vertices = new Float64Array(position.count * 3);
for (let i=0;i<position.count;i++) {
  for (let j=0;j<3;j++) {
    const offset = end + 8 + (view.byteOffset||0) + (position.byteOffset||0) + i*(view.byteStride||12)+4*j;
    const value = vertices[3*i+j] = data.readFloatLE(offset) + node.translation[j];
    const axis = 'xyz'[j];
    min[axis] = Math.min(value, min[axis]);
    max[axis] = Math.max(value, max[axis]);
  }
}
const bounds = profile({min,max},add => {
  for (let i=0; i<vertices.length; i+=3) add(vertices[i],vertices[i+1],vertices[i+2]);
});
const anchors = Object.fromEntries(Object.entries(KEYS).map(([id,k]) =>
  [id,{...k,x:k.x+node.translation[0],y:k.y+node.translation[1],z:k.z+node.translation[2]}]));
test('the transformed GLB including its sides, base, and top clears every stage edge',async()=>{
  const rows=[];
  const sizes = [[320,160],[320,248],[360,280],[360,364],[390,387],[412,424],[320,542],
    [249.906,268],[249.906,222],[272.797,338],[620,1250],[320,568],[390,844],[620,320],
    [320,480],[360,640],[360,800],[412,915],[320,1050],[568,320],[620,390],[370,568],[340,285],
    [350,758],[360,255],[303,466],[390,763],[412,820],[390,740],[390,741],[390,742],
    [250,440],[260,450],[270,475],[474,262],[620,1239],[620,1240],[320,607],[320,608]];
  for (const [width,height] of sizes) {
    const plan = framePlan(width,height,bounds,anchors);
    assert.ok(plan.near>0 && plan.z-max.z>plan.near && plan.far>plan.z-min.z);
    let expandGap=Infinity,gap=Infinity,xMin=width,xMax=0,yMin=height,yMax=0;
    for (let i=0;i<vertices.length;i+=3) {
      const [x,y] = plan.project(vertices[i],vertices[i+1],vertices[i+2]);
      gap = Math.min(gap,x,width-x,y,height-y);
      expandGap = Math.min(expandGap,Math.max(width-52-x, y-52));
      xMin=Math.min(xMin,x);xMax=Math.max(xMax,x);
      yMin=Math.min(yMin,y);yMax=Math.max(yMax,y);
    }
    assert.ok(gap>=3-1e-7,JSON.stringify({width,height,gap}));
    assert.equal(plan.fov,height>=1.9*width?16:31);
    if(plan.integrated) assert.ok(expandGap>=1,JSON.stringify({width,height,expandGap}));
    if(width>=320 && height>=width*1.9) assert.ok(width-(xMax-xMin)<8,JSON.stringify({width,height,xMin,xMax}));
    if (width >= 260 && height >= 255) assert.equal(plan.integrated,true,JSON.stringify({width,height}));
    if (width<=412 && height>=width*1.5) assert.ok((xMax-xMin)/width>=.8,JSON.stringify({width,height,xMin,xMax}));
    rows.push({width,height,fov:plan.fov,expandGap,vertices:position.count,clipped:0,caseWidth:xMax-xMin,caseHeight:yMax-yMin,
      edge:[xMin,yMin,width-xMax,height-yMax],glass:plan.screen,integrated:plan.integrated,keys:plan.keys});
  }
  if (process.env.CABINET_EVIDENCE) await writeFile(resolve(process.env.CABINET_EVIDENCE,'alarm-vertices.json'),JSON.stringify(rows,null,2));
});
test('console keys are disjoint and usable before integrated mode is allowed',()=>{
  let yes = 0, no = 0;
  for (let w=250;w<=620;w+=10) for (let h=160;h<=1600;h+=10) {
    const plan = framePlan(w,h,bounds,anchors);
    if (!plan.integrated) { no++; continue; }
    yes++;
    const boxes = [plan.screen,...Object.values(plan.keys)];
    for (const [id,anchor] of Object.entries(anchors)) {
      const r=plan.keys[id], [x,y]=plan.project(anchor.x,anchor.y,anchor.z);
      assert.ok(x>=r.left+3 && y>=r.top+3 && x<=r.left+r.width-3 && y<=r.top+r.height-3,id);
    }
    for (const [i,a] of boxes.entries()) {
      assert.ok(a.width>=44 && a.height>=44 && a.left>=0 && a.top>=0 && a.left+a.width<=w && a.top+a.height<=h);
      for (const b of boxes.slice(i+1)) assert.ok(a.left+a.width<=b.left || b.left+b.width<=a.left ||
        a.top+a.height<=b.top || b.top+b.height<=a.top);
    }
  }
  assert.ok(no && yes);
  for (const bad of [0,-1,1,6,NaN]) {
    assert.equal(framePlan(390,bad,bounds),null);
    assert.equal(framePlan(bad,480,bounds),null);
  }
});
