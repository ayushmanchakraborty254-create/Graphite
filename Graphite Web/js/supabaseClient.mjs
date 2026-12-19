import {
  SUPABASE_URL,
  SUPABASE_PUBLISHABLE_KEY,
  BOOK_CLOUD_FOLDER_ID
} from './config.mjs';
import {
  getFolderRegistryRowId,
  serializeNotebookPreviewLines,
  deserializeNotebookRow,
  stringifyInkStrokesJson,
  serializeBookRow,
  deserializeBookRow,
  sha256Hex
} from './codecs.mjs';
import { getAllFromStore, getByKey, putItem, putMany } from './db.mjs';

const SESSION_KEY = 'graphite_supabase_session_v2';

function authHeaders(accessToken) {
  const h = {
    apikey: SUPABASE_PUBLISHABLE_KEY,
    'Content-Type': 'application/json'
  };
  if (accessToken) {
    h.Authorization = `Bearer ${accessToken}`;
  } else {
    h.Authorization = `Bearer ${SUPABASE_PUBLISHABLE_KEY}`;
  }
  return h;
}

export function loadSavedSession() {
  try {
    const raw = localStorage.getItem(SESSION_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    return parsed?.access_token ? parsed : null;
  } catch {
    return null;
  }
}

export function saveSession(session) {
  if (!session) {
    localStorage.removeItem(SESSION_KEY);
    return;
  }
  const expiresAt = session.expires_at
    ? Number(session.expires_at) * 1000
    : Date.now() + (Number(session.expires_in) || 3600) * 1000;
  localStorage.setItem(
    SESSION_KEY,
    JSON.stringify({
      access_token: session.access_token,
      refresh_token: session.refresh_token,
      expires_at_ms: expiresAt,
      user: session.user || null
    })
  );
}

/**
 * Consumes Supabase OAuth redirect tokens from URL hash (#access_token=...&refresh_token=...)
 * or strips hash cleanly after saving.
 */
export async function handleOAuthRedirectIfPresent() {
  const hash = window.location.hash || '';
  if (!hash.includes('access_token=')) return null;
  const params = new URLSearchParams(hash.slice(1));
  const accessToken = params.get('access_token');
  const refreshToken = params.get('refresh_token') || '';
  const expiresIn = Number(params.get('expires_in') || 3600);
  if (!accessToken) return null;

  const user = await fetchUserProfile(accessToken).catch(() => null);
  const session = {
    access_token: accessToken,
    refresh_token: refreshToken,
    expires_in: expiresIn,
    user
  };
  saveSession(session);
  history.replaceState(null, '', window.location.pathname + window.location.search);
  return loadSavedSession();
}

export async function fetchUserProfile(accessToken) {
  const res = await fetch(`${SUPABASE_URL}/auth/v1/user`, {
    headers: {
      apikey: SUPABASE_PUBLISHABLE_KEY,
      Authorization: `Bearer ${accessToken}`
    }
  });
  if (!res.ok) throw new Error(`Auth user failed (${res.status})`);
  return res.json();
}

export async function ensureFreshSession() {
  const current = loadSavedSession();
  if (!current) return null;
  if (current.expires_at_ms && current.expires_at_ms - Date.now() > 60_000) {
    return current;
  }
  if (!current.refresh_token) return current;
  const res = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=refresh_token`, {
    method: 'POST',
    headers: authHeaders(),
    body: JSON.stringify({ refresh_token: current.refresh_token })
  });
  if (!res.ok) {
    saveSession(null);
    return null;
  }
  const data = await res.json();
  saveSession(data);
  return loadSavedSession();
}

export async function signInWithEmailPassword(email, password) {
  const res = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=password`, {
    method: 'POST',
    headers: authHeaders(),
    body: JSON.stringify({ email, password })
  });
  const data = await res.json();
  if (!res.ok) {
    throw new Error(data.error_description || data.msg || `Sign-in failed (${res.status})`);
  }
  saveSession(data);
  return loadSavedSession();
}

export async function signUpWithEmailPassword(email, password) {
  const res = await fetch(`${SUPABASE_URL}/auth/v1/signup`, {
    method: 'POST',
    headers: authHeaders(),
    body: JSON.stringify({ email, password })
  });
  const data = await res.json();
  if (!res.ok) {
    throw new Error(data.error_description || data.msg || `Sign-up failed (${res.status})`);
  }
  if (data.access_token) {
    saveSession(data);
  }
  return data;
}

export function launchGoogleOAuth() {
  const redirectTo = encodeURIComponent(`${window.location.origin}/app`);
  window.location.href = `${SUPABASE_URL}/auth/v1/authorize?provider=google&redirect_to=${redirectTo}`;
}

