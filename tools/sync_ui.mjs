// Re-sync lane V's wordless settings UI (and the shared timing module it imports) into the APK's web assets.
//   node tools/sync_ui.mjs <site worktree root>      e.g. D:/myr5-work/2048-web  (after w/2048-visual merged)  or  D:/myr5-work/2048-visual
// Copies <root>/apps/alarm/ui/*  -> app/src/main/assets/web/ui/   (not the demo page or the fake adapter)
//        <root>/apps/alarm/stages.js -> app/src/main/assets/web/stages.js   (ui imports ../stages.js: STAGE_AT, REPEAT_S, HOLD_MS)
// Then rebuild: gradlew.bat --no-daemon testDebugUnitTest assembleDebug
import { cpSync, existsSync, mkdirSync, readdirSync, rmSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = process.argv[2];
if (!root) { console.error('usage: node tools/sync_ui.mjs <site worktree root>'); process.exit(2); }
const src = resolve(root, 'apps/alarm');
const web = resolve(dirname(fileURLToPath(import.meta.url)), '../app/src/main/assets/web');
if (!existsSync(join(src, 'ui/settings.js')) || !existsSync(join(src, 'stages.js'))) { console.error(`no apps/alarm/ui/settings.js + stages.js under ${root}`); process.exit(1); }
const skip = new Set(['demo.html', 'fake-adapter.js']);
rmSync(join(web, 'ui'), { recursive: true, force: true });
mkdirSync(join(web, 'ui'), { recursive: true });
for (const f of readdirSync(join(src, 'ui'))) if (!skip.has(f)) cpSync(join(src, 'ui', f), join(web, 'ui', f));
cpSync(join(src, 'stages.js'), join(web, 'stages.js'));
console.log(`synced ${readdirSync(join(web, 'ui')).length} ui files + stages.js from ${src}`);
