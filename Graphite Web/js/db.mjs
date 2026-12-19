const DB_NAME = 'graphite_web_v2';
const DB_VERSION = 1;
const STORES = ['notebooks', 'folders', 'books', 'blobs', 'meta'];

const memoryFallback = {
  notebooks: new Map(),
  folders: new Map(),
  books: new Map(),
  blobs: new Map(),
  meta: new Map()
};

let dbPromise = null;

function openDb() {
  if (dbPromise) return dbPromise;
  if (typeof indexedDB === 'undefined') {
    return Promise.resolve(null);
  }
  dbPromise = new Promise((resolve) => {
    try {
      const req = indexedDB.open(DB_NAME, DB_VERSION);
      req.onupgradeneeded = () => {
        const db = req.result;
        for (const s of STORES) {
          if (!db.objectStoreNames.contains(s)) {
            db.createObjectStore(s);
          }
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(null);
    } catch {
      resolve(null);
    }
  });
  return dbPromise;
}

async function withStore(storeName, mode, fn) {
  const db = await openDb();
  if (!db) {
    const map = memoryFallback[storeName];
    return fn(null, map);
  }
  return new Promise((resolve, reject) => {
    const tx = db.transaction(storeName, mode);
    const store = tx.objectStore(storeName);
    let result;
    try {
      result = fn(store, null);
    } catch (e) {
      reject(e);
      return;
    }
    tx.oncomplete = () => resolve(result);
    tx.onerror = () => reject(tx.error);
  });
}

export async function getAllFromStore(storeName) {
  const db = await openDb();
  if (!db) return Array.from(memoryFallback[storeName].values());
  return new Promise((resolve, reject) => {
    const tx = db.transaction(storeName, 'readonly');
    const req = tx.objectStore(storeName).getAll();
    req.onsuccess = () => resolve(req.result || []);
    req.onerror = () => reject(req.error);
  });
}

export async function getByKey(storeName, key) {
  const db = await openDb();
  if (!db) return memoryFallback[storeName].get(key) ?? null;
  return new Promise((resolve, reject) => {
    const tx = db.transaction(storeName, 'readonly');
    const req = tx.objectStore(storeName).get(key);
    req.onsuccess = () => resolve(req.result ?? null);
    req.onerror = () => reject(req.error);
  });
}

export async function putItem(storeName, key, value) {
  return withStore(storeName, 'readwrite', (store, mem) => {
    if (store) store.put(value, key);
    else mem.set(key, value);
  });
}

export async function putMany(storeName, entries) {
  if (!entries.length) return;
  return withStore(storeName, 'readwrite', (store, mem) => {
    for (const [k, v] of entries) {
      if (store) store.put(v, k);
      else mem.set(k, v);
    }
  });
}

export async function deleteByKey(storeName, key) {
  return withStore(storeName, 'readwrite', (store, mem) => {
    if (store) store.delete(key);
    else mem.delete(key);
  });
}

export async function clearStore(storeName) {
  return withStore(storeName, 'readwrite', (store, mem) => {
    if (store) store.clear();
    else mem.clear();
  });
}
