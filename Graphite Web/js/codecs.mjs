import { FOLDER_REGISTRY_PREFIX, BOOK_ROW_PREFIX } from './config.mjs';

/**
 * Standard MD5 in pure JS so UUID.nameUUIDFromBytes matches Android/Java byte-for-byte.
 */
function md5Bytes(inputStr) {
  const utf8 = new TextEncoder().encode(inputStr);
  const bitLen = utf8.length * 8;
  const padLen = ((utf8.length + 8) >>> 6 << 6) + 64;
  const buf = new Uint8Array(padLen);
  buf.set(utf8);
  buf[utf8.length] = 0x80;
  const view = new DataView(buf.buffer);
  view.setUint32(padLen - 8, bitLen >>> 0, true);
  view.setUint32(padLen - 4, Math.floor(bitLen / 0x100000000), true);

  let a0 = 0x67452301;
  let b0 = 0xefcdab89;
  let c0 = 0x98badcfe;
  let d0 = 0x10325476;

  const s = [
    7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
    5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
    4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
    6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
  ];
  const K = new Uint32Array(64);
  for (let i = 0; i < 64; i++) {
    K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 0x100000000) >>> 0;
  }

  for (let offset = 0; offset < padLen; offset += 64) {
    const M = new Uint32Array(16);
    for (let j = 0; j < 16; j++) {
      M[j] = view.getUint32(offset + j * 4, true);
    }
    let A = a0;
    let B = b0;
    let C = c0;
    let D = d0;
    for (let i = 0; i < 64; i++) {
      let F;
      let g;
      if (i < 16) {
        F = (B & C) | (~B & D);
        g = i;
      } else if (i < 32) {
        F = (D & B) | (~D & C);
        g = (5 * i + 1) % 16;
      } else if (i < 48) {
        F = B ^ C ^ D;
        g = (3 * i + 5) % 16;
      } else {
        F = C ^ (B | ~D);
        g = (7 * i) % 16;
      }
      F = (F + A + K[i] + M[g]) >>> 0;
      A = D;
      D = C;
      C = B;
      const rot = s[i];
      B = (B + ((F << rot) | (F >>> (32 - rot)))) >>> 0;
    }
    a0 = (a0 + A) >>> 0;
    b0 = (b0 + B) >>> 0;
    c0 = (c0 + C) >>> 0;
    d0 = (d0 + D) >>> 0;
  }

  const out = new Uint8Array(16);
  const ov = new DataView(out.buffer);
  ov.setUint32(0, a0, true);
  ov.setUint32(4, b0, true);
  ov.setUint32(8, c0, true);
  ov.setUint32(12, d0, true);
  return out;
}

/**
 * Matches java.util.UUID.nameUUIDFromBytes(name.toByteArray(UTF_8)).toString()
 */
export function nameUuidFromString(name) {
  const bytes = md5Bytes(name);
  bytes[6] = (bytes[6] & 0x0f) | 0x30;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export function getFolderRegistryRowId(userId) {
  return nameUuidFromString(`${FOLDER_REGISTRY_PREFIX}${userId}`);
}

export function getBookCloudRowId(userId, bookId) {
  return nameUuidFromString(`${BOOK_ROW_PREFIX}${userId}_${bookId}`);
}

export function escapeTagField(value = '') {
  return String(value)
    .replace(/%/g, '%25')
    .replace(/;/g, '%3B')
    .replace(/\]/g, '%5D');
}

export function unescapeTagField(value = '') {
  return String(value)
    .replace(/%5D/g, ']')
    .replace(/%3B/g, ';')
    .replace(/%25/g, '%');
}

