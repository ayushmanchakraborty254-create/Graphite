import {
  PAPER_STYLES,
  INK_COLORS,
  FOLDER_COLORS,
  COVER_THEMES
} from './config.mjs';
import {
  resolveUniqueTitle,
  sha256Hex
} from './codecs.mjs';
import {
  getAllFromStore,
  getByKey,
  putItem,
  deleteByKey
} from './db.mjs';
import {
  loadSavedSession,
  handleOAuthRedirectIfPresent,
  signInWithEmailPassword,
  signUpWithEmailPassword,
  launchGoogleOAuth,
  signOutCloud,
  syncWithSupabase
} from './supabaseClient.mjs';
import { StudioCanvasEngine } from './inkEngine.mjs';

const state = {
  section: 'noteshelf', // recent | bookshelf | noteshelf | me
  filter: 'all', // all | starred | unfiled | recordings | trash | folder:<id>
  search: '',
  sortBy: 'date', // date | title
  viewMode: 'grid', // grid | list
  bulkMode: false,
  selectedIds: new Set(),
  bookFavOnly: false,

  notebooks: [],
  folders: [],
  books: [],
  activeNotebookId: null,
  activeBookId: null,
  splitOpen: false,
  unlockedIds: new Set(),

  syncing: false,
  session: null,
  recorder: null,
  recordingChunks: []
};

const el = (id) => document.getElementById(id);

let primaryEngine;
let secondaryEngine;
let saveDebounceTimer;

async function init() {
  const savedTheme = localStorage.getItem('graphite_sh_theme');
  if (savedTheme === 'light' || savedTheme === 'dark') {
    document.documentElement.setAttribute('data-theme', savedTheme);
  }

  primaryEngine = new StudioCanvasEngine(el('primaryCanvasHost'), {
    onChange: () => scheduleNotebookSave(),
    onPageInfo: (page, total, zoom) => {
      el('activePageBadge').textContent = `Page ${page} / ${total}`;
      el('zoomLabel').textContent = `${Math.round(zoom * 100)}%`;
    }
  });
  secondaryEngine = new StudioCanvasEngine(el('secondaryCanvasHost'));

  populateSelectOptions();
  bindEvents();

  await handleOAuthRedirectIfPresent().catch(() => {});
  state.session = loadSavedSession();

  await loadLocalData();
  if (state.notebooks.length === 0 && state.books.length === 0 && !state.session) {
    await seedSampleNotebook();
    await loadLocalData();
  }

  renderAll();
  updateAccountUi();

  if (state.session) {
    runSync({ forceFull: false });
  }

  window.addEventListener('focus', () => {
    if (state.session && !state.syncing) runSync({ forceFull: false });
  });
  window.addEventListener('pagehide', () => {
    if (state.session) {
      syncWithSupabase({ keepalive: true }).catch(() => {});
    }
  });
}

function populateSelectOptions() {
  const styleSelect = el('paperStyleSelect');
  styleSelect.innerHTML = PAPER_STYLES.map((s) => `<option value="${s.id}">${s.label}</option>`).join('');

  const swatchRow = el('colorSwatchRow');
  swatchRow.innerHTML = INK_COLORS.map(
    (c, idx) => `<button type="button" class="swatch-dot${idx === 0 ? ' active' : ''}" data-color="${c}" style="background:${c}" title="${c}"></button>`
  ).join('');
}

async function loadLocalData() {
  state.notebooks = (await getAllFromStore('notebooks')).filter((n) => !n.isDeleted);
  state.folders = (await getAllFromStore('folders')).filter((f) => !f.isDeleted);
  state.books = (await getAllFromStore('books')).filter((b) => !b.isDeleted);
}

async function seedSampleNotebook() {
  const sampleId = crypto.randomUUID();
  const sample = {
    id: sampleId,
    title: 'Welcome to Graphite Web',
    folderId: null,
    paperStyle: 'CORNELL_A',
    coverTheme: 'AMBER_EMBER',
    mimeType: 'application/x-graphite',
    pageCount: 1,
    strokes: [],
    textBoxes: [
      {
        id: crypto.randomUUID(),
        pageIndex: 0,
        xRatio: 0.31,
        yRatio: 0.08,
        widthRatio: 0.62,
        text: 'Try the Fountain Nib above, hold any line/circle for 0.5s to snap into perfect geometry, or sign in under "Me" to sync with Android!',
        fontSizeSp: 18,
        colorHex: '#1E293B',
        isBold: false,
        isItalic: false,
        isUnderline: false,
        isStrikethrough: false,
        textAlign: 'Left',
        isAutoWidth: false,
        fontFamily: 'Default'
      }
    ],
    images: [],
    voiceNotes: [],
    updatedAtMillis: Date.now(),
    isDeleted: false,
    version: 1,
    dirty: false
  };
  await putItem('notebooks', sampleId, sample);
}

