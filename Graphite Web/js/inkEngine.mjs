import {
  CANONICAL_PAGE_WIDTH,
  CANONICAL_PAGE_HEIGHT
} from './config.mjs';
import { hexToComposeColorBigInt } from './codecs.mjs';

const PAGE_GAP = 26;

export class StudioCanvasEngine {
  constructor(hostEl, options = {}) {
    this.hostEl = hostEl;
    this.onChange = options.onChange || (() => {});
    this.onToolUpdate = options.onToolUpdate || (() => {});
    this.onPageInfo = options.onPageInfo || (() => {});

    this.notebook = null;
    this.zoom = 1.0;
    this.tool = 'FOUNTAIN_PEN'; // FOUNTAIN_PEN | PEN | HIGHLIGHTER | STROKE_ERASER | PRECISION_ERASER | LASSO | SHAPE | TEXT | LASER
    this.colorHex = '#111827';
    this.widths = {
      FOUNTAIN_PEN: 3.6,
      PEN: 3.0,
      HIGHLIGHTER: 22.0,
      STROKE_ERASER: 18.0,
      PRECISION_ERASER: 16.0,
      SHAPE: 3.4
    };
    this.holdToSnap = true;
    this.shapeMode = 'AUTO'; // AUTO | LINE | RECT | CIRCLE | TRIANGLE | ARROW | STAR
    this.textStyle = {
      fontFamily: 'Default',
      fontSizeSp: 16,
      colorHex: '#1F1F1F',
      isBold: false,
      isItalic: false,
      isUnderline: false,
      isStrikethrough: false,
      textAlign: 'Left'
    };

    this.undoStack = [];
    this.redoStack = [];
    this.laserStrokes = [];
    this.lassoPolygon = null;
    this.selectedStrokeIds = new Set();
    this.lassoDragLast = null;

    this.isDrawing = false;
    this.activeStroke = null;
    this.holdTimer = null;
    this.snappedPreview = null;
    this.lastMoveAt = 0;

    this.pdfDoc = null;
    this.pdfPageCache = new Map();
    this.pageHeights = [CANONICAL_PAGE_HEIGHT];

    this._buildDom();
  }

  _buildDom() {
    this.hostEl.innerHTML = '';
    this.scrollEl = document.createElement('div');
    this.scrollEl.className = 'studio-scroll';

    this.stageEl = document.createElement('div');
    this.stageEl.className = 'studio-stage';

    this.bgCanvas = document.createElement('canvas');
    this.inkCanvas = document.createElement('canvas');
    this.liveCanvas = document.createElement('canvas');
    this.overlayLayer = document.createElement('div');
    this.overlayLayer.className = 'studio-overlay-layer';

    for (const c of [this.bgCanvas, this.inkCanvas, this.liveCanvas]) {
      c.className = 'studio-layer-canvas';
      this.stageEl.appendChild(c);
    }
    this.stageEl.appendChild(this.overlayLayer);
    this.scrollEl.appendChild(this.stageEl);
    this.hostEl.appendChild(this.scrollEl);

    this.liveCanvas.addEventListener('pointerdown', (e) => this._onPointerDown(e));
    this.liveCanvas.addEventListener('pointermove', (e) => this._onPointerMove(e));
    window.addEventListener('pointerup', (e) => this._onPointerUp(e));
    this.scrollEl.addEventListener('scroll', () => this._emitVisiblePage());
  }

  async loadNotebook(notebook, pdfBytes = null) {
    this.notebook = notebook;
    this.undoStack = [];
    this.redoStack = [];
    this.selectedStrokeIds.clear();
    this.lassoPolygon = null;
    this.pdfDoc = null;
    this.pdfPageCache.clear();

    const pageCount = Math.max(1, notebook.pageCount || 1);
    this.pageHeights = Array.from({ length: pageCount }, () => CANONICAL_PAGE_HEIGHT);

    if (pdfBytes && globalThis.pdfjsLib) {
      try {
        this.pdfDoc = await globalThis.pdfjsLib.getDocument({ data: pdfBytes }).promise;
        const count = this.pdfDoc.numPages;
        this.notebook.pageCount = count;
        this.pageHeights = [];
        for (let i = 1; i <= count; i++) {
          const page = await this.pdfDoc.getPage(i);
          const vp = page.getViewport({ scale: 1 });
          const scaledH = Math.round((CANONICAL_PAGE_WIDTH / vp.width) * vp.height);
          this.pageHeights.push(Math.max(400, scaledH));
        }
      } catch (err) {
        console.warn('PDF load inside Ink Studio fell back to paper pages:', err);
      }
    }

    this._resizeStage();
    await this.renderAll();
  }

  getTotalCanonicalHeight() {
    return this.pageHeights.reduce((acc, h, idx) => acc + h + (idx > 0 ? PAGE_GAP : 0), 0);
  }

  getPageTop(pageIndex) {
    let top = 0;
    for (let i = 0; i < pageIndex && i < this.pageHeights.length; i++) {
      top += this.pageHeights[i] + PAGE_GAP;
    }
    return top;
  }

