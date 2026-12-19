import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  nameUuidFromString,
  getFolderRegistryRowId,
  escapeTagField,
  unescapeTagField,
  hexToComposeColorBigInt,
  composeColorBigIntToCss,
  parseInkStrokesJson,
  stringifyInkStrokesJson,
  serializeNotebookPreviewLines,
  deserializeNotebookRow,
  serializeTextBox,
  deserializeTextBox,
  serializeBookRow,
  deserializeBookRow,
  resolveUniqueTitle
} from '../js/codecs.mjs';

test('UUIDv3 matches Java UUID.nameUUIDFromBytes format', () => {
  // Valid RFC 4122 version 3 variant 2 UUID for "graphite_folders_registry_abc"
  const id = getFolderRegistryRowId('abc');
  assert.match(id, /^[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  assert.equal(id, nameUuidFromString('graphite_folders_registry_abc'));
});

test('escapeTagField and unescapeTagField round-trip delimiters', () => {
  const raw = 'Calculus 100%; Part [2]';
  const esc = escapeTagField(raw);
  assert.ok(!esc.includes(';'));
  assert.ok(!esc.includes(']'));
  assert.equal(unescapeTagField(esc), raw);
});

test('64-bit Compose Color.value round-trips losslessly with negative signed longs', () => {
  // 0xFFD50000 in top 32 bits of 64-bit signed Long
  const signedBig = hexToComposeColorBigInt('#FFD50000');
  assert.equal(signedBig < 0n, true);
  const css = composeColorBigIntToCss(signedBig);
  assert.equal(css.hex, '#d50000');
  assert.equal(css.a, 1);

  const json = stringifyInkStrokesJson([
    {
      id: 's1',
      points: [{ x: 10.5, y: 20.25, pressure: 0.75, timestamp: 1000 }],
      baseWidth: 3.6,
      colorHex: '#d50000',
      isFountainPen: true,
      isHighlighter: false
    }
  ]);
  const parsed = parseInkStrokesJson(json);
  assert.equal(parsed.length, 1);
  assert.equal(parsed[0].colorHex, '#d50000');
  assert.equal(parsed[0].isFountainPen, true);
  assert.equal(parsed[0].points[0].x, 10.5);
});

test('TextBox, Notebook preview_lines, and Book rows round-trip', () => {
  const tb = {
    id: 'tb1',
    pageIndex: 2,
    xRatio: 0.25,
    yRatio: 0.4,
    widthRatio: 0.5,
    text: 'Solve dy/dx; test [box]',
    fontSizeSp: 18,
    colorHex: '#1D4ED8',
    isBold: true,
    isItalic: false,
    isUnderline: true,
    isStrikethrough: false,
    textAlign: 'Center',
    isAutoWidth: false,
    fontFamily: 'Serif'
  };
  const decodedTb = deserializeTextBox(serializeTextBox(tb));
  assert.equal(decodedTb.text, tb.text);
  assert.equal(decodedTb.isBold, true);
  assert.equal(decodedTb.pageIndex, 2);

  const nb = {
    id: 'nb1',
    title: 'Diff Eq',
    folderId: 'f1',
    paperStyle: 'CORNELL_A',
    coverTheme: 'AMBER_EMBER',
    isStarred: true,
    isTrashed: false,
    mimeType: 'application/x-graphite',
    pageCount: 3,
    textBoxes: [tb],
    images: [],
    voiceNotes: [],
    strokes: []
  };
  const row = {
    id: 'nb1',
    title: nb.title,
    folder_id: nb.folderId,
    paper_style: nb.paperStyle,
    preview_lines: serializeNotebookPreviewLines(nb),
    strokes_json: '[]',
    updated_at_millis: 1700000000000,
    is_deleted: false,
    version: 1
  };
  const restoredNb = deserializeNotebookRow(row);
  assert.equal(restoredNb.paperStyle, 'CORNELL_A');
  assert.equal(restoredNb.isStarred, true);
  assert.equal(restoredNb.textBoxes[0].text, tb.text);

  const bookRow = serializeBookRow({
    id: 'b1',
    title: 'Linear Algebra',
    progressPercent: 42.5,
    currentPage: 17,
    totalPages: 40,
    bookmarks: [3, 17],
    isFavorite: true
  }, 'user-1');
  const restoredBook = deserializeBookRow(bookRow);
  assert.equal(restoredBook.title, 'Linear Algebra');
  assert.equal(restoredBook.progressPercent, 42.5);
  assert.deepEqual(restoredBook.bookmarks, [3, 17]);
});

test('resolveUniqueTitle suggests <name>(1) when duplicate exists', () => {
  assert.deepEqual(resolveUniqueTitle(['Notes.pdf', 'Notes(1).pdf'], 'Notes.pdf'), {
    exists: true,
    suggested: 'Notes(2).pdf'
  });
  assert.deepEqual(resolveUniqueTitle(['Other.pdf'], 'Fresh.pdf'), {
    exists: false,
    suggested: 'Fresh.pdf'
  });
});

test('all DOM element IDs referenced in appMain.mjs and index.html exist', () => {
  const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  const appHtml = fs.readFileSync(path.join(rootDir, 'app.html'), 'utf8');
  const appJs = fs.readFileSync(path.join(rootDir, 'js', 'appMain.mjs'), 'utf8');
  const htmlIds = new Set([...appHtml.matchAll(/id="([^"]+)"/g)].map((m) => m[1]));
  const refs = [...new Set([...appJs.matchAll(/\bel\('([^']+)'\)/g)].map((m) => m[1]))];
  const missing = refs.filter((id) => !htmlIds.has(id));
  assert.deepEqual(missing, []);

  const landingHtml = fs.readFileSync(path.join(rootDir, 'index.html'), 'utf8');
  const landingIds = new Set([...landingHtml.matchAll(/id="([^"]+)"/g)].map((m) => m[1]));
  const landingRefs = [...new Set([...landingHtml.matchAll(/getElementById\('([^']+)'\)/g)].map((m) => m[1]))];
  assert.deepEqual(landingRefs.filter((id) => !landingIds.has(id)), []);
});