export async function signOutCloud() {
  const s = loadSavedSession();
  if (s?.access_token) {
    await fetch(`${SUPABASE_URL}/auth/v1/logout`, {
      method: 'POST',
      headers: authHeaders(s.access_token)
    }).catch(() => {});
  }
  saveSession(null);
}

async function fetchDeltaRows(session, sinceMillis = 0) {
  const userId = session.user?.id;
  if (!userId) throw new Error('Missing user ID in Supabase session');
  const all = [];
  let offset = 0;
  const pageSize = 200;
  while (true) {
    const url = `${SUPABASE_URL}/rest/v1/notebooks?select=*&user_id=eq.${encodeURIComponent(userId)}&updated_at_millis=gt.${sinceMillis}&order=updated_at_millis.asc&limit=${pageSize}&offset=${offset}`;
    const res = await fetch(url, {
      headers: {
        apikey: SUPABASE_PUBLISHABLE_KEY,
        Authorization: `Bearer ${session.access_token}`
      }
    });
    if (!res.ok) {
      const txt = await res.text().catch(() => '');
      throw new Error(`Supabase fetch failed (${res.status}): ${txt.slice(0, 140)}`);
    }
    const batch = await res.json();
    if (!Array.isArray(batch) || batch.length === 0) break;
    all.push(...batch);
    if (batch.length < pageSize) break;
    offset += pageSize;
  }
  return all;
}

async function upsertRows(session, rows, keepalive = false) {
  if (!rows.length) return;
  const chunkSize = 15;
  for (let i = 0; i < rows.length; i += chunkSize) {
    const chunk = rows.slice(i, i + chunkSize);
    const res = await fetch(`${SUPABASE_URL}/rest/v1/notebooks?on_conflict=id`, {
      method: 'POST',
      keepalive,
      headers: {
        apikey: SUPABASE_PUBLISHABLE_KEY,
        Authorization: `Bearer ${session.access_token}`,
        'Content-Type': 'application/json',
        Prefer: 'resolution=merge-duplicates,return=minimal'
      },
      body: JSON.stringify(chunk)
    });
    if (!res.ok) {
      const txt = await res.text().catch(() => '');
      throw new Error(`Supabase upsert failed (${res.status}): ${txt.slice(0, 160)}`);
    }
  }
}

function buildFolderRegistryRow(userId, folders, updatedAtMillis) {
  const rowId = getFolderRegistryRowId(userId);
  const payload = folders.map((f) => ({
    id: f.id,
    name: f.name,
    colorHex: f.colorHex || '#3B82F6',
    parentId: f.parentId || null,
    createdAt: f.createdAt || Date.now(),
    isDeleted: Boolean(f.isDeleted),
    deletedAt: f.deletedAt || 0
  }));
  return {
    id: rowId,
    user_id: userId,
    title: '__GRAPHITE_FOLDERS_REGISTRY__',
    folder_id: null,
    paper_style: 'BLANK',
    preview_lines: [`[GRAPHITE_FOLDERS_START]${JSON.stringify(payload)}[GRAPHITE_FOLDERS_END]`],
    strokes_json: '[]',
    updated_at_millis: updatedAtMillis || Date.now(),
    is_deleted: false,
    version: 1
  };
}