  _resizeStage() {
    const totalH = this.getTotalCanonicalHeight();
    const cssW = Math.round(CANONICAL_PAGE_WIDTH * this.zoom);
    const cssH = Math.round(totalH * this.zoom);
    const dpr = Math.min(window.devicePixelRatio || 1, 2);

    this.stageEl.style.width = `${cssW}px`;
    this.stageEl.style.height = `${cssH}px`;

    for (const c of [this.bgCanvas, this.inkCanvas, this.liveCanvas]) {
      c.style.width = `${cssW}px`;
      c.style.height = `${cssH}px`;
      c.width = Math.max(1, Math.round(CANONICAL_PAGE_WIDTH * dpr));
      c.height = Math.max(1, Math.round(totalH * dpr));
      const ctx = c.getContext('2d');
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    }
  }

  setZoom(nextZoom) {
    this.zoom = Math.min(2.2, Math.max(0.4, nextZoom));
    this._resizeStage();
    this.renderAll();
  }

  addBlankPage() {
    if (!this.notebook) return;
    this.notebook.pageCount = (this.notebook.pageCount || 1) + 1;
    this.pageHeights.push(CANONICAL_PAGE_HEIGHT);
    this._resizeStage();
    this.renderAll();
    this.onChange();
  }

  setPaperStyle(styleId) {
    if (!this.notebook) return;
    this.notebook.paperStyle = styleId;
    this.renderBackground();
    this.onChange();
  }

  async renderAll() {
    await this.renderBackground();
    this.renderStrokes();
    this.renderOverlays();
    this._emitVisiblePage();
  }

  _emitVisiblePage() {
    if (!this.notebook) return;
    const scrollTopCanonical = this.scrollEl.scrollTop / this.zoom;
    let activePage = 1;
    let yCursor = 0;
    for (let i = 0; i < this.pageHeights.length; i++) {
      const mid = yCursor + this.pageHeights[i] * 0.65;
      if (scrollTopCanonical < mid) {
        activePage = i + 1;
        break;
      }
      yCursor += this.pageHeights[i] + PAGE_GAP;
      activePage = i + 1;
    }
    this.onPageInfo(activePage, this.pageHeights.length, this.zoom);
  }

  async renderBackground() {
    const ctx = this.bgCanvas.getContext('2d');
    const totalH = this.getTotalCanonicalHeight();
    ctx.clearRect(0, 0, CANONICAL_PAGE_WIDTH, totalH);

    let yTop = 0;
    for (let i = 0; i < this.pageHeights.length; i++) {
      const h = this.pageHeights[i];
      ctx.save();
      ctx.fillStyle = '#ffffff';
      ctx.shadowColor = 'rgba(0,0,0,0.22)';
      ctx.shadowBlur = 14;
      ctx.fillRect(0, yTop, CANONICAL_PAGE_WIDTH, h);
      ctx.restore();

      if (this.pdfDoc && i < this.pdfDoc.numPages) {
        await this._drawPdfPage(ctx, i + 1, yTop, h);
      } else {
        this._drawPaperTemplate(ctx, this.notebook?.paperStyle || 'RULED', yTop, h);
      }

      // Page number badge
      ctx.save();
      ctx.fillStyle = 'rgba(15, 23, 42, 0.35)';
      ctx.font = '600 12px Inter, sans-serif';
      ctx.fillText(`Page ${i + 1}`, CANONICAL_PAGE_WIDTH - 64, yTop + h - 14);
      ctx.restore();

      yTop += h + PAGE_GAP;
    }
  }

  async _drawPdfPage(ctx, pageNum, yTop, targetH) {
    let cached = this.pdfPageCache.get(pageNum);
    if (!cached) {
      const page = await this.pdfDoc.getPage(pageNum);
      const vp1 = page.getViewport({ scale: 1 });
      const scale = (CANONICAL_PAGE_WIDTH * 1.5) / vp1.width;
      const vp = page.getViewport({ scale });
      const off = document.createElement('canvas');
      off.width = Math.round(vp.width);
      off.height = Math.round(vp.height);
      await page.render({ canvasContext: off.getContext('2d'), viewport: vp }).promise;
      cached = off;
      this.pdfPageCache.set(pageNum, off);
    }
    ctx.drawImage(cached, 0, yTop, CANONICAL_PAGE_WIDTH, targetH);
  }