function bindEvents() {
  el('toggleSidebarBtn').onclick = () => el('workspaceGrid').classList.toggle('sidebar-collapsed');

  el('themeBtn').onclick = () => {
    const next = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
    document.documentElement.setAttribute('data-theme', next);
    localStorage.setItem('graphite_sh_theme', next);
  };

  document.querySelectorAll('.nav-pill').forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll('.nav-pill').forEach((b) => b.classList.remove('active'));
      btn.classList.add('active');
      state.section = btn.dataset.section;
      state.bulkMode = false;
      state.selectedIds.clear();
      renderAll();
    };
  });

  el('globalSearchInput').addEventListener('input', (e) => {
    state.search = e.target.value.trim().toLowerCase();
    renderItemsList();
  });

  el('sortBtn').onclick = () => {
    state.sortBy = state.sortBy === 'date' ? 'title' : 'date';
    el('sortBtn').textContent = `Sort: ${state.sortBy === 'date' ? 'Date' : 'Title'}`;
    renderItemsList();
  };

  el('viewModeBtn').onclick = () => {
    state.viewMode = state.viewMode === 'grid' ? 'list' : 'grid';
    el('viewModeBtn').textContent = state.viewMode === 'grid' ? 'Grid' : 'List';
    el('itemsContainer').classList.toggle('list-mode', state.viewMode === 'list');
  };

  el('bulkModeBtn').onclick = () => {
    state.bulkMode = !state.bulkMode;
    state.selectedIds.clear();
    el('bulkActionBar').classList.toggle('hidden', !state.bulkMode);
    renderItemsList();
  };

  el('bulkDeleteBtn').onclick = async () => {
    for (const id of state.selectedIds) {
      const nb = state.notebooks.find((n) => n.id === id);
      if (nb) {
        nb.isTrashed = true;
        nb.updatedAtMillis = Date.now();
        nb.dirty = true;
        await putItem('notebooks', nb.id, nb);
      }
    }
    state.selectedIds.clear();
    state.bulkMode = false;
    el('bulkActionBar').classList.add('hidden');
    await loadLocalData();
    renderAll();
    queueCloudSync();
  };

  el('bulkMoveBtn').onclick = () => openMoveFolderModal(Array.from(state.selectedIds));

  // Tree quick filters
  el('quickFilterTree').addEventListener('click', (e) => {
    const row = e.target.closest('.tree-row');
    if (!row) return;
    state.section = 'noteshelf';
    syncNavPills('noteshelf');
    state.filter = row.dataset.filter;
    renderTree();
    renderItemsList();
  });

  // Drop onto Root
  const rootDrop = el('dropRootZone');
  rootDrop.addEventListener('dragover', (e) => {
    e.preventDefault();
    rootDrop.classList.add('drag-over');
  });
  rootDrop.addEventListener('dragleave', () => rootDrop.classList.remove('drag-over'));
  rootDrop.addEventListener('drop', async (e) => {
    e.preventDefault();
    rootDrop.classList.remove('drag-over');
    const nbId = e.dataTransfer.getData('text/graphite-nb');
    if (nbId) await moveNotebooksToFolder([nbId], null);
  });

  el('newFolderBtn').onclick = openNewFolderModal;
  el('newNotebookBtn').onclick = openNewNotebookModal;
  el('emptyNewNbBtn').onclick = openNewNotebookModal;
  el('emptySignInBtn').onclick = () => switchToSection('me');
  el('newKeepBtn').onclick = () => createKeepOrVoiceNotebook('text/keep');
  el('newVoiceBtn').onclick = () => createKeepOrVoiceNotebook('application/x-graphite-voice');

  el('importFileInput').addEventListener('change', handleNotebookImport);
  el('importBookInput').addEventListener('change', handleBookImport);
  el('filterBookFavBtn').onclick = () => {
    state.bookFavOnly = !state.bookFavOnly;
    el('filterBookFavBtn').classList.toggle('accent', state.bookFavOnly);
    renderItemsList();
  };

  // Studio Ink Toolbar
  document.querySelectorAll('.ink-toolbar [data-tool]').forEach((btn) => {
    btn.onclick = () => selectInkTool(btn.dataset.tool);
  });

  el('colorSwatchRow').addEventListener('click', (e) => {
    const dot = e.target.closest('.swatch-dot');
    if (!dot) return;
    document.querySelectorAll('.swatch-dot').forEach((d) => d.classList.remove('active'));
    dot.classList.add('active');
    primaryEngine.colorHex = dot.dataset.color;
    saveToolPrefs();
  });

  el('brushWidthSlider').addEventListener('input', (e) => {
    const val = Number(e.target.value);
    primaryEngine.widths[primaryEngine.tool] = val;
    saveToolPrefs();
  });

  el('holdSnapToggle').onclick = () => {
    primaryEngine.holdToSnap = !primaryEngine.holdToSnap;
    el('holdSnapToggle').textContent = primaryEngine.holdToSnap ? 'Snap: ON' : 'Snap: OFF';
    el('holdSnapToggle').classList.toggle('toggle-on', primaryEngine.holdToSnap);
  };

  el('shapeKindSelect').addEventListener('change', (e) => {
    primaryEngine.shapeMode = e.target.value;
  });

  el('undoBtn').onclick = () => primaryEngine.undo();
  el('redoBtn').onclick = () => primaryEngine.redo();
  el('paperStyleSelect').addEventListener('change', (e) => primaryEngine.setPaperStyle(e.target.value));
  el('addPageBtn').onclick = () => primaryEngine.addBlankPage();
  el('zoomOutBtn').onclick = () => primaryEngine.setZoom(primaryEngine.zoom - 0.15);
  el('zoomInBtn').onclick = () => primaryEngine.setZoom(primaryEngine.zoom + 0.15);
  el('exportPngBtn').onclick = exportActivePng;
  el('printPdfBtn').onclick = () => window.print();

  el('activeTitleInput').addEventListener('input', (e) => {
    const nb = getActiveNotebook();
    if (!nb) return;
    nb.title = e.target.value;
    scheduleNotebookSave(false);
    renderItemsList();
  });

  el('insertCanvasImageInput').addEventListener('change', async (e) => {
    const file = e.target.files?.[0];
    const nb = getActiveNotebook();
    if (!file || !nb) return;
    const dataUrl = await fileToDataUrl(file);
    nb.images = [
      ...(nb.images || []),
      {
        id: crypto.randomUUID(),
        pageIndex: 0,
        filePath: dataUrl,
        xRatio: 0.2,
        yRatio: 0.2,
        widthRatio: 0.45,
        heightRatio: 0.35
      }
    ];
    primaryEngine.renderOverlays();
    scheduleNotebookSave();
    e.target.value = '';
  });

  el('voiceRecordBtn').onclick = toggleVoiceRecording;

  // Split Pane
  el('splitPaneBtn').onclick = () => {
    state.splitOpen = !state.splitOpen;
    el('secondaryCanvasPane').classList.toggle('hidden', !state.splitOpen);
    if (state.splitOpen) populateSecondarySelect();
  };
  el('closeSplitBtn').onclick = () => {
    state.splitOpen = false;
    el('secondaryCanvasPane').classList.add('hidden');
  };
  el('secondaryDocSelect').addEventListener('change', async (e) => {
    const nb = state.notebooks.find((n) => n.id === e.target.value);
    if (nb) {
      const pdfBytes = await loadPdfBytesForNotebook(nb);
      await secondaryEngine.loadNotebook(nb, pdfBytes);
    }
  });

  // Keep Note
  el('keepTitleInput').addEventListener('input', () => saveKeepEdits());
  el('keepBodyInput').addEventListener('input', () => saveKeepEdits());
  el('addCheckItemBtn').onclick = () => {
    const nb = getActiveNotebook();
    if (!nb) return;
    nb.keepPayload = nb.keepPayload || { body: '', items: [] };
    nb.keepPayload.items.push({ id: crypto.randomUUID(), text: '', done: false });
    renderKeepEditor(nb);
    scheduleNotebookSave(false);
  };

  // Bookshelf Reader
  el('readerFavBtn').onclick = async () => {
    const book = state.books.find((b) => b.id === state.activeBookId);
    if (!book) return;
    book.isFavorite = !book.isFavorite;
    book.updatedAtMillis = Date.now();
    book.dirty = true;
    await putItem('books', book.id, book);
    el('readerFavBtn').textContent = book.isFavorite ? '★ Favorited' : 'Favorite';
    renderItemsList();
    queueCloudSync();
  };
  el('readerBookmarkBtn').onclick = async () => {
    const book = state.books.find((b) => b.id === state.activeBookId);
    if (!book) return;
    const p = book.currentPage || 1;
    const set = new Set(book.bookmarks || []);
    if (set.has(p)) set.delete(p);
    else set.add(p);
    book.bookmarks = Array.from(set).sort((a, b) => a - b);
    book.updatedAtMillis = Date.now();
    book.dirty = true;
    await putItem('books', book.id, book);
    renderBookBookmarks(book);
    queueCloudSync();
  };

  // Sync + Auth
  el('syncNowBtn').onclick = () => runSync({ forceFull: false });
  el('meSyncDeltaBtn').onclick = () => runSync({ forceFull: false });
  el('meSyncFullBtn').onclick = () => runSync({ forceFull: true });
  el('googleSignInBtn').onclick = launchGoogleOAuth;
  el('signOutBtn').onclick = async () => {
    await signOutCloud();
    state.session = null;
    updateAccountUi();
  };
  el('emailAuthForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    setAuthFeedback('Signing in...');
    try {
      state.session = await signInWithEmailPassword(el('authEmail').value.trim(), el('authPassword').value);
      setAuthFeedback('Signed in! Syncing workspace...');
      updateAccountUi();
      await runSync({ forceFull: false });
    } catch (err) {
      setAuthFeedback(err.message);
    }
  });
  el('emailSignupBtn').onclick = async () => {
    setAuthFeedback('Creating account...');
    try {
      const res = await signUpWithEmailPassword(el('authEmail').value.trim(), el('authPassword').value);
      state.session = loadSavedSession();
      setAuthFeedback(res.access_token ? 'Account created & signed in!' : 'Check your email to confirm signup.');
      updateAccountUi();
    } catch (err) {
      setAuthFeedback(err.message);
    }
  };
  el('resetDemoBtn').onclick = async () => {
    await seedSampleNotebook();
    await loadLocalData();
    renderAll();
  };

  window.addEventListener('keydown', (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'z') {
      e.preventDefault();
      primaryEngine.undo();
    } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'y') {
      e.preventDefault();
      primaryEngine.redo();
    } else if (e.key === 'Delete' || e.key === 'Backspace') {
      if (document.activeElement === document.body && primaryEngine.selectedStrokeIds.size > 0) {
        primaryEngine.deleteSelectedStrokes();
      }
    }
  });
}