function utf8ToBase64(text = '') {
  const bytes = new TextEncoder().encode(text);
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

function base64ToUtf8(b64 = '') {
  try {
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return new TextDecoder().decode(bytes);
  } catch {
    return b64;
  }
}

/**
 * Jetpack Compose Color.value stores 32-bit ARGB in top 32 bits of an unsigned 64-bit integer.
 * Gson serializes Color.value.toLong() as a signed 64-bit integer (which exceeds JS Number.MAX_SAFE_INTEGER).
 */
export function hexToComposeColorBigInt(hex = '#FF111827') {
  let clean = String(hex).trim().replace(/^#/, '');
  if (clean.length === 6) clean = 'FF' + clean;
  if (clean.length === 3) clean = 'FF' + clean.split('').map((c) => c + c).join('');
  const argb = BigInt('0x' + clean) & 0xffffffffn;
  const u64 = argb << 32n;
  return u64 >= 0x8000000000000000n ? u64 - 0x10000000000000000n : u64;
}

export function composeColorBigIntToCss(rawValue) {
  try {
    const v = BigInt(String(rawValue));
    const u64 = v < 0n ? v + 0x10000000000000000n : v;
    const argb = u64 > 0xffffffffn ? Number((u64 >> 32n) & 0xffffffffn) : Number(u64 & 0xffffffffn);
    const a = ((argb >>> 24) & 0xff) / 255;
    const r = (argb >>> 16) & 0xff;
    const g = (argb >>> 8) & 0xff;
    const b = argb & 0xff;
    return {
      a,
      r,
      g,
      b,
      rgba: `rgba(${r},${g},${b},${Number(a.toFixed(3))})`,
      hex: `#${[r, g, b].map((c) => c.toString(16).padStart(2, '0')).join('')}`
    };
  } catch {
    return { a: 1, r: 17, g: 24, b: 39, rgba: 'rgba(17,24,39,1)', hex: '#111827' };
  }
}

export function parseInkStrokesJson(rawJson) {
  if (!rawJson || typeof rawJson !== 'string') return [];
  const trimmed = rawJson.trim();
  if (!trimmed || trimmed === '[]') return [];
  try {
    // Quote 64-bit signed integer colorArgb before JSON.parse so precision is never lost.
    const safeJson = trimmed.replace(/"colorArgb"\s*:\s*(-?\d+)/g, '"colorArgb":"$1"');
    const arr = JSON.parse(safeJson);
    if (!Array.isArray(arr)) return [];
    return arr.map((s) => {
      const colInfo = composeColorBigIntToCss(s.colorArgb ?? '-16777216');
      return {
        id: s.id || crypto.randomUUID(),
        points: Array.isArray(s.points)
          ? s.points.map((p) => ({
              x: Number(p.x) || 0,
              y: Number(p.y) || 0,
              pressure: typeof p.pressure === 'number' ? p.pressure : 0.65,
              timestamp: Number(p.timestamp) || 0
            }))
          : [],
        baseWidth: Number(s.baseWidth) || 3.2,
        colorArgb: String(s.colorArgb ?? hexToComposeColorBigInt(colInfo.hex)),
        colorHex: colInfo.hex,
        alpha: colInfo.a,
        isHighlighter: Boolean(s.isHighlighter),
        isFountainPen: Boolean(s.isFountainPen)
      };
    });
  } catch {
    return [];
  }
}

export function stringifyInkStrokesJson(strokes = []) {
  const clean = strokes.map((s, idx) => {
    let rawBig = s.colorArgb;
    if (!rawBig) {
      const alphaHex = s.isHighlighter ? '55' : 'FF';
      rawBig = hexToComposeColorBigInt(alphaHex + (s.colorHex || '#111827').replace('#', '').slice(-6)).toString();
    }
    return {
      id: s.id || `s_${idx}`,
      points: (s.points || []).map((p) => ({
        x: Number(p.x.toFixed(2)),
        y: Number(p.y.toFixed(2)),
        pressure: Number((p.pressure ?? 0.65).toFixed(3)),
        timestamp: Math.round(p.timestamp || 0)
      })),
      baseWidth: Number((s.baseWidth || 3.2).toFixed(2)),
      colorArgb: `__BIGINT_${rawBig}__`,
      isHighlighter: Boolean(s.isHighlighter),
      isFountainPen: Boolean(s.isFountainPen)
    };
  });
  return JSON.stringify(clean).replace(/"__BIGINT_(-?\d+)__"/g, '$1');
}

export function parseTagFields(line, prefix) {
  if (!line || !line.startsWith(prefix) || !line.endsWith(']')) return null;
  const payload = line.slice(prefix.length, -1);
  const map = {};
  for (const part of payload.split(';')) {
    const idx = part.indexOf('=');
    if (idx !== -1) {
      map[part.slice(0, idx)] = unescapeTagField(part.slice(idx + 1));
    }
  }
  return map;
}

export function deserializeTextBox(line) {
  if (!line || !line.startsWith('[GRAPHITE_TEXTBOX:') || !line.endsWith(']')) return null;
  const payload = line.slice('[GRAPHITE_TEXTBOX:'.length, -1);
  const map = {};
  for (const part of payload.split(';')) {
    const idx = part.indexOf('=');
    if (idx !== -1) map[part.slice(0, idx)] = part.slice(idx + 1);
  }
  const text = base64ToUtf8(map.text || '');
  if (!text.trim() || text.trim() === '(Empty text box)') return null;
  return {
    id: map.id || crypto.randomUUID(),
    pageIndex: Number.parseInt(map.page ?? '0', 10) || 0,
    xRatio: Number.parseFloat(map.x ?? '0.1') || 0.1,
    yRatio: Number.parseFloat(map.y ?? '0.1') || 0.1,
    widthRatio: Math.min(0.95, Math.max(0.08, Number.parseFloat(map.w ?? '0.4') || 0.4)),
    text,
    fontSizeSp: Number.parseFloat(map.size ?? '16') || 16,
    colorHex: map.col || '#1F1F1F',
    isBold: map.bold === 'true',
    isItalic: map.italic === 'true',
    isUnderline: map.under === 'true',
    isStrikethrough: map.strike === 'true',
    textAlign: map.align || 'Left',
    isAutoWidth: map.autoW === 'true',
    fontFamily: map.font || 'Default'
  };
}

export function serializeTextBox(box) {
  const b64Text = utf8ToBase64(box.text || '');
  return `[GRAPHITE_TEXTBOX:id=${box.id};page=${box.pageIndex ?? 0};x=${box.xRatio ?? 0.1};y=${box.yRatio ?? 0.1};w=${box.widthRatio ?? 0.4};size=${box.fontSizeSp ?? 16};col=${box.colorHex || '#1F1F1F'};bold=${Boolean(box.isBold)};italic=${Boolean(box.isItalic)};under=${Boolean(box.isUnderline)};strike=${Boolean(box.isStrikethrough)};align=${box.textAlign || 'Left'};autoW=${box.isAutoWidth !== false};font=${box.fontFamily || 'Default'};text=${b64Text}]`;
}

export function deserializeImageElement(line) {
  if (!line || !line.startsWith('[GRAPHITE_IMAGE:') || !line.endsWith(']')) return null;
  const payload = line.slice('[GRAPHITE_IMAGE:'.length, -1);
  const map = {};
  for (const part of payload.split(';')) {
    const idx = part.indexOf('=');
    if (idx !== -1) map[part.slice(0, idx)] = part.slice(idx + 1);
  }
  const filePath = base64ToUtf8(map.path || '');
  if (!filePath.trim()) return null;
  return {
    id: map.id || crypto.randomUUID(),
    pageIndex: Number.parseInt(map.page ?? '0', 10) || 0,
    filePath,
    xRatio: Number.parseFloat(map.x ?? '0.25') || 0.25,
    yRatio: Number.parseFloat(map.y ?? '0.25') || 0.25,
    widthRatio: Number.parseFloat(map.w ?? '0.5') || 0.5,
    heightRatio: Number.parseFloat(map.h ?? '0.4') || 0.4,
    rotationDegrees: Number.parseFloat(map.rot ?? '0') || 0,
    opacity: Number.parseFloat(map.op ?? '1') || 1,
    isLocked: map.lock === 'true',
    keepAspectRatio: map.aspect !== 'false',
    isCircleCrop: map.circle === 'true',
    zIndex: Number.parseInt(map.z ?? '0', 10) || 0
  };
}

export function serializeImageElement(img) {
  const b64Path = utf8ToBase64(img.filePath || '');
  return `[GRAPHITE_IMAGE:id=${img.id};page=${img.pageIndex ?? 0};path=${b64Path};x=${img.xRatio ?? 0.25};y=${img.yRatio ?? 0.25};w=${img.widthRatio ?? 0.5};h=${img.heightRatio ?? 0.4};rot=${img.rotationDegrees ?? 0};op=${img.opacity ?? 1};lock=${Boolean(img.isLocked)};aspect=${img.keepAspectRatio !== false};circle=${Boolean(img.isCircleCrop)};z=${img.zIndex ?? 0}]`;
}

export function serializeNotebookPreviewLines(nb, preservedSpecialLines = []) {
  const metaLine = [
    `cover=${escapeTagField(nb.coverTheme || 'CLASSIC_BLUE')}`,
    `star=${nb.isStarred ? 1 : 0}`,
    `trash=${nb.isTrashed ? 1 : 0}`,
    `mime=${escapeTagField(nb.mimeType || 'application/x-graphite')}`,
    `lock=${escapeTagField(nb.lockPassword || '')}`,
    `deletedAt=${nb.deletedAtMillis || 0}`,
    `pageCount=${nb.pageCount || 1}`,
    `template=${escapeTagField(nb.paperStyle || 'RULED')}`,
    `parent=${escapeTagField(nb.folderId || '')}`,
    `coverUrl=${escapeTagField(nb.coverImageDataUrl || '')}`,
    `color=${escapeTagField(nb.noteColor || '')}`,
    `type=${escapeTagField(nb.notebookType || 'STANDARD')}`,
    `fileName=${escapeTagField(nb.originalFileName || '')}`,
    `syncHash=${escapeTagField(nb.attachmentHash || '')}`
  ].join(';');

  const lines = [`[GRAPHITE_META:${metaLine}]`];

  if (Array.isArray(nb.textBoxes)) {
    for (const box of nb.textBoxes) {
      if (box && box.text && box.text.trim()) lines.push(serializeTextBox(box));
    }
  }
  if (Array.isArray(nb.images)) {
    for (const img of nb.images) {
      if (img && img.filePath) lines.push(serializeImageElement(img));
    }
  }
  if (Array.isArray(nb.voiceNotes)) {
    for (const vn of nb.voiceNotes) {
      lines.push(`[GRAPHITE_VOICE:id=${escapeTagField(vn.id)};title=${escapeTagField(vn.title || 'Voice Note')};dur=${vn.durationMs || 0};data=${vn.dataUrl || ''}]`);
    }
  }
  if (nb.mimeType === 'text/keep' && nb.keepPayload) {
    lines.push(`[GRAPHITE_KEEP:${utf8ToBase64(JSON.stringify(nb.keepPayload))}]`);
  }
  if (nb.pdfBase64) {
    lines.push(`[GRAPHITE_DOC:${nb.pdfBase64}]`);
  }
  for (const raw of preservedSpecialLines) {
    if (
      raw.startsWith('[GRAPHITE_DATA:') ||
      raw.startsWith('[GRAPHITE_PAGE_W:')
    ) {
      lines.push(raw);
    }
  }
  return lines;
}

export function deserializeNotebookRow(row) {
  const lines = Array.isArray(row.preview_lines) ? row.preview_lines : [];
  let meta = {};
  const textBoxes = [];
  const images = [];
  const voiceNotes = [];
  const preservedSpecialLines = [];
  let pdfBase64 = null;
  let keepPayload = null;

  for (const line of lines) {
    if (typeof line !== 'string') continue;
    if (line.startsWith('[GRAPHITE_META:')) {
      meta = parseTagFields(line, '[GRAPHITE_META:') || {};
    } else if (line.startsWith('[GRAPHITE_TEXTBOX:')) {
      const box = deserializeTextBox(line);
      if (box) textBoxes.push(box);
    } else if (line.startsWith('[GRAPHITE_IMAGE:')) {
      const img = deserializeImageElement(line);
      if (img) images.push(img);
    } else if (line.startsWith('[GRAPHITE_VOICE:')) {
      const fields = parseTagFields(line, '[GRAPHITE_VOICE:');
      if (fields) {
        voiceNotes.push({
          id: fields.id || crypto.randomUUID(),
          title: fields.title || 'Voice Note',
          durationMs: Number(fields.dur) || 0,
          dataUrl: fields.data || ''
        });
      }
    } else if (line.startsWith('[GRAPHITE_KEEP:') && line.endsWith(']')) {
      try {
        keepPayload = JSON.parse(base64ToUtf8(line.slice('[GRAPHITE_KEEP:'.length, -1)));
      } catch { /* ignore */ }
    } else if (line.startsWith('[GRAPHITE_DOC:') && line.endsWith(']')) {
      pdfBase64 = line.slice('[GRAPHITE_DOC:'.length, -1);
    } else if (line.startsWith('[GRAPHITE_DATA:') || line.startsWith('[GRAPHITE_PAGE_W:')) {
      preservedSpecialLines.push(line);
    }
  }

  return {
    id: row.id,
    title: row.title || 'Untitled Notebook',
    folderId: row.folder_id || meta.parent || null,
    paperStyle: row.paper_style || meta.template || 'RULED',
    coverTheme: meta.cover || 'CLASSIC_BLUE',
    coverImageDataUrl: meta.coverUrl || '',
    noteColor: meta.color || '',
    notebookType: meta.type || 'STANDARD',
    originalFileName: meta.fileName || '',
    mimeType: meta.mime || 'application/x-graphite',
    lockPassword: meta.lock || '',
    isStarred: meta.star === '1',
    isTrashed: meta.trash === '1',
    deletedAtMillis: Number(meta.deletedAt) || 0,
    pageCount: Math.max(1, Number(meta.pageCount) || 1),
    attachmentHash: meta.syncHash || '',
    strokes: parseInkStrokesJson(row.strokes_json),
    textBoxes,
    images,
    voiceNotes,
    keepPayload,
    pdfBase64,
    preservedSpecialLines,
    updatedAtMillis: Number(row.updated_at_millis) || Date.now(),
    isDeleted: Boolean(row.is_deleted),
    version: Number(row.version) || 1
  };
}

export function serializeBookRow(book, userId) {
  const payload = [
    `id=${escapeTagField(book.id)}`,
    `title=${escapeTagField(book.title)}`,
    `author=${escapeTagField(book.author || 'Unknown')}`,
    `category=${escapeTagField(book.category || 'All Books')}`,
    `cover=${escapeTagField(book.coverTheme || 'CLASSIC_BLUE')}`,
    `progress=${book.progressPercent ?? 0}`,
    `chapter=${escapeTagField(book.currentChapter || '')}`,
    `fav=${book.isFavorite ? 1 : 0}`,
    `lastRead=${book.lastReadTimeMillis || 0}`,
    `created=${book.createdAt || Date.now()}`,
    `totalPages=${book.totalPages || 0}`,
    `currentPage=${book.currentPage || 0}`,
    `hasRead=${book.hasBeenRead ? 1 : 0}`,
    `bookmarks=${(book.bookmarks || []).join(',')}`,
    `deleted=${book.isDeleted ? 1 : 0}`,
    `fileName=${escapeTagField(book.originalFileName || '')}`,
    `fileSize=${book.fileSizeBytes || 0}`
  ].join(';');

  return {
    id: getBookCloudRowId(userId, book.id),
    user_id: userId,
    title: book.title || 'Untitled Book',
    folder_id: '__GRAPHITE_BOOK__',
    paper_style: 'BLANK',
    preview_lines: [`[GRAPHITE_BOOK:${payload}]`],
    strokes_json: '[]',
    updated_at_millis: book.updatedAtMillis || Date.now(),
    is_deleted: Boolean(book.isDeleted),
    version: 1
  };
}

export function deserializeBookRow(row) {
  const line = (row.preview_lines || []).find((l) => typeof l === 'string' && l.startsWith('[GRAPHITE_BOOK:'));
  if (!line) return null;
  const f = parseTagFields(line, '[GRAPHITE_BOOK:');
  if (!f || !f.id) return null;
  return {
    id: f.id,
    title: f.title || row.title || 'Untitled Book',
    author: f.author || 'Unknown',
    category: f.category || 'All Books',
    coverTheme: f.cover || 'CLASSIC_BLUE',
    progressPercent: Number.parseFloat(f.progress ?? '0') || 0,
    currentChapter: f.chapter || '',
    isFavorite: f.fav === '1',
    lastReadTimeMillis: Number(f.lastRead) || 0,
    createdAt: Number(f.created) || Date.now(),
    totalPages: Number.parseInt(f.totalPages ?? '0', 10) || 0,
    currentPage: Number.parseInt(f.currentPage ?? '0', 10) || 0,
    hasBeenRead: f.hasRead === '1',
    bookmarks: f.bookmarks ? f.bookmarks.split(',').map((n) => Number.parseInt(n, 10)).filter((n) => !Number.isNaN(n)) : [],
    isDeleted: f.deleted === '1' || Boolean(row.is_deleted),
    originalFileName: f.fileName || '',
    fileSizeBytes: Number(f.fileSize) || 0,
    updatedAtMillis: Number(row.updated_at_millis) || Date.now()
  };
}

export async function sha256Hex(uint8OrStr) {
  const bytes = typeof uint8OrStr === 'string' ? new TextEncoder().encode(uint8OrStr) : uint8OrStr;
  if (globalThis.crypto?.subtle) {
    const hash = await globalThis.crypto.subtle.digest('SHA-256', bytes);
    return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('');
  }
  return Array.from(md5Bytes(typeof uint8OrStr === 'string' ? uint8OrStr : String(uint8OrStr.length)), (b) => b.toString(16).padStart(2, '0')).join('');
}

export function resolveUniqueTitle(existingNames = [], candidate = 'Untitled') {
  const set = new Set(existingNames.map((n) => String(n).toLowerCase()));
  if (!set.has(candidate.toLowerCase())) return { exists: false, suggested: candidate };
  const dot = candidate.lastIndexOf('.');
  const stem = dot > 0 ? candidate.slice(0, dot) : candidate;
  const ext = dot > 0 ? candidate.slice(dot) : '';
  let idx = 1;
  while (set.has(`${stem}(${idx})${ext}`.toLowerCase())) idx++;
  return { exists: true, suggested: `${stem}(${idx})${ext}` };
}