  _drawPaperTemplate(ctx, style, yTop, h) {
    const w = CANONICAL_PAGE_WIDTH;
    ctx.save();
    ctx.beginPath();
    ctx.rect(0, yTop, w, h);
    ctx.clip();

    const drawLine = (x1, y1, x2, y2, color = '#E5E7EB', lw = 1) => {
      ctx.strokeStyle = color;
      ctx.lineWidth = lw;
      ctx.beginPath();
      ctx.moveTo(x1, yTop + y1);
      ctx.lineTo(x2, yTop + y2);
      ctx.stroke();
    };

    switch (style) {
      case 'BLANK':
        break;
      case 'RULED': {
        const gap = 42;
        for (let y = 76; y < h; y += gap) drawLine(0, y, w, y);
        break;
      }
      case 'DOTTED': {
        ctx.fillStyle = '#CBD5E1';
        const gap = 34;
        for (let x = gap; x < w; x += gap) {
          for (let y = gap; y < h; y += gap) {
            ctx.beginPath();
            ctx.arc(x, yTop + y, 1.5, 0, Math.PI * 2);
            ctx.fill();
          }
        }
        break;
      }
      case 'GRID': {
        const gap = 34;
        for (let x = 0; x < w; x += gap) drawLine(x, 0, x, h);
        for (let y = 0; y < h; y += gap) drawLine(0, y, w, y);
        break;
      }
      case 'HEXAGONAL_GRID': {
        ctx.fillStyle = '#CBD5E1';
        const hex = 28;
        for (let x = hex; x < w; x += hex * 1.732) {
          for (let y = hex; y < h; y += hex * 1.5) {
            ctx.beginPath();
            ctx.arc(x, yTop + y, 1.5, 0, Math.PI * 2);
            ctx.fill();
          }
        }
        break;
      }
      case 'CORNELL_A': {
        drawLine(w * 0.28, 0, w * 0.28, h - 150, 'rgba(0,188,212,0.55)', 1.8);
        drawLine(0, h - 150, w, h - 150, 'rgba(0,188,212,0.55)', 1.8);
        for (let y = 64; y < h - 150; y += 38) drawLine(w * 0.28, y, w, y);
        break;
      }
      case 'CORNELL_B': {
        drawLine(0, 76, w, 76, 'rgba(0,188,212,0.55)', 1.8);
        drawLine(w * 0.25, 76, w * 0.25, h, 'rgba(0,188,212,0.55)', 1.8);
        for (let y = 114; y < h; y += 38) drawLine(w * 0.25, y, w, y);
        break;
      }
      case 'LEGAL': {
        drawLine(w * 0.18, 0, w * 0.18, h, 'rgba(255,82,82,0.68)', 1.8);
        for (let y = 64; y < h; y += 38) drawLine(0, y, w, y, '#BFDBFE', 1.1);
        break;
      }
      case 'ENGINEERING_GRID': {
        const fine = 18;
        let idx = 0;
        for (let x = 0; x < w; x += fine, idx++) {
          const major = idx % 5 === 0;
          drawLine(x, 0, x, h, major ? '#81C784' : '#E8F5E9', major ? 1.4 : 0.7);
        }
        idx = 0;
        for (let y = 0; y < h; y += fine, idx++) {
          const major = idx % 5 === 0;
          drawLine(0, y, w, y, major ? '#81C784' : '#E8F5E9', major ? 1.4 : 0.7);
        }
        break;
      }
      case 'MUSIC_SCORE': {
        const gap = 11;
        for (let top = 74; top + 4 * gap < h - 50; top += 4 * gap + 50) {
          for (let i = 0; i < 5; i++) drawLine(46, top + i * gap, w - 46, top + i * gap, '#64748B', 1.1);
        }
        break;
      }
      case 'GUITAR_TABLATURE': {
        const gap = 10;
        for (let top = 74; top + 5 * gap < h - 50; top += 5 * gap + 50) {
          for (let i = 0; i < 6; i++) drawLine(46, top + i * gap, w - 46, top + i * gap, '#64748B', 1.1);
        }
        break;
      }
      case 'GUITAR_SCORE': {
        const gap = 9;
        for (let top = 64; top + 14 * gap < h - 50;) {
          for (let i = 0; i < 5; i++) drawLine(46, top + i * gap, w - 46, top + i * gap, '#475569', 1.1);
          const tabTop = top + 5 * gap + 22;
          for (let i = 0; i < 6; i++) drawLine(46, tabTop + i * gap, w - 46, tabTop + i * gap, '#64748B', 1.1);
          top = tabTop + 6 * gap + 44;
        }
        break;
      }
    }
    ctx.restore();
  }

  renderStrokes() {
    const ctx = this.inkCanvas.getContext('2d');
    const totalH = this.getTotalCanonicalHeight();
    ctx.clearRect(0, 0, CANONICAL_PAGE_WIDTH, totalH);
    if (!this.notebook) return;

    const strokes = this.notebook.strokes || [];
    // Highlighters first, opaque ink on top
    for (const s of strokes) {
      if (s.isHighlighter) this._drawStroke(ctx, s, this.selectedStrokeIds.has(s.id));
    }
    for (const s of strokes) {
      if (!s.isHighlighter) this._drawStroke(ctx, s, this.selectedStrokeIds.has(s.id));
    }
  }

