(() => {
  const MAX_ELEMENTS = 1500;
  const MAX_VISITED = 20000;
  const MAX_FONTS = 12;
  const MAX_SCALE = 16;
  const MAX_PALETTE = 12;
  const MAX_SPACING = 16;
  const MAX_RADII = 12;
  const MAX_SECTIONS = 24;

  const vw = Math.max(window.innerWidth || 1440, 1);
  const vh = Math.max(window.innerHeight || 900, 1);
  const docH = Math.max(
    (document.documentElement && document.documentElement.scrollHeight) || vh,
    vh
  );

  const isVisible = (el, cs, rect) => {
    if (!cs || !rect) return false;
    if (cs.display === "none" || cs.visibility === "hidden") return false;
    const op = parseFloat(cs.opacity);
    if (!Number.isNaN(op) && op <= 0) return false;
    return rect.width > 0 && rect.height > 0;
  };

  const toHex = (colorStr) => {
    if (!colorStr || colorStr === "transparent") return null;
    const m = colorStr.match(
      /rgba?\(\s*(\d+(?:\.\d+)?)\s*[,\s]\s*(\d+(?:\.\d+)?)\s*[,\s]\s*(\d+(?:\.\d+)?)(?:\s*[,/]\s*(\d+(?:\.\d+)?))?\s*\)/i
    );
    if (!m) return null;
    if (m[4] !== undefined && parseFloat(m[4]) <= 0.05) return null;
    const clamp = (n) => Math.max(0, Math.min(255, Math.round(parseFloat(n))));
    const h = (n) => clamp(n).toString(16).padStart(2, "0");
    return "#" + h(m[1]) + h(m[2]) + h(m[3]);
  };

  const hasDirectText = (el) => {
    let chars = 0;
    for (let n = el.firstChild; n; n = n.nextSibling) {
      if (n.nodeType === 3) {
        const t = (n.nodeValue || "").trim();
        if (t.length > 0) chars += t.length;
      }
    }
    return chars;
  };

  const firstFamily = (fontFamily) => {
    if (!fontFamily) return "";
    const raw = fontFamily.split(",")[0] || "";
    return raw.trim().replace(/^["']+|["']+$/g, "").slice(0, 80);
  };

  const parsePx = (v) => {
    if (!v || v === "normal" || v === "auto" || v === "none") return null;
    const m = String(v).match(/^(-?\d+(?:\.\d+)?)px$/);
    if (!m) return null;
    const n = parseFloat(m[1]);
    return Number.isFinite(n) ? Math.round(n) : null;
  };

  // Hidden subtrees (menus, a hidden cookie banner) must not use up the budget.
  const collectElements = (root, maxElements) => {
    const out = [];
    const visited = new Set();
    let hasShadow = false;
    const visit = (el) => {
      if (!el || out.length >= maxElements || visited.size >= MAX_VISITED || visited.has(el)) return;
      visited.add(el);
      if (getComputedStyle(el).display === "none") return;
      out.push(el);
      if (out.length >= maxElements) return;
      if (el.shadowRoot) {
        hasShadow = true;
        const kids = el.shadowRoot.children;
        for (let i = 0; i < kids.length && out.length < maxElements; i++) {
          visit(kids[i]);
        }
        return;
      }
      const tag = (el.tagName || "").toLowerCase();
      if (tag === "slot" && typeof el.assignedElements === "function") {
        const assigned = el.assignedElements({ flatten: true });
        if (assigned.length > 0) {
          for (let i = 0; i < assigned.length && out.length < maxElements; i++) {
            visit(assigned[i]);
          }
          return;
        }
      }
      const kids = el.children;
      for (let i = 0; i < kids.length && out.length < maxElements; i++) {
        visit(kids[i]);
      }
    };
    if (root) {
      if (root.shadowRoot) {
        hasShadow = true;
        const kids = root.shadowRoot.children;
        for (let i = 0; i < kids.length && out.length < maxElements; i++) {
          visit(kids[i]);
        }
      } else {
        const kids = root.children;
        for (let i = 0; i < kids.length && out.length < maxElements; i++) {
          visit(kids[i]);
        }
      }
    }
    return { elements: out, hasShadow };
  };

  const { elements: all, hasShadow } = collectElements(document.body, MAX_ELEMENTS);

  const hasVisiblePassword = () => {
    const inputs = document.querySelectorAll('input[type="password"]');
    const limit = Math.min(inputs.length, 50);
    for (let i = 0; i < limit; i++) {
      const el = inputs[i];
      if (el.disabled || el.hidden) continue;
      const cs = getComputedStyle(el);
      const rect = el.getBoundingClientRect();
      if (isVisible(el, cs, rect)) return true;
    }
    if (hasShadow) {
      let checked = 0;
      for (let i = 0; i < all.length && checked < 50; i++) {
        const el = all[i];
        if ((el.tagName || "").toLowerCase() !== "input") continue;
        if ((el.type || "").toLowerCase() !== "password") continue;
        checked += 1;
        if (el.disabled || el.hidden) continue;
        const cs = getComputedStyle(el);
        const rect = el.getBoundingClientRect();
        if (isVisible(el, cs, rect)) return true;
      }
    }
    return false;
  };

  if (hasVisiblePassword()) {
    return { has_password: true };
  }

  const fontWeights = new Map();
  const typeSizes = new Set();
  const paletteAreas = new Map();
  const spacingSteps = new Set();
  const radiiSteps = new Set();
  let visibleTextElements = 0;
  let hasAnimations = false;
  let hasTransitions = false;

  const rootBg =
    toHex(document.body && getComputedStyle(document.body).backgroundColor) ||
    toHex(document.documentElement && getComputedStyle(document.documentElement).backgroundColor) ||
    "#ffffff";
  paletteAreas.set(rootBg, vw * vh);

  const bestGrid = { columns: 1, layout: "block", template: "", area: 0 };
  const visitLimit = Math.min(all.length, MAX_ELEMENTS);

  for (let i = 0; i < visitLimit; i++) {
    const el = all[i];
    const tag = (el.tagName || "").toLowerCase();
    if (tag === "script" || tag === "style" || tag === "noscript" || tag === "template") {
      continue;
    }
    const cs = getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    if (!isVisible(el, cs, rect)) continue;

    const area = Math.min(rect.width, vw) * Math.min(rect.height, vh * 4);
    const bg = toHex(cs.backgroundColor);
    if (bg && area > 0) {
      paletteAreas.set(bg, (paletteAreas.get(bg) || 0) + area);
    }

    const textChars = hasDirectText(el);
    if (textChars > 0) {
      visibleTextElements += 1;
      const fam = firstFamily(cs.fontFamily);
      if (fam) {
        const w = Math.max(1, Math.min(textChars, 500));
        fontWeights.set(fam, (fontWeights.get(fam) || 0) + w);
      }
      const fs = parsePx(cs.fontSize);
      if (fs !== null && fs >= 6 && fs <= 240) {
        typeSizes.add(fs);
      }
    }

    const spProps = [
      cs.gap,
      cs.rowGap,
      cs.columnGap,
      cs.paddingTop,
      cs.paddingRight,
      cs.paddingBottom,
      cs.paddingLeft,
      cs.marginTop,
      cs.marginBottom,
    ];
    for (let j = 0; j < spProps.length; j++) {
      const px = parsePx(spProps[j]);
      if (px !== null && px >= 1 && px <= 256) spacingSteps.add(px);
    }

    const borderW = parsePx(cs.borderTopWidth) || 0;
    if (bg || borderW > 0) {
      const rad = parsePx(cs.borderTopLeftRadius);
      if (rad !== null && rad >= 0 && rad <= 256) radiiSteps.add(rad);
    }

    if (!hasAnimations && cs.animationName && cs.animationName !== "none") {
      hasAnimations = true;
    }
    if (!hasTransitions && cs.transitionDuration) {
      const durs = cs.transitionDuration.split(",");
      for (let j = 0; j < durs.length; j++) {
        if (parseFloat(durs[j]) > 0) {
          hasTransitions = true;
          break;
        }
      }
    }

    if (cs.display === "grid" || cs.display === "inline-grid") {
      const tpl = (cs.gridTemplateColumns || "").trim();
      const tracks = tpl && tpl !== "none" ? tpl.split(/\s+/).filter(Boolean).length : 1;
      if (tracks >= 2 && (tracks > bestGrid.columns || (tracks === bestGrid.columns && area > bestGrid.area))) {
        bestGrid.columns = Math.min(tracks, 24);
        bestGrid.layout = "grid";
        bestGrid.template = tpl.slice(0, 80);
        bestGrid.area = area;
      }
    } else if ((cs.display === "flex" || cs.display === "inline-flex") &&
               (cs.flexDirection === "row" || cs.flexDirection === "row-reverse")) {
      const kids = el.children;
      let firstTop = null;
      let cols = 0;
      const kidLim = Math.min(kids.length, 24);
      for (let k = 0; k < kidLim; k++) {
        const kr = kids[k].getBoundingClientRect();
        if (kr.width <= 0 || kr.height <= 0) continue;
        if (firstTop === null) {
          firstTop = kr.top;
          cols = 1;
        } else if (Math.abs(kr.top - firstTop) <= 24) {
          cols += 1;
        }
      }
      if (cols >= 2 && bestGrid.layout !== "grid" &&
          (cols > bestGrid.columns || (cols === bestGrid.columns && area > bestGrid.area))) {
        bestGrid.columns = Math.min(cols, 24);
        bestGrid.layout = "flex";
        bestGrid.template = "";
        bestGrid.area = area;
      }
    }
  }

  const totalFontW = Array.from(fontWeights.values()).reduce((a, b) => a + b, 0) || 1;
  const fonts = Array.from(fontWeights.entries())
    .sort((a, b) => b[1] - a[1])
    .slice(0, MAX_FONTS)
    .map(([family, w]) => ({ family, share: Math.round((w / totalFontW) * 1000) / 1000 }));

  const totalArea = Array.from(paletteAreas.values()).reduce((a, b) => a + b, 0) || 1;
  const palette = Array.from(paletteAreas.entries())
    .sort((a, b) => b[1] - a[1])
    .slice(0, MAX_PALETTE)
    .map(([color, a]) => ({ color, share: Math.round((a / totalArea) * 1000) / 1000 }));

  const SECTION_TAGS = new Set(["header", "nav", "main", "aside", "section", "article", "footer"]);
  const sections = [];
  // 3D transforms and huge canvases give positions no layout can use.
  const isPlaced = (rect) =>
    [rect.left, rect.top, rect.width, rect.height].every((n) => Math.abs(n) <= 100000);
  let tablesCount = 0;
  let chartsCount = 0;
  let formsCount = 0;
  let navsCount = 0;

  if (hasShadow) {
    for (let i = 0; i < all.length; i++) {
      const el = all[i];
      const tag = (el.tagName || "").toLowerCase();
      if (tag === "script" || tag === "style" || tag === "noscript" || tag === "template") {
        continue;
      }
      const role = (el.getAttribute("role") || "").trim().toLowerCase().slice(0, 32);
      if (tablesCount < 1000 && (tag === "table" || role === "table" || role === "grid")) {
        tablesCount += 1;
      }
      if (
        chartsCount < 1000 &&
        (tag === "canvas" ||
          (tag === "svg" && role === "img") ||
          el.hasAttribute("data-chart") ||
          (typeof el.className === "string" && /chart/i.test(el.className)))
      ) {
        chartsCount += 1;
      }
      if (formsCount < 1000 && tag === "form") {
        formsCount += 1;
      }
      if (navsCount < 1000 && (tag === "nav" || role === "navigation")) {
        navsCount += 1;
      }
      if (sections.length < MAX_SECTIONS && (SECTION_TAGS.has(tag) || el.hasAttribute("role"))) {
        const cs = getComputedStyle(el);
        const rect = el.getBoundingClientRect();
        if (isVisible(el, cs, rect) && isPlaced(rect)) {
          sections.push({
            tag: tag.slice(0, 32),
            role: role || null,
            x: Math.round(rect.left),
            y: Math.round(rect.top),
            w: Math.round(rect.width),
            h: Math.round(rect.height),
          });
        }
      }
    }
  } else {
    const sectionEls = document.querySelectorAll(
      "header, nav, main, aside, section, article, footer, [role]"
    );
    const secLim = Math.min(sectionEls.length, 2000);
    for (let i = 0; i < secLim && sections.length < MAX_SECTIONS; i++) {
      const el = sectionEls[i];
      const cs = getComputedStyle(el);
      const rect = el.getBoundingClientRect();
      if (!isVisible(el, cs, rect) || !isPlaced(rect)) continue;
      const role = (el.getAttribute("role") || "").trim().toLowerCase().slice(0, 32);
      sections.push({
        tag: (el.tagName || "").toLowerCase().slice(0, 32),
        role: role || null,
        x: Math.round(rect.left),
        y: Math.round(rect.top),
        w: Math.round(rect.width),
        h: Math.round(rect.height),
      });
    }

    const countSel = (sel) => Math.min(document.querySelectorAll(sel).length, 1000);
    const chartEls = new Set();
    const chartList = document.querySelectorAll('canvas, svg[role="img"], [data-chart], [class*="chart" i]');
    for (let i = 0; i < Math.min(chartList.length, 1000); i++) {
      chartEls.add(chartList[i]);
    }
    tablesCount = countSel('table, [role="table"], [role="grid"]');
    chartsCount = chartEls.size;
    formsCount = countSel("form");
    navsCount = countSel('nav, [role="navigation"]');
  }

  const viewports = Math.max(docH / vh, 1);
  const densityScore = Math.round((visibleTextElements / viewports) * 100) / 100;

  return {
    has_password: false,
    title: String(document.title || "").trim().slice(0, 200),
    fonts,
    type_scale: Array.from(typeSizes).sort((a, b) => a - b).slice(0, MAX_SCALE),
    palette,
    spacing: Array.from(spacingSteps).sort((a, b) => a - b).slice(0, MAX_SPACING),
    radii: Array.from(radiiSteps).sort((a, b) => a - b).slice(0, MAX_RADII),
    grid: {
      columns: bestGrid.columns,
      layout: bestGrid.layout,
      template: bestGrid.template,
    },
    sections,
    motion: {
      animations: hasAnimations,
      transitions: hasTransitions,
    },
    counts: {
      tables: tablesCount,
      charts: chartsCount,
      forms: formsCount,
      navs: navsCount,
    },
    density_score: densityScore,
  };
})();
