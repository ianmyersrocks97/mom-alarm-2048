import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {framePlan} from '../app/src/main/assets/web/cabinet-layout.js';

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
const bounds = {min,max};
test('the transformed GLB including its sides, base, and top clears every stage edge',()=>{
  const sizes = [[320,160],[320,248],[360,280],[360,364],[390,387],[412,424],[320,542],
    [249.906,268],[249.906,222],[272.797,338],[620,1250],[320,568],[390,844],[620,320]];
  for (const [width,height] of sizes) {
    const plan = framePlan(width,height,bounds);
    assert.ok(plan.near>0 && plan.z-max.z>plan.near && plan.far>plan.z-min.z);
    let gap=Infinity;
    for (let i=0;i<vertices.length;i+=3) {
      const [x,y] = plan.project(vertices[i],vertices[i+1],vertices[i+2]);
      gap = Math.min(gap,x,width-x,y,height-y);
    }
    assert.ok(gap>=12,JSON.stringify({width,height,gap}));
    if (width <= 390 || height <= 320) assert.equal(plan.integrated,false);
  }
});
test('console keys are disjoint and usable before integrated mode is allowed',()=>{
  let yes = 0, no = 0;
  for (let w=260;w<=620;w+=10) for (let h=160;h<=1600;h+=10) {
    const plan = framePlan(w,h,bounds);
    if (!plan.integrated) { no++; continue; }
    yes++;
    const boxes = [plan.screen,...Object.values(plan.keys)];
    for (const [i,a] of boxes.entries()) {
      assert.ok(a.width>=44 && a.height>=44 && a.left>=0 && a.top>=0 && a.left+a.width<=w && a.top+a.height<=h);
      for (const b of boxes.slice(i+1)) assert.ok(a.left+a.width<=b.left || b.left+b.width<=a.left ||
        a.top+a.height<=b.top || b.top+b.height<=a.top);
    }
  }
  assert.ok(no && yes);
  for (const bad of [0,-1,1,24,NaN]) {
    assert.equal(framePlan(390,bad,bounds),null);
    assert.equal(framePlan(bad,480,bounds),null);
  }
});