function selectInkTool(toolName) {
  primaryEngine.tool = toolName;
  document.querySelectorAll('.ink-toolbar [data-tool]').forEach((b) => {
    b.classList.toggle('active', b.dataset.tool === toolName);
  });
  el('shapeKindSelect').classList.toggle('hidden', toolName !== 'SHAPE');
  const w = primaryEngine.widths[toolName] || 3.4;
  el('brushWidthSlider').value = String(w);
  saveToolPrefs();
}

function saveToolPrefs() {
  const nb = getActiveNotebook();
  if (!nb) return;
  localStorage.setItem(
    `graphite_tool_${nb.id}`,
    JSON.stringify({
      tool: primaryEngine.tool,
      colorHex: primaryEngine.colorHex,
      widths: primaryEngine.widths
    })
  );
}

function restoreToolPrefs(nbId) {
  try {
    const raw = localStorage.getItem(`graphite_tool_${nbId}`);
    if (!raw) return;
    const p = JSON.parse(raw);
    if (p.widths) Object.assign(primaryEngine.widths, p.widths);
    if (p.colorHex) {
      primaryEngine.colorHex = p.colorHex;
      document.querySelectorAll('.swatch-dot').forEach((d) => {
        d.classList.toggle('active', d.dataset.color === p.colorHex);
      });
    }
    if (p.tool) selectInkTool(p.tool);
  } catch { /* ignore */ }
}

function syncNavPills(sec) {
  document.querySelectorAll('.nav-pill').forEach((b) => b.classList.toggle('active', b.dataset.section === sec));
}

function switchToSection(sec) {
  state.section = sec;
  syncNavPills(sec);
  renderAll();
}

function renderAll() {
  renderTree();
  renderItemsList();
  renderRightPaneMode();
}

function renderTree() {
  const activeNotebooks = state.notebooks.filter((n) => !n.isTrashed);
  el('countAll').textContent = String(activeNotebooks.length);
  el('countStarred').textContent = String(activeNotebooks.filter((n) => n.isStarred).length);
  el('countUnfiled').textContent = String(activeNotebooks.filter((n) => !n.folderId).length);
  el('countRecordings').textContent = String(activeNotebooks.filter((n) => n.mimeType === 'application/x-graphite-voice' || (n.voiceNotes?.length > 0)).length);
  el('countTrash').textContent = String(state.notebooks.filter((n) => n.isTrashed).length);

  document.querySelectorAll('#quickFilterTree .tree-row').forEach((row) => {
    row.classList.toggle('active', state.section === 'noteshelf' && state.filter === row.dataset.filter);
  });

  const container = el('folderTreeContainer');
  container.innerHTML = '';

  const renderBranch = (parentId = null, depth = 0) => {
    const children = state.folders.filter((f) => (f.parentId || null) === parentId);
    for (const folder of children) {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'folder-node-row' + (state.filter === `folder:${folder.id}` ? ' active' : '');
      row.style.paddingLeft = `${10 + depth * 14}px`;
      const count = activeNotebooks.filter((n) => n.folderId === folder.id).length;
      row.innerHTML = `<span class="folder-label"><i class="folder-dot" style="background:${folder.colorHex || '#3B82F6'}"></i>${escapeHtml(folder.name)}</span><span class="badge">${count}</span>`;
      row.onclick = () => {
        state.section = 'noteshelf';
        syncNavPills('noteshelf');
        state.filter = `folder:${folder.id}`;
        renderTree();
        renderItemsList();
      };
      row.addEventListener('dragover', (e) => {
        e.preventDefault();
        row.classList.add('drag-over');
      });
      row.addEventListener('dragleave', () => row.classList.remove('drag-over'));
      row.addEventListener('drop', async (e) => {
        e.preventDefault();
        row.classList.remove('drag-over');
        const nbId = e.dataTransfer.getData('text/graphite-nb');
        if (nbId) await moveNotebooksToFolder([nbId], folder.id);
      });
      container.appendChild(row);
      renderBranch(folder.id, depth + 1);
    }
  };
  renderBranch(null, 0);
}