  _drawStroke(ctx, stroke, isSelected = false) {
    const pts = stroke.points || [];
    if (pts.length === 0) return;

    ctx.save();
    ctx.lineCap = stroke.isHighlighter ? 'butt' : 'round';
    ctx.lineJoin = 'round';
    ctx.globalAlpha = stroke.isHighlighter ? 0.34 : (stroke.alpha ?? 1);
    const baseColor = stroke.colorHex || '#111827';

    if (pts.length === 1) {
      ctx.fillStyle = baseColor;
      ctx.beginPath();
      ctx.arc(pts[0].x, pts[0].y, Math.max(1, (stroke.baseWidth || 3) * 0.5), 0, Math.PI * 2);
      ctx.fill();
      ctx.restore();
      return;
    }

    if (stroke.isFountainPen && !stroke.isHighlighter) {
      // Variable velocity & pressure tapered segments matching S-Pen Fountain Nib feel
      ctx.strokeStyle = baseColor;
      let prevW = stroke.baseWidth || 3.4;
      for (let i = 1; i < pts.length; i++) {
        const p0 = pts[i - 1];
        const p1 = pts[i];
        const dist = Math.hypot(p1.x - p0.x, p1.y - p0.y);
        const dt = Math.max(1, (p1.timestamp || i * 16) - (p0.timestamp || (i - 1) * 16));
        const vel = dist / dt;
        const velocityFactor = Math.max(0.42, Math.min(1.18, 1.12 - vel * 0.24));
        const pressureFactor = 0.55 + (p1.pressure ?? 0.65) * 0.85;
        const taper = i < 3 ? 0.65 + i * 0.12 : i > pts.length - 4 ? 0.65 : 1.0;
        const targetW = Math.max(0.85, (stroke.baseWidth || 3.4) * velocityFactor * pressureFactor * taper);
        const segW = prevW * 0.45 + targetW * 0.55;
        prevW = segW;

        ctx.lineWidth = segW;
        ctx.beginPath();
        ctx.moveTo(p0.x, p0.y);
        ctx.lineTo(p1.x, p1.y);
        ctx.stroke();
      }
    } else {
      ctx.strokeStyle = baseColor;
      ctx.lineWidth = stroke.baseWidth || 3.2;
      ctx.beginPath();
      ctx.moveTo(pts[0].x, pts[0].y);
      for (let i = 1; i < pts.length - 1; i++) {
        const midX = (pts[i].x + pts[i + 1].x) * 0.5;
        const midY = (pts[i].y + pts[i + 1].y) * 0.5;
        ctx.quadraticCurveTo(pts[i].x, pts[i].y, midX, midY);
      }
      const last = pts[pts.length - 1];
      ctx.lineTo(last.x, last.y);
      ctx.stroke();
    }

    if (isSelected) {
      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      for (const p of pts) {
        if (p.x < minX) minX = p.x;
        if (p.y < minY) minY = p.y;
        if (p.x > maxX) maxX = p.x;
        if (p.y > maxY) maxY = p.y;
      }
      ctx.globalAlpha = 1;
      ctx.strokeStyle = '#ff5e1e';
      ctx.lineWidth = 1.6;
      ctx.setLineDash([5, 4]);
      ctx.strokeRect(minX - 6, minY - 6, maxX - minX + 12, maxY - minY + 12);
    }

    ctx.restore();
  }

  renderOverlays() {
    this.overlayLayer.innerHTML = '';
    if (!this.notebook) return;

    // Render images
    for (const img of this.notebook.images || []) {
      const topOffset = this.getPageTop(img.pageIndex || 0);
      const pageH = this.pageHeights[img.pageIndex || 0] || CANONICAL_PAGE_HEIGHT;
      const el = document.createElement('div');
      el.className = 'canvas-image-box';
      el.style.left = `${img.xRatio * 100}%`;
      el.style.top = `${((topOffset + img.yRatio * pageH) / this.getTotalCanonicalHeight()) * 100}%`;
      el.style.width = `${img.widthRatio * 100}%`;
      el.style.height = `${((img.heightRatio * pageH) / this.getTotalCanonicalHeight()) * 100}%`;
      el.style.opacity = String(img.opacity ?? 1);

      const imageTag = document.createElement('img');
      imageTag.src = img.filePath;
      imageTag.draggable = false;
      if (img.isCircleCrop) imageTag.style.borderRadius = '50%';
      el.appendChild(imageTag);

      const delBtn = document.createElement('button');
      delBtn.className = 'overlay-delete-btn';
      delBtn.textContent = '×';
      delBtn.title = 'Remove image';
      delBtn.onclick = (e) => {
        e.stopPropagation();
        this.notebook.images = this.notebook.images.filter((i) => i.id !== img.id);
        this.renderOverlays();
        this.onChange();
      };
      el.appendChild(delBtn);

      this._makeDraggableOverlay(el, img, pageH);
      this.overlayLayer.appendChild(el);
    }

    // Render movable rich text boxes
    for (const box of this.notebook.textBoxes || []) {
      const topOffset = this.getPageTop(box.pageIndex || 0);
      const pageH = this.pageHeights[box.pageIndex || 0] || CANONICAL_PAGE_HEIGHT;
      const el = document.createElement('div');
      el.className = 'canvas-text-box';
      el.style.left = `${box.xRatio * 100}%`;
      el.style.top = `${((topOffset + box.yRatio * pageH) / this.getTotalCanonicalHeight()) * 100}%`;
      el.style.width = box.isAutoWidth ? 'auto' : `${box.widthRatio * 100}%`;
      el.style.maxWidth = '90%';

      const editor = document.createElement('div');
      editor.className = 'canvas-text-editable';
      editor.contentEditable = 'true';
      editor.textContent = box.text;
      editor.style.fontSize = `${Math.round((box.fontSizeSp || 16) * this.zoom)}px`;
      editor.style.color = box.colorHex || '#1F1F1F';
      editor.style.fontWeight = box.isBold ? '700' : '400';
      editor.style.fontStyle = box.isItalic ? 'italic' : 'normal';
      editor.style.textDecoration = [
        box.isUnderline ? 'underline' : '',
        box.isStrikethrough ? 'line-through' : ''
      ].filter(Boolean).join(' ') || 'none';
      editor.style.textAlign = (box.textAlign || 'Left').toLowerCase();
      editor.style.fontFamily = box.fontFamily === 'Monospace'
        ? 'var(--font-mono)'
        : box.fontFamily === 'Serif'
          ? 'Georgia, serif'
          : 'var(--font-sans)';

      editor.addEventListener('input', () => {
        box.text = editor.textContent || '';
        this.onChange();
      });

      const handle = document.createElement('div');
      handle.className = 'overlay-drag-bar';
      handle.innerHTML = '<span>⠿ Text</span><button type="button" class="overlay-delete-btn" title="Delete">×</button>';
      handle.querySelector('button').onclick = (e) => {
        e.stopPropagation();
        this.notebook.textBoxes = this.notebook.textBoxes.filter((b) => b.id !== box.id);
        this.renderOverlays();
        this.onChange();
      };

      el.appendChild(handle);
      el.appendChild(editor);
      this._makeDraggableOverlay(el, box, pageH, handle);
      this.overlayLayer.appendChild(el);
    }
  }

