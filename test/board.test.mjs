import test from 'node:test';
import assert from 'node:assert/strict';
import {slide, move, newGame, decode, encode, hasLegalMove, VALUE, WIN_TIER, mergeRow} from '../app/src/main/assets/web/board.js';

const seq = (...v) => { let i = 0; return () => v[i++ % v.length]; };
const G = board => ({board, score: 0, moves: 0, over: false});

test('tier 12 is literal 2048 and the target is not lowered', () => {
  assert.equal(WIN_TIER, 12);
  assert.equal(VALUE[WIN_TIER], 2048);
});

test('spawn only produces tiers 5/6 (16/32), never a winning tile', () => {
  for (let i = 0; i < 200; i++) for (const v of newGame().board.flat()) assert.ok(v === 0 || v === 5 || v === 6);
});

test('mergeRow merges once per pair, no chain', () => {
  assert.deepEqual(mergeRow([5, 5, 5, 5], true).row, [6, 6, 0, 0]);
  assert.deepEqual(mergeRow([6, 6, 6, 0], false).row, [0, 0, 6, 7]);
});

test('only a REAL merge into 2048 wins', () => {
  const r = move(G([[11, 11, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 5]]), 'left', seq(0, 0.1));
  assert.equal(r.won, true);
  assert.equal(r.game.board[0][0], 12);
  assert.equal(r.game.score, 2048);
});

test('merging smaller tiles never wins', () => {
  const r = move(G([[10, 10, 0, 0], [11, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 5]]), 'left', seq(0, 0.1));
  assert.equal(r.won, false);
  assert.equal(r.game.board[0][0], 11);
});

test('a non-adjacent tier-11 pair does not win', () => {
  assert.equal(move(G([[11, 5, 11, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]), 'left', seq(0, 0.1)).won, false);
});

test('a snapshot already holding a 2048 tile is rejected, so restoring can never win', () => {
  const g = newGame(); g.board[0][0] = 12;
  assert.equal(decode(encode(g)), null);
});

test('malformed or foreign-schema snapshots are rejected', () => {
  const bad = ['', '{}', 'null', '{"schema":"x"}', JSON.stringify({schema: 'goon-tier-v1', board: [[1]]}),
    JSON.stringify({schema: 'goon-tier-v1', board: [[1, 2, 3, 'x'], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]]})];
  for (const t of bad) assert.equal(decode(t), null, t);
});

test('snapshot round-trips', () => {
  const g = newGame();
  assert.deepEqual(decode(encode(g)).board, g.board);
});

test('no legal move = over, not won', () => {
  const b = [[1, 2, 1, 2], [2, 1, 2, 1], [1, 2, 1, 2], [2, 1, 2, 1]];
  assert.equal(hasLegalMove(b), false);
  assert.equal(decode(encode(G(b))).over, true);
});

test('slide reports merged cells in board coordinates for every direction', () => {
  const b = [[5, 5, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]];
  assert.deepEqual(slide(b, 'right').merged, [[0, 3]]);
  assert.deepEqual(slide(b, 'left').merged, [[0, 0]]);
  const v = [[5, 0, 0, 0], [5, 0, 0, 0], [0, 0, 0, 0], [0, 0, 0, 0]];
  assert.deepEqual(slide(v, 'down').merged, [[3, 0]]);
  assert.deepEqual(slide(v, 'up').merged, [[0, 0]]);
});