function parseFolderRegistryRow(row) {
  const line = (row.preview_lines || []).find(
    (l) => typeof l === 'string' && l.includes('[GRAPHITE_FOLDERS_START]')
  );
  if (!line) return [];
  const start = line.indexOf('[GRAPHITE_FOLDERS_START]') + '[GRAPHITE_FOLDERS_START]'.length;
  const end = line.indexOf('[GRAPHITE_FOLDERS_END]', start);
  if (end <= start) return [];
  try {
    const parsed = JSON.parse(line.slice(start, end));
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

async function notebookToCloudRow(nb, userId) {
  let attachmentHash = nb.attachmentHash || '';
  if (nb.pdfBase64 && !attachmentHash) {
    attachmentHash = await sha256Hex(nb.pdfBase64);
  }
  const withHash = { ...nb, attachmentHash };
  return {
    id: nb.id,
    user_id: userId,
    title: nb.title || 'Untitled Notebook',
    folder_id: nb.folderId || null,
    paper_style: nb.paperStyle || 'RULED',
    preview_lines: serializeNotebookPreviewLines(withHash, nb.preservedSpecialLines || []),
    strokes_json: stringifyInkStrokesJson(nb.strokes || []),
    updated_at_millis: nb.updatedAtMillis || Date.now(),
    is_deleted: Boolean(nb.isDeleted),
    version: nb.version || 1
  };
}

/**
 * Full two-way delta sync with Android-compatible `public.notebooks` table.
 */
export async function syncWithSupabase({ forceFull = false, keepalive = false } = {}) {
  const session = await ensureFreshSession();
  if (!session || !session.user?.id) {
    return { skipped: true, reason: 'not-signed-in' };
  }
  const userId = session.user.id;
  const watermarkKey = `watermark_${userId}`;
  const lastSyncKey = `lastSyncAt_${userId}`;
  const sinceMillis = forceFull ? 0 : (await getByKey('meta', watermarkKey)) || 0;

  // 1. Fetch remote deltas
  const remoteRows = await fetchDeltaRows(session, sinceMillis);
  const registryRowId = getFolderRegistryRowId(userId);

  const localNotebooks = await getAllFromStore('notebooks');
  const localBooks = await getAllFromStore('books');
  const localFolders = await getAllFromStore('folders');

  const nbMap = new Map(localNotebooks.map((n) => [n.id, n]));
  const bookMap = new Map(localBooks.map((b) => [b.id, b]));
  const folderMap = new Map(localFolders.map((f) => [f.id, f]));

  let maxRemoteMillis = sinceMillis;
  let pulledCount = 0;

  for (const row of remoteRows) {
    const rowMillis = Number(row.updated_at_millis) || 0;
    if (rowMillis > maxRemoteMillis) maxRemoteMillis = rowMillis;

    if (row.id === registryRowId || row.title === '__GRAPHITE_FOLDERS_REGISTRY__') {
      const remoteFolders = parseFolderRegistryRow(row);
      for (const rf of remoteFolders) {
        const lf = folderMap.get(rf.id);
        if (!lf || (rf.deletedAt || 0) >= (lf.deletedAt || 0)) {
          folderMap.set(rf.id, rf);
        }
      }
      continue;
    }

    if (row.folder_id === BOOK_CLOUD_FOLDER_ID) {
      const remoteBook = deserializeBookRow(row);
      if (remoteBook) {
        const localBook = bookMap.get(remoteBook.id);
        if (!localBook || remoteBook.updatedAtMillis >= (localBook.updatedAtMillis || 0)) {
          bookMap.set(remoteBook.id, { ...remoteBook, dirty: false });
          pulledCount++;
        }
      }
      continue;
    }

    const remoteNb = deserializeNotebookRow(row);
    const localNb = nbMap.get(remoteNb.id);
    if (!localNb || remoteNb.updatedAtMillis >= (localNb.updatedAtMillis || 0)) {
      nbMap.set(remoteNb.id, { ...remoteNb, dirty: false });
      pulledCount++;
    }
  }

  // Persist merged remote changes locally
  await putMany('folders', Array.from(folderMap.values()).map((f) => [f.id, f]));
  await putMany('books', Array.from(bookMap.values()).map((b) => [b.id, b]));
  await putMany('notebooks', Array.from(nbMap.values()).map((n) => [n.id, n]));

  // 2. Push dirty local items (delta push)
  const rowsToPush = [];
  const pushedNbIds = [];
  const pushedBookIds = [];

  for (const nb of nbMap.values()) {
    if (nb.dirty) {
      rowsToPush.push(await notebookToCloudRow(nb, userId));
      pushedNbIds.push(nb.id);
    }
  }
  for (const book of bookMap.values()) {
    if (book.dirty) {
      rowsToPush.push(serializeBookRow(book, userId));
      pushedBookIds.push(book.id);
    }
  }
  const folderDirty = await getByKey('meta', `foldersDirty_${userId}`);
  if (folderDirty || (rowsToPush.length === 0 && folderMap.size > 0 && sinceMillis === 0)) {
    rowsToPush.push(buildFolderRegistryRow(userId, Array.from(folderMap.values()), Date.now()));
  }

  let pushedCount = 0;
  if (rowsToPush.length > 0) {
    await upsertRows(session, rowsToPush, keepalive);
    pushedCount = rowsToPush.length;

    const cleanNbs = [];
    for (const id of pushedNbIds) {
      const nb = nbMap.get(id);
      if (nb) cleanNbs.push([id, { ...nb, dirty: false }]);
    }
    const cleanBooks = [];
    for (const id of pushedBookIds) {
      const bk = bookMap.get(id);
      if (bk) cleanBooks.push([id, { ...bk, dirty: false }]);
    }
    await putMany('notebooks', cleanNbs);
    await putMany('books', cleanBooks);
    await putItem('meta', `foldersDirty_${userId}`, false);

    const pushMax = rowsToPush.reduce((m, r) => Math.max(m, Number(r.updated_at_millis) || 0), 0);
    if (pushMax > maxRemoteMillis) maxRemoteMillis = pushMax;
  }

  const now = Date.now();
  await putItem('meta', watermarkKey, maxRemoteMillis);
  await putItem('meta', lastSyncKey, now);

  return {
    skipped: false,
    pulled: pulledCount,
    pushed: pushedCount,
    lastSyncAt: now
  };
}