function getFilteredItems() {
  if (state.section === 'bookshelf') {
    let list = state.books.slice();
    if (state.bookFavOnly) list = list.filter((b) => b.isFavorite);
    if (state.search) list = list.filter((b) => b.title.toLowerCase().includes(state.search));
    list.sort((a, b) =>
      state.sortBy === 'title' ? a.title.localeCompare(b.title) : (b.lastReadTimeMillis || b.updatedAtMillis) - (a.lastReadTimeMillis || a.updatedAtMillis)
    );
    return list;
  }

  let list = state.notebooks.slice();
  if (state.section === 'recent') {
    list = list.filter((n) => !n.isTrashed);
  } else if (state.filter === 'trash') {
    list = list.filter((n) => n.isTrashed);
  } else {
    list = list.filter((n) => !n.isTrashed);
    if (state.filter === 'starred') list = list.filter((n) => n.isStarred);
    else if (state.filter === 'unfiled') list = list.filter((n) => !n.folderId);
    else if (state.filter === 'recordings') list = list.filter((n) => n.mimeType === 'application/x-graphite-voice' || n.voiceNotes?.length);
    else if (state.filter.startsWith('folder:')) {
      const fid = state.filter.slice(7);
      list = list.filter((n) => n.folderId === fid);
    }
  }
  if (state.search) {
    list = list.filter((n) => (n.title || '').toLowerCase().includes(state.search));
  }
  list.sort((a, b) =>
    state.sortBy === 'title' ? (a.title || '').localeCompare(b.title || '') : (b.updatedAtMillis || 0) - (a.updatedAtMillis || 0)
  );
  return list;
}

function renderItemsList() {
  const isBooks = state.section === 'bookshelf';
  el('notesCreateBar').classList.toggle('hidden', isBooks);
  el('booksCreateBar').classList.toggle('hidden', !isBooks);

  const headingMap = {
    recent: 'Recent Activity',
    bookshelf: 'PDF Bookshelf',
    me: 'Cloud Account & Sync'
  };
  if (state.section !== 'noteshelf') {
    el('listHeading').textContent = headingMap[state.section] || 'Notes';
  } else if (state.filter.startsWith('folder:')) {
    const f = state.folders.find((x) => x.id === state.filter.slice(7));
    el('listHeading').textContent = f ? f.name : 'Folder';
  } else {
    el('listHeading').textContent = state.filter.charAt(0).toUpperCase() + state.filter.slice(1);
  }

  const container = el('itemsContainer');
  container.innerHTML = '';
  const items = getFilteredItems();

  if (items.length === 0) {
    container.innerHTML = `<div style="grid-column:1/-1;color:var(--text-muted);font-size:0.84rem;padding:24px;text-align:center;">No items here yet.</div>`;
    return;
  }

  for (const item of items) {
    const card = document.createElement('div');
    const isActive = isBooks ? item.id === state.activeBookId : item.id === state.activeNotebookId;
    card.className = 'nb-card' + (isActive ? ' active' : '');
    if (!isBooks) {
      card.draggable = true;
      card.addEventListener('dragstart', (e) => {
        e.dataTransfer.setData('text/graphite-nb', item.id);
      });
    }

    const theme = COVER_THEMES.find((t) => t.id === item.coverTheme) || COVER_THEMES[0];
    const tag = isBooks
      ? `${Math.round(item.progressPercent || 0)}%`
      : item.mimeType === 'text/keep'
        ? 'KEEP'
        : item.mimeType === 'application/x-graphite-voice'
          ? 'AUDIO'
          : item.mimeType === 'application/pdf'
            ? 'PDF'
            : (item.paperStyle || 'RULED').slice(0, 6);

    const dateStr = new Date(item.updatedAtMillis || Date.now()).toLocaleDateString();

    card.innerHTML = `
      <div class="nb-cover" style="background:${theme.bg};color:${theme.ink}">
        <div class="nb-cover-top">
          <span class="nb-tag">${escapeHtml(tag)}</span>
          ${state.bulkMode ? `<input type="checkbox" ${state.selectedIds.has(item.id) ? 'checked' : ''} />` : `<span class="star-btn" data-star="${item.id}">${(isBooks ? item.isFavorite : item.isStarred) ? '★' : '☆'}</span>`}
        </div>
        <div style="font-weight:700;font-size:0.84rem;line-height:1.25">${escapeHtml(item.title)}</div>
      </div>
      <div class="nb-card-body">
        <div class="nb-card-title">${item.lockPassword ? '🔒 ' : ''}${escapeHtml(item.title)}</div>
        <div class="nb-card-meta"><span>${dateStr}</span><span>${isBooks ? `${item.totalPages || '?'}p` : `${item.pageCount || 1}p`}</span></div>
      </div>
    `;

    card.onclick = async (e) => {
      if (e.target.dataset.star) {
        e.stopPropagation();
        await toggleStar(item.id, isBooks);
        return;
      }
      if (state.bulkMode) {
        if (state.selectedIds.has(item.id)) state.selectedIds.delete(item.id);
        else state.selectedIds.add(item.id);
        el('bulkCountLabel').textContent = `${state.selectedIds.size} selected`;
        renderItemsList();
        return;
      }
      if (isBooks) await openBookReader(item.id);
      else await openNotebook(item.id);
    };

    container.appendChild(card);
  }
}