  _makeDraggableOverlay(el, model, pageH, dragTarget = el) {
    let startX = 0, startY = 0, origX = 0, origY = 0, dragging = false;
    dragTarget.addEventListener('pointerdown', (e) => {
      if (e.target.tagName === 'BUTTON') return;
      dragging = true;
      startX = e.clientX;
      startY = e.clientY;
      origX = model.xRatio;
      origY = model.yRatio;
      dragTarget.setPointerCapture(e.pointerId);
    });
    dragTarget.addEventListener('pointermove', (e) => {
      if (!dragging) return;
      const dx = (e.clientX - startX) / (CANONICAL_PAGE_WIDTH * this.zoom);
      const dy = (e.clientY - startY) / (pageH * this.zoom);
      model.xRatio = Math.min(0.92, Math.max(0.01, origX + dx));
      model.yRatio = Math.min(0.94, Math.max(0.01, origY + dy));
      const topOffset = this.getPageTop(model.pageIndex || 0);
      el.style.left = `${model.xRatio * 100}%`;
      el.style.top = `${((topOffset + model.yRatio * pageH) / this.getTotalCanonicalHeight()) * 100}%`;
    });
    dragTarget.addEventListener('pointerup', () => {
      if (!dragging) return;
      dragging = false;
      this.onChange();
    });
  }

  _toCanonicalPoint(e) {
    const rect = this.liveCanvas.getBoundingClientRect();
    const x = ((e.clientX - rect.left) / rect.width) * CANONICAL_PAGE_WIDTH;
    const totalH = this.getTotalCanonicalHeight();
    const y = ((e.clientY - rect.top) / rect.height) * totalH;
    return {
      x: Math.min(CANONICAL_PAGE_WIDTH, Math.max(0, x)),
      y: Math.min(totalH, Math.max(0, y)),
      pressure: e.pressure && e.pressure > 0 ? e.pressure : 0.65,
      timestamp: Date.now()
    };
  }

  _resolvePageAtY(y) {
    let acc = 0;
    for (let i = 0; i < this.pageHeights.length; i++) {
      const h = this.pageHeights[i];
      if (y <= acc + h + PAGE_GAP * 0.5 || i === this.pageHeights.length - 1) {
        return { pageIndex: i, localYRatio: Math.min(0.92, Math.max(0.02, (y - acc) / h)) };
      }
      acc += h + PAGE_GAP;
    }
    return { pageIndex: 0, localYRatio: 0.1 };
  }

  _snapshotUndo() {
    if (!this.notebook) return;
    this.undoStack.push(JSON.stringify(this.notebook.strokes || []));
    if (this.undoStack.length > 40) this.undoStack.shift();
    this.redoStack = [];
  }

  undo() {
    if (!this.notebook || this.undoStack.length === 0) return false;
    this.redoStack.push(JSON.stringify(this.notebook.strokes || []));
    this.notebook.strokes = JSON.parse(this.undoStack.pop());
    this.renderStrokes();
    this.onChange();
    return true;
  }

  redo() {
    if (!this.notebook || this.redoStack.length === 0) return false;
    this.undoStack.push(JSON.stringify(this.notebook.strokes || []));
    this.notebook.strokes = JSON.parse(this.redoStack.pop());
    this.renderStrokes();
    this.onChange();
    return true;
  }

