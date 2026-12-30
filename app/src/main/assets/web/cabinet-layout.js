// Stage coordinates are CSS pixels; GPU pixel ratio does not affect picking.
export const GLASS = {x0: -.192, x1: .192, y0: .368, y1: .698, z: .115};   // inner edge of the black bezel
export const KEYS = {                                                      // hit rects on the keycap faces
 up:   {x: -.044, y: .270, w: .060, h: .044, z: .065},
 down: {x: -.044, y: .214, w: .060, h: .044, z: .065},
 prev: {x: .150,  y: .256, w: .160, h: .044, z: .065},
 next: {x: .150,  y: .198, w: .160, h: .044, z: .065},
};

export const FOV = 31;
const GAP = 12.5; // half a pixel beyond the 12px clearance for fractional layouts
export function framePlan(width, height, {min, max}) {
  if (!(width > 2 * GAP && height > 2 * GAP)) return null;
  const focal = height / (2 * Math.tan(FOV * Math.PI / 360));
  const x = (max.x + min.x) / 2, y = (max.y + min.y) / 2;
  const distance = focal * Math.max((max.x - min.x) / (width - 2 * GAP), (max.y - min.y) / (height - 2 * GAP));
  if (!(distance > 0 && Number.isFinite(distance))) return null;
  const z = max.z + distance;
  const project = (px, py, pz) => [width / 2 + (px - x) * focal / (z - pz), height / 2 - (py - y) * focal / (z - pz)];
  const rect = (cx, cy, cz, w, h, minimum = 0) => {
    const [u, v] = project(cx, cy, cz), scale = focal / (z - cz);
    const rw = Math.max(minimum, w * scale), rh = Math.max(minimum, h * scale);
    return {left: u - rw / 2, top: v - rh / 2, width: rw, height: rh};
  };
  const {x0, x1, y0, y1} = GLASS;
  const screen = rect((x0 + x1) / 2, (y0 + y1) / 2, GLASS.z, x1 - x0, y1 - y0);
  const keys = Object.fromEntries(Object.entries(KEYS).map(([id,k]) => [id, rect(k.x,k.y,k.z,k.w,k.h,44)]));
  const boxes = [screen, ...Object.values(keys)];
  const inside = a => a.left >= 0 && a.top >= 0 && a.left + a.width <= width && a.top + a.height <= height;
  const apart = (a,b) => a.left + a.width + 2 <= b.left || b.left + b.width + 2 <= a.left ||
    a.top + a.height + 2 <= b.top || b.top + b.height + 2 <= a.top;
  const integrated = screen.width >= 320 && screen.height >= 300 &&
    boxes.every((a,i) => inside(a) && boxes.slice(0,i).every(b => apart(a,b)));
  return {x,y,z,near: Math.min(.05, distance / 2),far: z - min.z + 2,screen,keys,project,integrated};
}