async function toggleStar(id, isBook) {
  if (isBook) {
    const b = state.books.find((x) => x.id === id);
    if (!b) return;
    b.isFavorite = !b.isFavorite;
    b.updatedAtMillis = Date.now();
    b.dirty = true;
    await putItem('books', b.id, b);
  } else {
    const n = state.notebooks.find((x) => x.id === id);
    if (!n) return;
    n.isStarred = !n.isStarred;
    n.updatedAtMillis = Date.now();
    n.dirty = true;
    await putItem('notebooks', n.id, n);
  }
  renderAll();
  queueCloudSync();
}

function renderRightPaneMode() {
  const showMe = state.section === 'me';
  const book = state.section === 'bookshelf' ? state.books.find((b) => b.id === state.activeBookId) : null;
  const nb = state.section !== 'bookshelf' && !showMe ? getActiveNotebook() : null;

  el('meView').classList.toggle('hidden', !showMe);
  el('bookReaderView').classList.toggle('hidden', !book);
  el('keepView').classList.toggle('hidden', !(nb && nb.mimeType === 'text/keep'));
  el('studioView').classList.toggle('hidden', !(nb && nb.mimeType !== 'text/keep'));
  el('emptyStage').classList.toggle('hidden', Boolean(showMe || book || nb));
}

function getActiveNotebook() {
  return state.notebooks.find((n) => n.id === state.activeNotebookId) || null;
}

async function openNotebook(id) {
  const nb = state.notebooks.find((n) => n.id === id);
  if (!nb) return;

  if (nb.lockPassword && !state.unlockedIds.has(nb.id)) {
    const ok = await promptUnlockModal(nb);
    if (!ok) return;
    state.unlockedIds.add(nb.id);
  }

  state.activeNotebookId = id;
  renderItemsList();
  renderRightPaneMode();

  if (nb.mimeType === 'text/keep') {
    renderKeepEditor(nb);
    return;
  }

  el('activeTitleInput').value = nb.title || '';
  el('paperStyleSelect').value = nb.paperStyle || 'RULED';
  renderVoiceBar(nb);
  const pdfBytes = await loadPdfBytesForNotebook(nb);
  await primaryEngine.loadNotebook(nb, pdfBytes);
  restoreToolPrefs(nb.id);
}

function renderKeepEditor(nb) {
  nb.keepPayload = nb.keepPayload || { body: '', items: [] };
  el('keepTitleInput').value = nb.title || '';
  el('keepBodyInput').value = nb.keepPayload.body || '';
  const listEl = el('keepChecklist');
  listEl.innerHTML = '';
  for (const item of nb.keepPayload.items || []) {
    const row = document.createElement('div');
    row.className = 'keep-check-row';
    row.innerHTML = `
      <input type="checkbox" ${item.done ? 'checked' : ''} />
      <input type="text" value="${escapeHtml(item.text)}" placeholder="Checklist item..." />
      <button type="button" class="mini-action danger">×</button>
    `;
    const [chk, txt, del] = row.children;
    chk.onchange = () => {
      item.done = chk.checked;
      scheduleNotebookSave(false);
    };
    txt.oninput = () => {
      item.text = txt.value;
      scheduleNotebookSave(false);
    };
    del.onclick = () => {
      nb.keepPayload.items = nb.keepPayload.items.filter((x) => x.id !== item.id);
      renderKeepEditor(nb);
      scheduleNotebookSave(false);
    };
    listEl.appendChild(row);
  }
}

function saveKeepEdits() {
  const nb = getActiveNotebook();
  if (!nb) return;
  nb.title = el('keepTitleInput').value;
  nb.keepPayload = nb.keepPayload || { body: '', items: [] };
  nb.keepPayload.body = el('keepBodyInput').value;
  scheduleNotebookSave(false);
  renderItemsList();
}

function scheduleNotebookSave(debounceCloud = true) {
  const nb = getActiveNotebook();
  if (!nb) return;
  nb.updatedAtMillis = Date.now();
  nb.dirty = true;
  clearTimeout(saveDebounceTimer);
  saveDebounceTimer = setTimeout(async () => {
    await putItem('notebooks', nb.id, nb);
    if (debounceCloud && state.session) queueCloudSync();
  }, 450);
}

let cloudQueueTimer;
function queueCloudSync() {
  if (!state.session) return;
  clearTimeout(cloudQueueTimer);
  cloudQueueTimer = setTimeout(() => runSync({ forceFull: false }), 1500);
}

async function runSync({ forceFull = false } = {}) {
  if (state.syncing || !state.session) return;
  state.syncing = true;
  el('syncStatusPill').textContent = 'Syncing...';
  el('syncStatusPill').classList.add('syncing');
  try {
    const res = await syncWithSupabase({ forceFull });
    await loadLocalData();
    renderAll();
    updateAccountUi(res.lastSyncAt);
    el('syncStatusPill').textContent = `Synced (+${res.pulled} / ↑${res.pushed})`;
    el('syncStatusPill').classList.remove('syncing');
    el('syncStatusPill').classList.add('online');
  } catch (err) {
    console.error(err);
    el('syncStatusPill').textContent = 'Sync Error';
    el('syncStatusPill').classList.remove('syncing');
    setAuthFeedback(err.message);
  } finally {
    state.syncing = false;
  }
}

async function loadPdfBytesForNotebook(nb) {
  const blob = await getByKey('blobs', `nb_pdf_${nb.id}`);
  if (blob instanceof Uint8Array) return blob;
  if (nb.pdfBase64) {
    const bin = atob(nb.pdfBase64);
    const arr = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
    await putItem('blobs', `nb_pdf_${nb.id}`, arr);
    return arr;
  }
  return null;
}