  deleteSelectedStrokes() {
    if (!this.notebook || this.selectedStrokeIds.size === 0) return;
    this._snapshotUndo();
    this.notebook.strokes = (this.notebook.strokes || []).filter((s) => !this.selectedStrokeIds.has(s.id));
    this.selectedStrokeIds.clear();
    this.renderStrokes();
    this.onChange();
  }

  _onPointerDown(e) {
    if (!this.notebook || e.button === 2) return;
    const pt = this._toCanonicalPoint(e);

    if (this.tool === 'TEXT') {
      const { pageIndex, localYRatio } = this._resolvePageAtY(pt.y);
      const box = {
        id: crypto.randomUUID(),
        pageIndex,
        xRatio: Math.min(0.75, Math.max(0.04, pt.x / CANONICAL_PAGE_WIDTH)),
        yRatio: localYRatio,
        widthRatio: 0.36,
        text: 'Tap to type notes...',
        ...this.textStyle,
        isAutoWidth: true
      };
      this.notebook.textBoxes = [...(this.notebook.textBoxes || []), box];
      this.renderOverlays();
      this.onChange();
      return;
    }

    if (this.tool === 'LASSO' && this.selectedStrokeIds.size > 0 && this._hitSelectedBBox(pt)) {
      this.lassoDragLast = pt;
      this.isDrawing = true;
      this._snapshotUndo();
      this.liveCanvas.setPointerCapture(e.pointerId);
      return;
    }

    this.selectedStrokeIds.clear();
    this.isDrawing = true;
    this.snappedPreview = null;
    this.liveCanvas.setPointerCapture(e.pointerId);

    if (this.tool === 'STROKE_ERASER' || this.tool === 'PRECISION_ERASER') {
      this._snapshotUndo();
      this._applyEraser(pt);
      return;
    }

    if (this.tool === 'LASSO') {
      this.lassoPolygon = [pt];
      this._drawLive();
      return;
    }

    if (this.tool === 'LASER') {
      this.activeStroke = { id: crypto.randomUUID(), points: [pt], colorHex: '#FF1744', baseWidth: 4.5 };
      this._drawLive();
      return;
    }

    const isHighlighter = this.tool === 'HIGHLIGHTER';
    const isFountain = this.tool === 'FOUNTAIN_PEN';
    const width = this.widths[this.tool] || 3.4;
    const alphaHex = isHighlighter ? '55' : 'FF';
    const colorArgb = hexToComposeColorBigInt(alphaHex + this.colorHex.replace('#', '').slice(-6)).toString();

    this.activeStroke = {
      id: crypto.randomUUID(),
      points: [pt],
      baseWidth: width,
      colorHex: this.colorHex,
      colorArgb,
      alpha: isHighlighter ? 0.34 : 1,
      isHighlighter,
      isFountainPen: isFountain
    };
    this.lastMoveAt = Date.now();
    this._drawLive();
  }

  _onPointerMove(e) {
    if (!this.isDrawing) return;
    const pt = this._toCanonicalPoint(e);

    if (this.tool === 'LASSO' && this.lassoDragLast) {
      const dx = pt.x - this.lassoDragLast.x;
      const dy = pt.y - this.lassoDragLast.y;
      for (const s of this.notebook.strokes || []) {
        if (this.selectedStrokeIds.has(s.id)) {
          for (const p of s.points) {
            p.x += dx;
            p.y += dy;
          }
        }
      }
      this.lassoDragLast = pt;
      this.renderStrokes();
      return;
    }

    if (this.tool === 'STROKE_ERASER' || this.tool === 'PRECISION_ERASER') {
      this._applyEraser(pt);
      return;
    }

    if (this.tool === 'LASSO') {
      this.lassoPolygon.push(pt);
      this._drawLive();
      return;
    }

    if (!this.activeStroke) return;

    if (this.tool === 'SHAPE') {
      const start = this.activeStroke.points[0];
      this.snappedPreview = buildPresetShapePoints(this.shapeMode === 'AUTO' ? 'RECT' : this.shapeMode, start, pt);
      this.activeStroke.points = this.snappedPreview;
      this._drawLive();
      return;
    }

    if (this.snappedPreview) {
      // Allow angle/radius adjustment after Hold-to-Snap triggers!
      const anchor = this.activeStroke.points[0];
      if (this.snappedPreview.kind === 'LINE') {
        this.activeStroke.points = [anchor, pt];
      } else {
        this.activeStroke.points = buildPresetShapePoints(this.snappedPreview.kind, anchor, pt);
      }
      this._drawLive();
      return;
    }

    this.activeStroke.points.push(pt);
    this.lastMoveAt = Date.now();
    clearTimeout(this.holdTimer);

    if (this.holdToSnap && (this.tool === 'PEN' || this.tool === 'FOUNTAIN_PEN' || this.tool === 'HIGHLIGHTER')) {
      this.holdTimer = setTimeout(() => {
        if (!this.isDrawing || !this.activeStroke || this.activeStroke.points.length < 5) return;
        const snapped = recognizeHoldShape(this.activeStroke.points);
        if (snapped) {
          this.snappedPreview = snapped;
          this.activeStroke.points = snapped;
          this._drawLive();
        }
      }, 460);
    }

    this._drawLive();
  }

