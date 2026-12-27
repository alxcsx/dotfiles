(() => {
  const MAX_NODES = 4000;
  const MAX_TEXT = 1600;
  const NOT_TEXT = "script, style, noscript, template";

  const CMP_SELECTORS = [
    "#onetrust-consent-sdk",
    "#onetrust-banner-sdk",
    "#onetrust-pc-sdk",
    ".onetrust-pc-dark-filter",
    "#CybotCookiebotDialog",
    "#CybotCookiebotDialogBodyUnderlay",
    "#didomi-host",
    "#didomi-popup",
    ".didomi-popup-backdrop",
    ".didomi-consent-popup-backdrop",
    "#usercentrics-root",
    "#usercentrics-cmp-ui",
    "#qc-cmp2-container",
    ".qc-cmp2-container",
    "#truste-consent-track",
    "#consent_blackbar",
    ".truste_overlay",
    ".truste_box_overlay",
    "#klaro",
    ".klaro",
    ".cky-consent-container",
    ".cky-overlay",
    ".cky-modal",
    "#cmplz-cookiebanner-container",
    ".cmplz-cookiebanner",
    ".osano-cm-window",
    ".osano-cm-dialog",
    "#iubenda-cs-banner",
    ".iubenda-cs-container",
    "#BorlabsCookieBox",
    "#cookie-law-info-bar",
    "#cookie-notice",
    "[id^='sp_message_container_']",
    "#axeptio_overlay",
    "#termly-code-snippet-support",
    "#cookiescript_injected",
    "#cookiefirst-root",
    "#ccc-overlay",
    "#ccc-notify",
    ".fc-consent-root",
    ".fc-dialog-overlay",
    "#cc-main",
    ".cc-window",
    ".cc-banner",
  ];

  const CMP_SELECTOR = CMP_SELECTORS.join(",");

  const PROTECTED_TAGS = new Set(["html", "body", "main", "header", "nav", "article"]);
  const PROTECTED_ROLES = new Set(["main", "navigation", "banner"]);

  const ID_CLASS_RE =
    /(?:^|[\s_-])(?:cookie[s]?|consent(?:imento|imiento|ement)?|gdpr|rgpd|lgpd|ccpa|dsgvo|einwilligung|onetrust|cookiebot|didomi|usercentrics|complianz|klaro|iubenda|cookieyes|osano|trustarc|truste|quantcast|cookiebanner|cookiebar|cookienotice|cookiewall|cookiebox|cookiemodal|cookiepopup|cookieconsent)(?:$|[\s_-])|cookie[-_]?(?:banner|bar|notice|modal|popup|dialog|overlay|wall|box|consent|policy|settings|pref)|privac(?:y|idade)[-_ ]?(?:banner|modal|notice|popup|consent)/i;

  const TEXT_TOPIC_RE =
    /\bcookies?\b|\bconsent(?:imento|imiento|ement)?\b|\beinwilligung\b|\bconsenso\b|\btoestemming\b|\bgdpr\b|\brgpd\b|\blgpd\b|\bdsgvo\b/i;

  const TEXT_ACTION_RE =
    /\b(?:uses?|use|using|usamos|utilizamos|utilisons|verwenden|nutzen|gebruiken|utilizza|usiamo|accept|reject|decline|allow|agree|deny|manage|settings|preferences|policy|notice|consent|aceitar|recusar|rejeitar|gerenciar|prefer[eê]ncias|pol[ií]tica|aceptar|rechazar|configurar|accepter|refuser|param[eé]trer|akzeptieren|ablehnen|einstellungen|accetta|rifiuta|accepteren|weigeren|instellingen|datenschutz|privacidad|privacidade|privacy|confidentialit[eé]|gdpr|rgpd|lgpd|dsgvo|consentimento|consentimiento|consentement|einwilligung|consenso|toestemming)\b/i;

  const BACKDROP_RE =
    /(?:overlay|backdrop|underlay|modal|mask|curtain|dim|blocker|cookie|consent)/i;

  const getAttrText = (el) => {
    const id = typeof el.id === "string" ? el.id : "";
    const cls =
      typeof el.className === "string"
        ? el.className
        : el.className && typeof el.className.baseVal === "string"
          ? el.className.baseVal
          : "";
    const label = el.getAttribute ? el.getAttribute("aria-label") || "" : "";
    return (id + " " + cls + " " + label).trim();
  };

  const isProtected = (el) => {
    const tag = (el.tagName || "").toLowerCase();
    if (PROTECTED_TAGS.has(tag)) return true;
    const role = (el.getAttribute && (el.getAttribute("role") || "")).trim().toLowerCase();
    if (PROTECTED_ROLES.has(role)) return true;
    try {
      if (el.querySelector && el.querySelector("main")) return true;
    } catch (_) {}
    return false;
  };

  const hideEl = (el) => {
    try {
      el.style.setProperty("display", "none", "important");
      el.style.setProperty("visibility", "hidden", "important");
      el.style.setProperty("pointer-events", "none", "important");
      return true;
    } catch (_) {
      return false;
    }
  };

  const injectStyle = (root) => {
    try {
      const style = document.createElement("style");
      style.setAttribute("data-agent-kit-declutter", "1");
      style.textContent =
        CMP_SELECTOR +
        " { display: none !important; visibility: hidden !important; pointer-events: none !important; }";
      if (root === document) {
        const host = document.head || document.documentElement;
        if (host) host.appendChild(style);
      } else if (root && typeof root.appendChild === "function") {
        root.appendChild(style);
      }
    } catch (_) {}
  };

  const matchesCmp = (el) => {
    try {
      return typeof el.matches === "function" && el.matches(CMP_SELECTOR);
    } catch (_) {
      return false;
    }
  };

  const isOverlayLike = (el, cs) => {
    const tag = (el.tagName || "").toLowerCase();
    const role = (el.getAttribute && (el.getAttribute("role") || "")).trim().toLowerCase();
    return (
      cs.position === "fixed" ||
      cs.position === "sticky" ||
      tag === "dialog" ||
      role === "dialog" ||
      role === "alertdialog" ||
      (el.getAttribute && el.getAttribute("aria-modal") === "true")
    );
  };

  // Text of `el` through open shadow roots, up to a little over MAX_TEXT characters.
  const textOf = (el, skipSelector) => {
    let text = "";
    let nodes = 0;
    const read = (node) => {
      if (text.length > MAX_TEXT || nodes >= MAX_NODES) return;
      nodes += 1;
      if (node.nodeType === 3) {
        text = (text + " " + node.nodeValue).replace(/\s+/g, " ");
        return;
      }
      if (node.nodeType === 1 && node !== el && node.matches(skipSelector)) return;
      if (node.shadowRoot) node.shadowRoot.childNodes.forEach(read);
      node.childNodes.forEach(read);
    };
    read(el);
    return text.trim();
  };

  const isConsentCandidate = (el, cs) => {
    if (isProtected(el)) return false;
    if (!isOverlayLike(el, cs)) return false;
    const attrs = getAttrText(el);
    if (attrs && ID_CLASS_RE.test(attrs)) return true;
    const text = textOf(el, NOT_TEXT);
    if (text.length === 0 || text.length > MAX_TEXT || !TEXT_ACTION_RE.test(text)) return false;
    // A banner explains cookies in prose; a sidebar or footer only links to the policy.
    return TEXT_TOPIC_RE.test(textOf(el, NOT_TEXT + ", a, button, [role='button']"));
  };

  injectStyle(document);

  let hidden = 0;
  let visitedCount = 0;
  const visited = new Set();
  const backdropCandidates = [];
  const vw = Math.max(window.innerWidth || 1440, 1);
  const vh = Math.max(window.innerHeight || 900, 1);

  const walk = (el) => {
    if (!el || visitedCount >= MAX_NODES || visited.has(el)) return;
    visited.add(el);
    visitedCount += 1;

    const tag = (el.tagName || "").toLowerCase();
    if (tag === "script" || tag === "style" || tag === "noscript" || tag === "template") {
      return;
    }

    if (matchesCmp(el) && !isProtected(el)) {
      if (hideEl(el)) hidden += 1;
      return;
    }

    let cs = null;
    let rect = null;
    try {
      cs = getComputedStyle(el);
      rect = el.getBoundingClientRect();
    } catch (_) {}

    if (cs && rect && cs.display !== "none" && cs.visibility !== "hidden" && rect.width > 0 && rect.height > 0) {
      if (isConsentCandidate(el, cs)) {
        if (hideEl(el)) hidden += 1;
        return;
      }
      if (
        cs.position === "fixed" &&
        !isProtected(el) &&
        rect.width >= vw * 0.85 &&
        rect.height >= vh * 0.85 &&
        (el.textContent || "").trim().length === 0 &&
        BACKDROP_RE.test(getAttrText(el))
      ) {
        backdropCandidates.push(el);
      }
    }

    if (el.shadowRoot) {
      injectStyle(el.shadowRoot);
      const kids = el.shadowRoot.children;
      for (let i = 0; i < kids.length && visitedCount < MAX_NODES; i++) {
        walk(kids[i]);
      }
    }

    const kids = el.children;
    for (let i = 0; i < kids.length && visitedCount < MAX_NODES; i++) {
      walk(kids[i]);
    }
  };

  if (document.body) {
    const kids = document.body.children;
    for (let i = 0; i < kids.length && visitedCount < MAX_NODES; i++) {
      walk(kids[i]);
    }
  }

  if (hidden > 0) {
    for (let i = 0; i < backdropCandidates.length; i++) {
      hideEl(backdropCandidates[i]);
    }
    const roots = [document.documentElement, document.body];
    for (let i = 0; i < roots.length; i++) {
      const r = roots[i];
      if (!r) continue;
      try {
        const cs = getComputedStyle(r);
        if (
          cs.overflow === "hidden" ||
          cs.overflow === "clip" ||
          cs.overflowY === "hidden" ||
          cs.overflowY === "clip"
        ) {
          r.style.setProperty("overflow", "auto", "important");
          r.style.setProperty("overflow-y", "auto", "important");
        }
        if (r === document.body && cs.position === "fixed") {
          r.style.setProperty("position", "static", "important");
        }
      } catch (_) {}
    }
  }

  return { hidden };
})();