async function openBookReader(bookId) {
  const book = state.books.find((b) => b.id === bookId);
  if (!book) return;
  state.activeBookId = bookId;
  renderItemsList();
  renderRightPaneMode();

  el('readerBookTitle').textContent = book.title;
  el('readerFavBtn').textContent = book.isFavorite ? '★ Favorited' : 'Favorite';
  el('readerBookProgress').textContent = `${Math.round(book.progressPercent || 0)}% (${book.currentPage || 1}/${book.totalPages || '?'})`;
  renderBookBookmarks(book);

  const scrollBox = el('readerPdfScroll');
  scrollBox.innerHTML = '<div style="color:#94a3b8;padding:30px">Loading continuous PDF pages...</div>';

  const bytes = await getByKey('blobs', `book_pdf_${book.id}`);
  if (!bytes || !globalThis.pdfjsLib) {
    scrollBox.innerHTML = '<div style="color:#cbd5e1;padding:36px;max-width:460px;text-align:center">This book metadata synced from Android! Drop or upload the matching local PDF file via <strong>Upload PDF to Bookshelf</strong> to read its pages on desktop while keeping reading progress synced.</div>';
    return;
  }

  const pdfDoc = await globalThis.pdfjsLib.getDocument({ data: bytes }).promise;
  book.totalPages = pdfDoc.numPages;
  scrollBox.innerHTML = '';

  const pageEls = [];
  for (let p = 1; p <= pdfDoc.numPages; p++) {
    const page = await pdfDoc.getPage(p);
    const vp = page.getViewport({ scale: 1.4 });
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(vp.width);
    canvas.height = Math.round(vp.height);
    canvas.dataset.pageNum = String(p);
    scrollBox.appendChild(canvas);
    pageEls.push({ page, vp, canvas });
  }

  for (const { page, vp, canvas } of pageEls) {
    await page.render({ canvasContext: canvas.getContext('2d'), viewport: vp }).promise;
  }

  if (book.currentPage > 1 && pageEls[book.currentPage - 1]) {
    pageEls[book.currentPage - 1].canvas.scrollIntoView({ behavior: 'instant' });
  }

  scrollBox.onscroll = () => {
    const midY = scrollBox.scrollTop + scrollBox.clientHeight * 0.4;
    let cur = 1;
    for (const { canvas } of pageEls) {
      if (canvas.offsetTop <= midY) cur = Number(canvas.dataset.pageNum);
    }
    if (cur !== book.currentPage) {
      book.currentPage = cur;
      book.hasBeenRead = true;
      book.lastReadTimeMillis = Date.now();
      book.progressPercent = Number(((cur / Math.max(1, book.totalPages)) * 100).toFixed(1));
      book.updatedAtMillis = Date.now();
      book.dirty = true;
      el('readerBookProgress').textContent = `${Math.round(book.progressPercent)}% (${cur}/${book.totalPages})`;
      putItem('books', book.id, book);
      queueCloudSync();
    }
  };
}

function renderBookBookmarks(book) {
  const host = el('readerBookmarkList');
  host.innerHTML = (book.bookmarks || [])
    .map((p) => `<button type="button" class="mini-action" data-jump="${p}">p.${p}</button>`)
    .join('');
  host.querySelectorAll('[data-jump]').forEach((btn) => {
    btn.onclick = () => {
      const target = el('readerPdfScroll').querySelector(`canvas[data-page-num="${btn.dataset.jump}"]`);
      target?.scrollIntoView({ behavior: 'smooth' });
    };
  });
}

async function handleNotebookImport(e) {
  const files = Array.from(e.target.files || []);
  for (const file of files) {
    const existingNames = state.notebooks.map((n) => n.originalFileName || n.title);
    const check = resolveUniqueTitle(existingNames, file.name);
    let finalTitle = file.name.replace(/\.[^.]+$/, '');
    let finalFileName = file.name;

    if (check.exists) {
      const decision = await confirmDuplicateModal(file.name, check.suggested);
      if (!decision) continue;
      finalFileName = decision;
      finalTitle = decision.replace(/\.[^.]+$/, '');
    }

    const bytes = new Uint8Array(await file.arrayBuffer());
    const hash = await sha256Hex(bytes);
    const id = crypto.randomUUID();
    const folderId = state.filter.startsWith('folder:') ? state.filter.slice(7) : null;

    if (file.type === 'application/pdf' || file.name.toLowerCase().endsWith('.pdf')) {
      let base64 = null;
      if (bytes.byteLength <= 1_800_000) {
        let bin = '';
        for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
        base64 = btoa(bin);
      }
      await putItem('blobs', `nb_pdf_${id}`, bytes);
      const nb = {
        id,
        title: finalTitle,
        originalFileName: finalFileName,
        folderId,
        paperStyle: 'BLANK',
        coverTheme: 'GRAPHITE_DARK',
        mimeType: 'application/pdf',
        pageCount: 1,
        attachmentHash: hash,
        pdfBase64: base64,
        strokes: [],
        textBoxes: [],
        images: [],
        voiceNotes: [],
        updatedAtMillis: Date.now(),
        dirty: true
      };
      await putItem('notebooks', id, nb);
      await loadLocalData();
      await openNotebook(id);
    } else if (file.type.startsWith('image/')) {
      const dataUrl = await fileToDataUrl(file);
      const nb = {
        id,
        title: finalTitle,
        originalFileName: finalFileName,
        folderId,
        paperStyle: 'BLANK',
        coverTheme: 'MINIMAL_STONE',
        mimeType: 'application/x-graphite',
        pageCount: 1,
        strokes: [],
        textBoxes: [],
        images: [{ id: crypto.randomUUID(), pageIndex: 0, filePath: dataUrl, xRatio: 0.1, yRatio: 0.1, widthRatio: 0.8, heightRatio: 0.65 }],
        voiceNotes: [],
        updatedAtMillis: Date.now(),
        dirty: true
      };
      await putItem('notebooks', id, nb);
      await loadLocalData();
      await openNotebook(id);
    }
  }
  e.target.value = '';
  queueCloudSync();
}

async function handleBookImport(e) {
  const files = Array.from(e.target.files || []);
  for (const file of files) {
    const existingNames = state.books.map((b) => b.originalFileName || `${b.title}.pdf`);
    const check = resolveUniqueTitle(existingNames, file.name);
    let finalFileName = file.name;
    if (check.exists) {
      const decision = await confirmDuplicateModal(file.name, check.suggested);
      if (!decision) continue;
      finalFileName = decision;
    }
    const bytes = new Uint8Array(await file.arrayBuffer());
    const id = crypto.randomUUID();
    await putItem('blobs', `book_pdf_${id}`, bytes);
    const book = {
      id,
      title: finalFileName.replace(/\.pdf$/i, ''),
      originalFileName: finalFileName,
      fileSizeBytes: bytes.byteLength,
      author: 'Uploaded on Web',
      category: 'All Books',
      coverTheme: 'ROYAL_INDIGO',
      progressPercent: 0,
      currentPage: 1,
      totalPages: 0,
      bookmarks: [],
      isFavorite: false,
      hasBeenRead: false,
      lastReadTimeMillis: Date.now(),
      createdAt: Date.now(),
      updatedAtMillis: Date.now(),
      dirty: true
    };
    await putItem('books', id, book);
    await loadLocalData();
    await openBookReader(id);
  }
  e.target.value = '';
  queueCloudSync();
}