  _onPointerUp() {
    if (!this.isDrawing) return;
    this.isDrawing = false;
    clearTimeout(this.holdTimer);

    if (this.lassoDragLast) {
      this.lassoDragLast = null;
      this.onChange();
      return;
    }

    if (this.tool === 'LASSO' && this.lassoPolygon?.length > 2) {
      for (const s of this.notebook.strokes || []) {
        if ((s.points || []).some((p) => isPointInPolygon(p, this.lassoPolygon))) {
          this.selectedStrokeIds.add(s.id);
        }
      }
      this.lassoPolygon = null;
      this._clearLive();
      this.renderStrokes();
      return;
    }

    if (this.tool === 'LASER' && this.activeStroke) {
      const trace = this.activeStroke;
      this.activeStroke = null;
      this.laserStrokes.push(trace);
      this._drawLive();
      setTimeout(() => {
        this.laserStrokes = this.laserStrokes.filter((l) => l.id !== trace.id);
        this._drawLive();
      }, 1900);
      return;
    }

    if (this.activeStroke && this.activeStroke.points.length > 0 && this.notebook) {
      this._snapshotUndo();
      this.notebook.strokes = [...(this.notebook.strokes || []), this.activeStroke];
      this.activeStroke = null;
      this.snappedPreview = null;
      this._clearLive();
      this.renderStrokes();
      this.onChange();
    } else {
      this.activeStroke = null;
      this.snappedPreview = null;
      this._clearLive();
    }
  }

  _applyEraser(pt) {
    const r = this.widths[this.tool] || 16;
    const strokes = this.notebook?.strokes || [];
    let modified = false;

    if (this.tool === 'STROKE_ERASER') {
      const filtered = strokes.filter((s) => !(s.points || []).some((p) => Math.hypot(p.x - pt.x, p.y - pt.y) <= r));
      if (filtered.length !== strokes.length) {
        this.notebook.strokes = filtered;
        modified = true;
      }
    } else {
      const next = [];
      for (const s of strokes) {
        const pts = s.points || [];
        let run = [];
        let splitHit = false;
        for (const p of pts) {
          if (Math.hypot(p.x - pt.x, p.y - pt.y) <= r) {
            splitHit = true;
            if (run.length >= 2) {
              next.push({ ...s, id: next.length ? crypto.randomUUID() : s.id, points: run });
            }
            run = [];
          } else {
            run.push(p);
          }
        }
        if (splitHit) {
          modified = true;
          if (run.length >= 2) next.push({ ...s, id: crypto.randomUUID(), points: run });
        } else {
          next.push(s);
        }
      }
      if (modified) this.notebook.strokes = next;
    }

    if (modified) {
      this.renderStrokes();
      this.onChange();
    }
  }

  _hitSelectedBBox(pt) {
    for (const s of this.notebook?.strokes || []) {
      if (!this.selectedStrokeIds.has(s.id)) continue;
      if ((s.points || []).some((p) => Math.hypot(p.x - pt.x, p.y - pt.y) < 28)) return true;
    }
    return false;
  }

  _clearLive() {
    const ctx = this.liveCanvas.getContext('2d');
    ctx.clearRect(0, 0, CANONICAL_PAGE_WIDTH, this.getTotalCanonicalHeight());
  }

  _drawLive() {
    const ctx = this.liveCanvas.getContext('2d');
    ctx.clearRect(0, 0, CANONICAL_PAGE_WIDTH, this.getTotalCanonicalHeight());
    if (this.activeStroke) {
      this._drawStroke(ctx, this.activeStroke, false);
    }
    for (const l of this.laserStrokes) {
      ctx.save();
      ctx.shadowColor = '#ff1744';
      ctx.shadowBlur = 14;
      this._drawStroke(ctx, l, false);
      ctx.restore();
    }
    if (this.lassoPolygon?.length > 1) {
      ctx.save();
      ctx.strokeStyle = '#ff5e1e';
      ctx.lineWidth = 2;
      ctx.setLineDash([6, 4]);
      ctx.beginPath();
      ctx.moveTo(this.lassoPolygon[0].x, this.lassoPolygon[0].y);
      for (const p of this.lassoPolygon) ctx.lineTo(p.x, p.y);
      ctx.stroke();
      ctx.restore();
    }
  }

  exportMergedPng() {
    const totalH = this.getTotalCanonicalHeight();
    const out = document.createElement('canvas');
    out.width = CANONICAL_PAGE_WIDTH;
    out.height = totalH;
    const ctx = out.getContext('2d');
    ctx.drawImage(this.bgCanvas, 0, 0, CANONICAL_PAGE_WIDTH, totalH);
    ctx.drawImage(this.inkCanvas, 0, 0, CANONICAL_PAGE_WIDTH, totalH);
    return out.toDataURL('image/png');
  }
}

function isPointInPolygon(point, polygon) {
  let inside = false;
  for (let i = 0, j = polygon.length - 1; i < polygon.length; j = i++) {
    const pi = polygon[i], pj = polygon[j];
    if ((pi.y > point.y) !== (pj.y > point.y) &&
      point.x < ((pj.x - pi.x) * (point.y - pi.y)) / (pj.y - pi.y + 1e-6) + pi.x) {
      inside = !inside;
    }
  }
  return inside;
}

