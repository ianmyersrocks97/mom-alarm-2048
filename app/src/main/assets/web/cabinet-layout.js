// CSS-pixel projection. Key positions are actual console.glb glyph/triangle intersections,
// before the tiny node translation. The upper and lower rows have very different depths.
export const GLASS = {x0: -.192, x1: .192, y0: .368, y1: .698, z: .115};
export const KEYS = {
  up:   {x: -.042094, y: .281882, z: .138014, w: .060, h: .044},
  down: {x: -.040300, y: .235333, z: .186508, w: .060, h: .044},
  prev: {x:  .126, y: .275, z: .132104, w: .142, h: .044},
  next: {x:  .126, y: .225, z: .186982, w: .142, h: .044},
};
const GAP = 3, TARGET = 44;
// Expand is 8 px from the top right. Keep its square clear even after rasterization.
const EXPAND = 8 + TARGET + 2.5;
const clamp = (value, lo, hi) => Math.min(hi, Math.max(lo, value));

// Scan the transformed GLB once. Each slice keeps its nearest z and actual XY extrema.
// Unlike a single enclosing box, the antenna does not inherit the depth of the keyboard.
export function profile({min,max}, visit) {
  const slices = new Array(128), rows = new Array(128);
  const rowScale = rows.length / (max.y - min.y || 1);
  const scale = slices.length / (max.z - min.z || 1);
  visit((x,y,z) => {
    const i = clamp(Math.floor((z - min.z) * scale), 0, slices.length - 1);
    const s = slices[i] ??= {x0:x,x1:x,y0:y,y1:y,z};
    s.x0 = Math.min(x,s.x0); s.x1 = Math.max(x,s.x1);
    s.y0 = Math.min(y,s.y0); s.y1 = Math.max(y,s.y1);
    s.z = Math.max(s.z,z);
    // Keep antenna and dish separate from the full-width keyboard and cabinet.
    const row = clamp(Math.floor((y - min.y) * rowScale),0,rows.length-1);
    const r = rows[row] ??= {x,y,z};
    r.x = Math.max(r.x,x); r.y = Math.max(r.y,y); r.z = Math.max(r.z,z);
  });
  return {min,max,slices:slices.filter(Boolean),rows:rows.filter(Boolean)};
}

export function framePlan(width, height, {min,max,slices,rows}, keyPoints = KEYS) {
  if (!(width > 2 * GAP && height > 2 * GAP)) return null;
  const fov = height >= width * 1.9 ? 16 : 31;
  const focal = height / (2 * Math.tan(fov * Math.PI / 360));
  const sx = (width / 2 - GAP) / focal, sy = (height / 2 - GAP) / focal;
  let x0 = Infinity, x1 = -Infinity, y0 = Infinity, y1 = -Infinity;
  for (const slab of slices ?? [{x0:min.x,x1:max.x,y0:min.y,y1:max.y,z:max.z}]) {
    x0 = Math.min(x0,slab.x0 - slab.z * sx); x1 = Math.max(x1,slab.x1 + slab.z * sx);
    y0 = Math.min(y0,slab.y0 - slab.z * sy); y1 = Math.max(y1,slab.y1 + slab.z * sy);
  }
  const x = (x0+x1) / 2, y = (y0+y1) / 2;
  let z = Math.max((x1-x0) / (2*sx), (y1-y0) / (2*sy));
  const room = Math.min(width,height) > 2 * EXPAND;
  if (room) {
    // A row is clear if its right edge is left of Expand OR its top is below it.
    const dx = focal / (width/2-EXPAND), dy = focal / (height/2-EXPAND);
    for (const r of rows ?? [max]) z = Math.max(z, r.z + Math.min((r.x-x)*dx,(r.y-y)*dy));
  }
  if (!(z > max.z && Number.isFinite(z))) return null;
  const project = (px, py, pz) => [width/2 + (px-x)*focal/(z-pz),height/2 - (py-y)*focal/(z-pz)];
  const [left,top] = project(GLASS.x0,GLASS.y1,GLASS.z);
  const [right,bottom] = project(GLASS.x1,GLASS.y0,GLASS.z);
  const screen = {left,top,width:right-left,height:bottom-top};
  const keys = {};
  for (const [id,p] of Object.entries(keyPoints)) {
    const [cx,cy] = project(p.x,p.y,p.z), scale = focal / (z-p.z);
    const faceW = scale*p.w, faceH = scale*p.h;
    const w = Math.max(TARGET,faceW), h = Math.max(TARGET,faceH);
    keys[id] = {left:cx-w/2,top:cy-h/2,width:w,height:h,cx,cy,faceW,faceH};
  }
  // Enlarge the smaller faces away from their common seam. Even in landscape each
  // key contains its own arrow. Reserve the glass and never steal the adjacent tap.
  for (const [a,b] of [[keys.up,keys.down],[keys.prev,keys.next]]) {
    const split = (a.cy+b.cy)/2;
    a.top = Math.min(a.top,split-1-a.height);
    b.top = Math.max(b.top,split+1);
    screen.height = Math.min(screen.height, a.top-top-1);
  }
  for (const [a,b] of [[keys.up,keys.prev],[keys.down,keys.next]]) {
    const overlap = a.left + a.width + 2 - b.left;
    if (overlap > 0) {
      a.left -= overlap/2;
      b.left += overlap/2;
    }
  }
  const boxes = [screen, ...Object.values(keys)];
  const inside = a => a.left >= 0 && a.top >= 0 && a.left + a.width <= width && a.top + a.height <= height;
  const apart = (a,b) => a.left+a.width+.5 <= b.left || b.left+b.width+.5 <= a.left ||
    a.top+a.height+.5 <= b.top || b.top+b.height+.5 <= a.top;
  const contains = a => a.cx >= a.left+3 && a.cx <= a.left+a.width-3 && a.cy >= a.top+3 && a.cy <= a.top+a.height-3;
  const integrated = room && screen.width >= 89 && screen.height >= 56 && Object.values(keys).every(contains) &&
    boxes.every((a,i) => inside(a) && boxes.slice(0,i).every(b => apart(a,b)));
  return {x,y,z,fov,near:Math.min(.05,(z-max.z)/2),far:z-min.z+2,screen,keys,project,integrated};
}