async function createKeepOrVoiceNotebook(mimeType) {
  const id = crypto.randomUUID();
  const folderId = state.filter.startsWith('folder:') ? state.filter.slice(7) : null;
  const nb = {
    id,
    title: mimeType === 'text/keep' ? 'Quick Study Note' : 'Voice Notebook',
    folderId,
    paperStyle: 'RULED',
    coverTheme: mimeType === 'text/keep' ? 'AMBER_EMBER' : 'EMERALD_GREEN',
    mimeType,
    pageCount: 1,
    keepPayload: mimeType === 'text/keep' ? { body: '', items: [{ id: crypto.randomUUID(), text: 'Review lecture proofs', done: false }] } : null,
    strokes: [],
    textBoxes: [],
    images: [],
    voiceNotes: [],
    updatedAtMillis: Date.now(),
    dirty: true
  };
  await putItem('notebooks', id, nb);
  await loadLocalData();
  await openNotebook(id);
  queueCloudSync();
}

async function toggleVoiceRecording() {
  const nb = getActiveNotebook();
  if (!nb) return;
  const btn = el('voiceRecordBtn');
  if (state.recorder && state.recorder.state === 'recording') {
    state.recorder.stop();
    btn.textContent = 'Mic';
    btn.style.color = '';
    return;
  }
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    state.recordingChunks = [];
    const recorder = new MediaRecorder(stream);
    const startAt = Date.now();
    recorder.ondataavailable = (ev) => {
      if (ev.data.size > 0) state.recordingChunks.push(ev.data);
    };
    recorder.onstop = async () => {
      stream.getTracks().forEach((t) => t.stop());
      const blob = new Blob(state.recordingChunks, { type: 'audio/webm' });
      const dataUrl = await fileToDataUrl(blob);
      nb.voiceNotes = [
        ...(nb.voiceNotes || []),
        {
          id: crypto.randomUUID(),
          title: `Recording ${(nb.voiceNotes?.length || 0) + 1}`,
          durationMs: Date.now() - startAt,
          dataUrl
        }
      ];
      renderVoiceBar(nb);
      scheduleNotebookSave();
    };
    state.recorder = recorder;
    recorder.start();
    btn.textContent = 'Stop ●';
    btn.style.color = '#ef4444';
  } catch {
    alert('Microphone permission is required to record voice notes.');
  }
}

function renderVoiceBar(nb) {
  const bar = el('voiceBar');
  const notes = nb.voiceNotes || [];
  bar.classList.toggle('hidden', notes.length === 0);
  bar.innerHTML = '';
  for (const vn of notes) {
    const wrap = document.createElement('div');
    wrap.style.display = 'inline-flex';
    wrap.style.alignItems = 'center';
    wrap.style.gap = '6px';
    wrap.innerHTML = `<span style="font-size:0.78rem;font-weight:600">${escapeHtml(vn.title)}</span><audio controls src="${vn.dataUrl}" style="height:28px"></audio>`;
    bar.appendChild(wrap);
  }
}

function populateSecondarySelect() {
  const sel = el('secondaryDocSelect');
  sel.innerHTML = state.notebooks
    .filter((n) => !n.isTrashed && n.mimeType !== 'text/keep')
    .map((n) => `<option value="${n.id}">${escapeHtml(n.title)}</option>`)
    .join('');
}

async function moveNotebooksToFolder(ids, folderId) {
  for (const id of ids) {
    const nb = state.notebooks.find((n) => n.id === id);
    if (nb) {
      nb.folderId = folderId || null;
      nb.updatedAtMillis = Date.now();
      nb.dirty = true;
      await putItem('notebooks', nb.id, nb);
    }
  }
  await loadLocalData();
  renderAll();
  queueCloudSync();
}

function exportActivePng() {
  const nb = getActiveNotebook();
  if (!nb) return;
  const url = primaryEngine.exportMergedPng();
  const a = document.createElement('a');
  a.href = url;
  a.download = `${(nb.title || 'notebook').replace(/[^a-z0-9_-]+/gi, '_')}.png`;
  a.click();
}

function openModal(html, setupFn) {
  const backdrop = el('modalBackdrop');
  const box = el('modalBox');
  box.innerHTML = html;
  backdrop.classList.remove('hidden');
  const close = () => backdrop.classList.add('hidden');
  setupFn(box, close);
}

function openNewFolderModal() {
  const parentOptions = `<option value="">Root (Top Level)</option>` +
    state.folders.map((f) => `<option value="${f.id}">${escapeHtml(f.name)}</option>`).join('');
  const colorOptions = FOLDER_COLORS.map((c, i) => `<option value="${c}">${i === 0 ? 'Blue' : c}</option>`).join('');

  openModal(`
    <h3>New Folder</h3>
    <label class="modal-field">Folder Name<input id="mFolderName" type="text" placeholder="e.g. Calculus III" /></label>
    <label class="modal-field">Parent Folder<select id="mFolderParent">${parentOptions}</select></label>
    <label class="modal-field">Accent Color<select id="mFolderColor">${colorOptions}</select></label>
    <div class="modal-actions">
      <button id="mCancel" class="btn-outline" type="button">Cancel</button>
      <button id="mCreate" class="btn-solid" type="button">Create Folder</button>
    </div>
  `, (box, close) => {
    box.querySelector('#mCancel').onclick = close;
    box.querySelector('#mCreate').onclick = async () => {
      const name = box.querySelector('#mFolderName').value.trim();
      if (!name) return;
      const folder = {
        id: crypto.randomUUID(),
        name,
        parentId: box.querySelector('#mFolderParent').value || null,
        colorHex: box.querySelector('#mFolderColor').value,
        createdAt: Date.now(),
        isDeleted: false,
        deletedAt: 0
      };
      await putItem('folders', folder.id, folder);
      if (state.session?.user?.id) {
        await putItem('meta', `foldersDirty_${state.session.user.id}`, true);
      }
      await loadLocalData();
      close();
      renderAll();
      queueCloudSync();
    };
  });
}