function buildPresetShapePoints(kind, p0, p1) {
  const minX = Math.min(p0.x, p1.x), maxX = Math.max(p0.x, p1.x);
  const minY = Math.min(p0.y, p1.y), maxY = Math.max(p0.y, p1.y);
  const pts = [];
  if (kind === 'LINE') {
    pts.push({ ...p0 }, { ...p1 });
  } else if (kind === 'ARROW') {
    const angle = Math.atan2(p1.y - p0.y, p1.x - p0.x);
    const head = Math.max(18, Math.min(34, Math.hypot(p1.x - p0.x, p1.y - p0.y) * 0.2));
    pts.push(
      { ...p0 },
      { ...p1 },
      { x: p1.x - head * Math.cos(angle - Math.PI / 6), y: p1.y - head * Math.sin(angle - Math.PI / 6), pressure: 0.7, timestamp: p1.timestamp },
      { ...p1 },
      { x: p1.x - head * Math.cos(angle + Math.PI / 6), y: p1.y - head * Math.sin(angle + Math.PI / 6), pressure: 0.7, timestamp: p1.timestamp }
    );
  } else if (kind === 'RECT') {
    pts.push(
      { x: minX, y: minY, pressure: 0.7, timestamp: p0.timestamp },
      { x: maxX, y: minY, pressure: 0.7, timestamp: p0.timestamp },
      { x: maxX, y: maxY, pressure: 0.7, timestamp: p0.timestamp },
      { x: minX, y: maxY, pressure: 0.7, timestamp: p0.timestamp },
      { x: minX, y: minY, pressure: 0.7, timestamp: p0.timestamp }
    );
  } else if (kind === 'TRIANGLE') {
    pts.push(
      { x: (minX + maxX) / 2, y: minY, pressure: 0.7, timestamp: p0.timestamp },
      { x: maxX, y: maxY, pressure: 0.7, timestamp: p0.timestamp },
      { x: minX, y: maxY, pressure: 0.7, timestamp: p0.timestamp },
      { x: (minX + maxX) / 2, y: minY, pressure: 0.7, timestamp: p0.timestamp }
    );
  } else if (kind === 'STAR') {
    const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
    const outer = Math.max(24, Math.hypot(maxX - minX, maxY - minY) * 0.48);
    const inner = outer * 0.42;
    for (let i = 0; i <= 10; i++) {
      const r = i % 2 === 0 ? outer : inner;
      const a = -Math.PI / 2 + (i * Math.PI) / 5;
      pts.push({ x: cx + r * Math.cos(a), y: cy + r * Math.sin(a), pressure: 0.7, timestamp: p0.timestamp });
    }
  } else {
    const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
    const rx = Math.max(12, (maxX - minX) / 2), ry = Math.max(12, (maxY - minY) / 2);
    for (let i = 0; i <= 48; i++) {
      const a = (i / 48) * Math.PI * 2;
      pts.push({ x: cx + rx * Math.cos(a), y: cy + ry * Math.sin(a), pressure: 0.7, timestamp: p0.timestamp });
    }
  }
  pts.kind = kind;
  return pts;
}

function recognizeHoldShape(pts) {
  if (pts.length < 5) return null;
  const start = pts[0], end = pts[pts.length - 1];
  let pathLen = 0;
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
  for (let i = 0; i < pts.length; i++) {
    const p = pts[i];
    if (p.x < minX) minX = p.x;
    if (p.y < minY) minY = p.y;
    if (p.x > maxX) maxX = p.x;
    if (p.y > maxY) maxY = p.y;
    if (i > 0) pathLen += Math.hypot(p.x - pts[i - 1].x, p.y - pts[i - 1].y);
  }
  const direct = Math.hypot(end.x - start.x, end.y - start.y);
  if (pathLen < 24) return null;

  // Line detection: high straightness ratio
  if (direct / pathLen > 0.88) {
    const snapped = [{ ...start }, { ...end }];
    snapped.kind = 'LINE';
    return snapped;
  }

  // Closed shape classification if start & end are relatively close
  const boxW = Math.max(1, maxX - minX), boxH = Math.max(1, maxY - minY);
  const diag = Math.hypot(boxW, boxH);
  if (direct < diag * 0.42) {
    const cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
    const meanR = pts.reduce((s, p) => s + Math.hypot(p.x - cx, p.y - cy), 0) / pts.length;
    const variance = pts.reduce((s, p) => s + Math.abs(Math.hypot(p.x - cx, p.y - cy) - meanR), 0) / pts.length;
    if (variance / Math.max(1, meanR) < 0.22) {
      return buildPresetShapePoints('CIRCLE', { x: minX, y: minY, timestamp: end.timestamp }, { x: maxX, y: maxY, timestamp: end.timestamp });
    }
    return buildPresetShapePoints('RECT', { x: minX, y: minY, timestamp: end.timestamp }, { x: maxX, y: maxY, timestamp: end.timestamp });
  }
  return null;
}