function openNewNotebookModal() {
  const styleOpts = PAPER_STYLES.map((s) => `<option value="${s.id}">${s.label}</option>`).join('');
  const coverOpts = COVER_THEMES.map((c) => `<option value="${c.id}">${c.label}</option>`).join('');
  openModal(`
    <h3>Create Notebook</h3>
    <label class="modal-field">Notebook Title<input id="mNbTitle" type="text" value="Untitled Notebook" /></label>
    <label class="modal-field">Paper Template<select id="mNbStyle">${styleOpts}</select></label>
    <label class="modal-field">Cover Style<select id="mNbCover">${coverOpts}</select></label>
    <label class="modal-field">Optional Password Lock<input id="mNbLock" type="password" placeholder="Leave blank for unlocked" /></label>
    <div class="modal-actions">
      <button id="mCancel" class="btn-outline" type="button">Cancel</button>
      <button id="mCreate" class="btn-solid" type="button">Create</button>
    </div>
  `, (box, close) => {
    box.querySelector('#mNbStyle').value = 'RULED';
    box.querySelector('#mCancel').onclick = close;
    box.querySelector('#mCreate').onclick = async () => {
      const id = crypto.randomUUID();
      const nb = {
        id,
        title: box.querySelector('#mNbTitle').value.trim() || 'Untitled Notebook',
        folderId: state.filter.startsWith('folder:') ? state.filter.slice(7) : null,
        paperStyle: box.querySelector('#mNbStyle').value,
        coverTheme: box.querySelector('#mNbCover').value,
        lockPassword: box.querySelector('#mNbLock').value.trim(),
        mimeType: 'application/x-graphite',
        pageCount: 1,
        strokes: [],
        textBoxes: [],
        images: [],
        voiceNotes: [],
        updatedAtMillis: Date.now(),
        dirty: true
      };
      await putItem('notebooks', id, nb);
      await loadLocalData();
      close();
      await openNotebook(id);
      queueCloudSync();
    };
  });
}

function openMoveFolderModal(ids) {
  if (!ids.length) return;
  const opts = `<option value="">Root (Unfiled)</option>` +
    state.folders.map((f) => `<option value="${f.id}">${escapeHtml(f.name)}</option>`).join('');
  openModal(`
    <h3>Move ${ids.length} Item(s)</h3>
    <label class="modal-field">Destination Folder<select id="mDestFolder">${opts}</select></label>
    <div class="modal-actions">
      <button id="mCancel" class="btn-outline" type="button">Cancel</button>
      <button id="mMove" class="btn-solid" type="button">Move</button>
    </div>
  `, (box, close) => {
    box.querySelector('#mCancel').onclick = close;
    box.querySelector('#mMove').onclick = async () => {
      const dest = box.querySelector('#mDestFolder').value || null;
      await moveNotebooksToFolder(ids, dest);
      state.bulkMode = false;
      state.selectedIds.clear();
      el('bulkActionBar').classList.add('hidden');
      close();
    };
  });
}

function confirmDuplicateModal(originalName, suggestedName) {
  return new Promise((resolve) => {
    openModal(`
      <h3>File Already Exists</h3>
      <p class="muted" style="margin:0"><strong>${escapeHtml(originalName)}</strong> already exists in Graphite. Save it again as <strong>${escapeHtml(suggestedName)}</strong>?</p>
      <div class="modal-actions">
        <button id="mDupCancel" class="btn-outline" type="button">Cancel</button>
        <button id="mDupSave" class="btn-solid" type="button">Save as ${escapeHtml(suggestedName)}</button>
      </div>
    `, (box, close) => {
      box.querySelector('#mDupCancel').onclick = () => {
        close();
        resolve(null);
      };
      box.querySelector('#mDupSave').onclick = () => {
        close();
        resolve(suggestedName);
      };
    });
  });
}

function promptUnlockModal(nb) {
  return new Promise((resolve) => {
    openModal(`
      <h3>Unlock "${escapeHtml(nb.title)}"</h3>
      <label class="modal-field">Password<input id="mUnlockPwd" type="password" placeholder="Enter notebook password" /></label>
      <div id="mUnlockErr" style="color:var(--danger);font-size:0.8rem"></div>
      <div class="modal-actions">
        <button id="mUnlockCancel" class="btn-outline" type="button">Cancel</button>
        <button id="mUnlockOk" class="btn-solid" type="button">Unlock</button>
      </div>
    `, (box, close) => {
      box.querySelector('#mUnlockCancel').onclick = () => {
        close();
        resolve(false);
      };
      box.querySelector('#mUnlockOk').onclick = () => {
        if (box.querySelector('#mUnlockPwd').value === nb.lockPassword) {
          close();
          resolve(true);
        } else {
          box.querySelector('#mUnlockErr').textContent = 'Incorrect password.';
        }
      };
    });
  });
}

function updateAccountUi(lastSyncAt = null) {
  const signedIn = Boolean(state.session?.user?.id);
  el('signedOutPanel').classList.toggle('hidden', signedIn);
  el('signedInPanel').classList.toggle('hidden', !signedIn);
  if (signedIn) {
    el('accountEmailText').textContent = state.session.user.email || 'Signed-in Account';
    el('accountUidText').textContent = state.session.user.id;
    el('statNotebooks').textContent = String(state.notebooks.length);
    el('statFolders').textContent = String(state.folders.length);
    el('statBooks').textContent = String(state.books.length);
    if (lastSyncAt) el('statLastSync').textContent = new Date(lastSyncAt).toLocaleTimeString();
    el('syncStatusPill').textContent = 'Cloud Ready';
    el('syncStatusPill').classList.add('online');
  } else {
    el('syncStatusPill').textContent = 'Local Mode';
    el('syncStatusPill').classList.remove('online');
  }
}

function setAuthFeedback(msg) {
  el('authFeedback').textContent = msg || '';
}

function fileToDataUrl(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => resolve(String(r.result));
    r.onerror = reject;
    r.readAsDataURL(file);
  });
}

function escapeHtml(s = '') {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

init();
