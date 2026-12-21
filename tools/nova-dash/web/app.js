"use strict";

(function () {
  const LOG_TAGS = [
    "NovaBrain",
    "NovaTiming",
    "NovaMemory",
    "NovaChats",
    "NovaSkills",
    "AndroidRuntime",
  ];
  const MAX_CLIENT_LOGS = 2000;
  const MAX_CLIENT_STATS = 600;
  const LIVE_WINDOW_MS = 60_000;

  const state = {
    turns: new Map(), // key -> turn
    spans: new Map(), // key -> Map<seq, span>
    selectedKey: null,
    userPickedTurn: false,
    expandedSeqs: new Set(),
    paused: false,
    logsPaused: false,
    autoScrollLogs: true,
    enabledTags: new Set(LOG_TAGS),
    logs: [],
    stats: [],
    summary: null,
    conn: { device: null, model: null, pid: null, last_live_ms: null },
    sseBackoff: 1000,
    sseTimer: null,
  };

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function clearNode(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function fmtMs(ms) {
    if (ms === null || ms === undefined || Number.isNaN(ms)) return "—";
    if (ms >= 1000) return `${(ms / 1000).toFixed(2)}s`;
    return `${Math.round(ms)}ms`;
  }

  function fmtTime(tsMs) {
    const d = new Date(tsMs);
    const pad = (n) => String(n).padStart(2, "0");
    return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }

  function firstLine(text) {
    const s = String(text || "");
    const idx = s.indexOf("\n");
    return idx >= 0 ? s.slice(0, idx) : s;
  }

  // DOM refs
  const connPill = document.getElementById("conn-pill");
  const connText = document.getElementById("conn-text");
  const metricPss = document.getElementById("metric-pss");
  const metricTemp = document.getElementById("metric-temp");
  const metricThermal = document.getElementById("metric-thermal");
  const sparkPss = document.getElementById("spark-pss");
  const sparkTemp = document.getElementById("spark-temp");
  const importStatus = document.getElementById("import-status");
  const btnImport = document.getElementById("btn-import");
  const btnPause = document.getElementById("btn-pause");
  const filterQ = document.getElementById("filter-q");
  const filterSource = document.getElementById("filter-source");
  const filterStatus = document.getElementById("filter-status");
  const turnsList = document.getElementById("turns-list");
  const turnsCount = document.getElementById("turns-count");
  const detailEmpty = document.getElementById("detail-empty");
  const detailContent = document.getElementById("detail-content");
  const detailStatus = document.getElementById("detail-status");
  const detailSource = document.getElementById("detail-source");
  const detailTainted = document.getElementById("detail-tainted");
  const detailOrigin = document.getElementById("detail-origin");
  const detailModel = document.getElementById("detail-model");
  const detailDuration = document.getElementById("detail-duration");
  const detailTurnId = document.getElementById("detail-turn-id");
  const detailInput = document.getElementById("detail-input");
  const detailOutput = document.getElementById("detail-output");
  const detailErrorBlock = document.getElementById("detail-error-block");
  const detailError = document.getElementById("detail-error");
  const waterfall = document.getElementById("waterfall");
  const tabLog = document.getElementById("tab-log");
  const tabStats = document.getElementById("tab-stats");
  const paneLog = document.getElementById("pane-log");
  const paneStats = document.getElementById("pane-stats");
  const tagChips = document.getElementById("tag-chips");
  const logFilter = document.getElementById("log-filter");
  const btnLogPause = document.getElementById("btn-log-pause");
  const btnLogScroll = document.getElementById("btn-log-scroll");
  const logList = document.getElementById("log-list");
  const statsContent = document.getElementById("stats-content");

  function renderConn() {
    const c = state.conn;
    connPill.classList.remove("conn-green", "conn-amber", "conn-red");
    const liveRecent =
      c.last_live_ms && Date.now() - c.last_live_ms < LIVE_WINDOW_MS;
    if (!c.device) {
      connPill.classList.add("conn-red");
      connText.textContent = "No device";
    } else if (c.pid && liveRecent) {
      connPill.classList.add("conn-green");
      connText.textContent = `${c.model || c.device} · pid ${c.pid}`;
    } else {
      connPill.classList.add("conn-amber");
      const label = c.model || c.device;
      connText.textContent = c.pid ? `${label} · pid ${c.pid} (idle)` : `${label} (no app)`;
    }
  }

  function renderSpark(svg, values, color) {
    clearNode(svg);
    const nums = values.filter((v) => typeof v === "number" && !Number.isNaN(v));
    if (nums.length < 2) return;
    const min = Math.min(...nums);
    const max = Math.max(...nums);
    const span = max - min || 1;
    const w = 80;
    const h = 20;
    const pad = 2;
    const pts = nums
      .map((v, i) => {
        const x = (i / (nums.length - 1)) * w;
        const y = h - pad - ((v - min) / span) * (h - pad * 2);
        return `${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .join(" ");
    const poly = document.createElementNS("http://www.w3.org/2000/svg", "polyline");
    poly.setAttribute("fill", "none");
    poly.setAttribute("stroke", color);
    poly.setAttribute("stroke-width", "1.5");
    poly.setAttribute("points", pts);
    svg.appendChild(poly);
  }

  function renderStatsHeader() {
    const tail = state.stats.slice(-60);
    const latest = tail[tail.length - 1];
    if (latest) {
      metricPss.textContent =
        typeof latest.pss_mb === "number" ? `${latest.pss_mb.toFixed(0)} MB` : "—";
      metricTemp.textContent =
        typeof latest.temp_c === "number" ? `${latest.temp_c.toFixed(1)}°C` : "—";
      metricThermal.textContent = latest.thermal || "—";
    }
    renderSpark(
      sparkPss,
      tail.map((s) => s.pss_mb),
      "#4fa3ad"
    );
    renderSpark(
      sparkTemp,
      tail.map((s) => s.temp_c),
      "#e0a458"
    );
  }

  function filteredTurns() {
    const q = filterQ.value.trim().toLowerCase();
    const src = filterSource.value;
    const st = filterStatus.value;
    const list = Array.from(state.turns.values());
    list.sort((a, b) => {
      if (b.started_at_ms !== a.started_at_ms) return b.started_at_ms - a.started_at_ms;
      return b.turn_id - a.turn_id;
    });
    return list.filter((t) => {
      if (src && t.source !== src) return false;
      if (st && t.status !== st) return false;
      if (q) {
        const hay = `${t.input}\n${t.output}\n${t.model}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
  }

  function renderTurns() {
    const list = filteredTurns();
    turnsCount.textContent = String(list.length);
    clearNode(turnsList);
    for (const t of list) {
      const row = el("div", "turn-row");
      row.setAttribute("role", "listitem");
      if (t.key === state.selectedKey) row.classList.add("selected");

      const top = el("div", "turn-row-top");
      const dot = el("span", `status-dot status-${t.status}`);
      const inp = el("span", "turn-input", firstLine(t.input) || "(empty)");
      top.append(dot, inp);

      const bottom = el("div", "turn-row-bottom");
      const chip = el("span", "chip", t.source || "unknown");
      const model = el("span", "mono", t.model || "");
      const durMs =
        t.status === "running" && t.started_at_ms
          ? Math.max(0, Date.now() - t.started_at_ms)
          : t.duration_ms;
      const ms = el("span", "turn-ms", fmtMs(durMs));
      bottom.append(chip, model, ms);

      row.append(top, bottom);
      row.addEventListener("click", () => {
        state.userPickedTurn = true;
        selectTurn(t.key);
      });
      turnsList.appendChild(row);
    }
  }

  function selectTurn(key) {
    if (state.selectedKey !== key) {
      state.selectedKey = key;
      state.expandedSeqs.clear();
    }
    renderTurns();
    renderDetail();
    renderLogs();
    fetchTurnDetail(key);
  }

  function copyText(text, btn) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(() => {
        const old = btn.textContent;
        btn.textContent = "Copied";
        setTimeout(() => {
          btn.textContent = old;
        }, 900);
      });
    }
  }

  function makeSpanDetail(span) {
    const box = el("div", "span-detail");

    const inWrap = el("div");
    const inHead = el("div", "io-label", "Input");
    const inCopy = el("button", "btn btn-sm", "Copy");
    inCopy.type = "button";
    inCopy.addEventListener("click", (ev) => {
      ev.stopPropagation();
      copyText(span.input || "", inCopy);
    });
    inHead.appendChild(inCopy);
    const inPre = el("pre", "", span.input || "");
    inWrap.append(inHead, inPre);
    box.appendChild(inWrap);

    const isLlm = span.kind === "llm";
    const outText =
      isLlm && (span.running || (!span.output && span.tokens))
        ? span.tokens || ""
        : span.output || span.tokens || "";
    const outWrap = el("div");
    const outHead = el(
      "div",
      "io-label",
      isLlm && span.running ? "Tokens (streaming)" : "Output"
    );
    const outCopy = el("button", "btn btn-sm", "Copy");
    outCopy.type = "button";
    outCopy.addEventListener("click", (ev) => {
      ev.stopPropagation();
      copyText(outText, outCopy);
    });
    outHead.appendChild(outCopy);
    const outPre = el("pre", "", outText);
    outWrap.append(outHead, outPre);
    box.appendChild(outWrap);

    if (isLlm && !span.running && span.tokens && span.output && span.tokens !== span.output) {
      const tokWrap = el("div");
      tokWrap.append(el("div", "io-label", "Raw tokens"), el("pre", "", span.tokens));
      box.appendChild(tokWrap);
    }
    return box;
  }

  function renderDetail() {
    const turn = state.selectedKey ? state.turns.get(state.selectedKey) : null;
    if (!turn) {
      detailEmpty.classList.remove("hidden");
      detailContent.classList.add("hidden");
      return;
    }
    detailEmpty.classList.add("hidden");
    detailContent.classList.remove("hidden");

    detailStatus.className = `badge badge-${turn.status}`;
    detailStatus.textContent = turn.status;
    detailSource.textContent = turn.source || "";
    detailTainted.classList.toggle("hidden", !turn.tainted);
    detailOrigin.textContent = turn.origin || "";
    detailModel.textContent = turn.model || "";
    const totalMs =
      turn.status === "running" && turn.started_at_ms
        ? Math.max(0, Date.now() - turn.started_at_ms)
        : turn.duration_ms || 0;
    detailDuration.textContent = fmtMs(totalMs);
    detailTurnId.textContent = `turn=${turn.turn_id}`;
    detailInput.textContent = turn.input || "";
    detailOutput.textContent = turn.output || "";
    if (turn.error) {
      detailErrorBlock.classList.remove("hidden");
      detailError.textContent = turn.error;
    } else {
      detailErrorBlock.classList.add("hidden");
      detailError.textContent = "";
    }

    const spanMap = state.spans.get(turn.key);
    const spans = spanMap
      ? Array.from(spanMap.values()).sort((a, b) => a.seq - b.seq)
      : [];

    let maxEnd = Math.max(totalMs, 1);
    for (const s of spans) {
      const dur = s.running
        ? Math.max(0, totalMs - s.offset_ms)
        : s.duration_ms || 0;
      const end = (s.offset_ms || 0) + dur;
      if (end > maxEnd) maxEnd = end;
    }

    clearNode(waterfall);
    for (const s of spans) {
      const item = el("div", "span-item");
      const row = el("div", "span-row");

      const label = el("div", "span-label");
      label.appendChild(el("span", "span-name", s.name || s.kind));
      if (s.kind === "tool" && /(?:^|\n)ask=true(?:\n|$)/.test(s.input || "")) {
        label.appendChild(el("span", "badge-ask", "asked"));
      }
      if (s.is_error) {
        label.appendChild(el("span", "badge-err", "err"));
      }
      const dur = s.running
        ? Math.max(0, totalMs - (s.offset_ms || 0))
        : s.duration_ms || 0;
      label.appendChild(el("span", "span-ms", fmtMs(dur)));

      const track = el("div", "span-track");
      const bar = el("div", `span-bar bar-${s.kind || "note"}`);
      if (s.is_error) bar.classList.add("bar-error");
      if (s.running) bar.classList.add("bar-running");
      const leftPct = Math.max(0, Math.min(100, ((s.offset_ms || 0) / maxEnd) * 100));
      const widthPct =
        s.kind === "note"
          ? 0.4
          : Math.max(0.6, Math.min(100 - leftPct, (dur / maxEnd) * 100));
      bar.style.left = `${leftPct}%`;
      bar.style.width = `${widthPct}%`;
      track.appendChild(bar);

      row.append(label, track);
      row.addEventListener("click", () => {
        if (state.expandedSeqs.has(s.seq)) state.expandedSeqs.delete(s.seq);
        else state.expandedSeqs.add(s.seq);
        renderDetail();
      });
      item.appendChild(row);

      if (state.expandedSeqs.has(s.seq)) {
        item.appendChild(makeSpanDetail(s));
      }
      waterfall.appendChild(item);
    }
  }

  function renderTagChips() {
    clearNode(tagChips);
    for (const tag of LOG_TAGS) {
      const btn = el("button", "tag-chip", tag);
      btn.type = "button";
      if (state.enabledTags.has(tag)) btn.classList.add("active");
      btn.addEventListener("click", () => {
        if (state.enabledTags.has(tag)) state.enabledTags.delete(tag);
        else state.enabledTags.add(tag);
        btn.classList.toggle("active", state.enabledTags.has(tag));
        renderLogs();
      });
      tagChips.appendChild(btn);
    }
  }

  function renderLogs() {
    const q = logFilter.value.trim().toLowerCase();
    const selTurn = state.selectedKey ? state.turns.get(state.selectedKey) : null;
    const matchNeedle = selTurn ? `turn=${selTurn.turn_id}` : null;
    clearNode(logList);
    const frag = document.createDocumentFragment();
    for (const entry of state.logs) {
      if (LOG_TAGS.includes(entry.tag) && !state.enabledTags.has(entry.tag)) {
        continue;
      }
      if (q) {
        const hay = `${entry.tag} ${entry.msg}`.toLowerCase();
        if (!hay.includes(q)) continue;
      }
      const line = el("div", `log-line level-${entry.level}`);
      if (
        matchNeedle &&
        new RegExp(`\\bturn=${selTurn.turn_id}(?!\\d)`).test(entry.msg || "")
      ) {
        line.classList.add("highlight");
      }
      line.append(
        el("span", "log-ts", fmtTime(entry.ts)),
        el("span", "log-tag", `${entry.level}/${entry.tag}`),
        document.createTextNode(entry.msg || "")
      );
      frag.appendChild(line);
    }
    logList.appendChild(frag);
    if (state.autoScrollLogs) {
      logList.scrollTop = logList.scrollHeight;
    }
  }

  function makeStatCard(label, val) {
    const card = el("div", "stat-card");
    card.append(
      el("div", "stat-card-label", label),
      el("div", "stat-card-val", val)
    );
    return card;
  }

  function makeToolTable(title, rows) {
    const wrap = el("div");
    wrap.appendChild(el("div", "stat-section-title", title));
    if (!rows || rows.length === 0) {
      wrap.appendChild(el("div", "muted", "None in last 24h"));
      return wrap;
    }
    const table = el("table", "stat-table");
    const thead = el("thead");
    const hr = el("tr");
    for (const [label, cls] of [
      ["Tool", ""],
      ["Calls", "num"],
      ["Err", "num"],
      ["Median", "num"],
    ]) {
      const th = el("th", cls, label);
      hr.appendChild(th);
    }
    thead.appendChild(hr);
    const tbody = el("tbody");
    for (const r of rows) {
      const tr = el("tr");
      tr.append(
        el("td", "mono", r.name),
        el("td", "num", String(r.count)),
        el("td", "num", String(r.errors)),
        el("td", "num", fmtMs(r.median_ms))
      );
      tbody.appendChild(tr);
    }
    table.append(thead, tbody);
    wrap.appendChild(table);
    return wrap;
  }

  function renderSummary() {
    clearNode(statsContent);
    const s = state.summary;
    if (!s) {
      statsContent.appendChild(el("div", "muted", "Loading summary…"));
      return;
    }
    const grid = el("div", "stat-grid");
    grid.append(
      makeStatCard("Turns (24h)", String(s.turn_count)),
      makeStatCard("OK / Fail / Cancel", `${s.ok} / ${s.failed} / ${s.cancelled}`),
      makeStatCard("Median turn", fmtMs(s.median_turn_ms)),
      makeStatCard("p90 turn", fmtMs(s.p90_turn_ms)),
      makeStatCard("Median router", fmtMs(s.median_router_ms)),
      makeStatCard("Tool error rate", `${(s.tool_error_rate * 100).toFixed(1)}%`)
    );
    statsContent.appendChild(grid);
    statsContent.appendChild(makeToolTable("Slowest tools", (s.tools || []).slice(0, 10)));
    statsContent.appendChild(makeToolTable("Top failing tools", s.failing_tools || []));
  }

  function applyTraceEvent(ev) {
    const key = ev.key;
    if (!key) return;
    state.conn.last_live_ms = Date.now();
    renderConn();

    if (ev.type === "turn_start") {
      const turn = {
        key,
        turn_id: ev.turn_id,
        source: ev.source,
        model: ev.model,
        input: ev.input,
        output: "",
        status: "running",
        error: null,
        tainted: false,
        started_at_ms: ev.started_at_ms,
        duration_ms: 0,
        origin: "live",
      };
      state.turns.set(key, turn);
      if (!state.spans.has(key)) state.spans.set(key, new Map());
      if (!state.userPickedTurn || !state.selectedKey) {
        state.selectedKey = key;
        state.expandedSeqs.clear();
      }
      if (!state.paused) {
        renderTurns();
        if (state.selectedKey === key) renderDetail();
      }
      return;
    }

    if (!state.spans.has(key)) state.spans.set(key, new Map());
    const smap = state.spans.get(key);

    if (ev.type === "span_start") {
      smap.set(ev.seq, {
        key,
        seq: ev.seq,
        kind: ev.kind,
        name: ev.name,
        offset_ms: ev.t || 0,
        duration_ms: 0,
        input: ev.input || "",
        output: "",
        is_error: false,
        tokens: "",
        running: true,
      });
    } else if (ev.type === "tokens") {
      const existing = smap.get(ev.seq) || {
        key,
        seq: ev.seq,
        kind: "llm",
        name: "",
        offset_ms: ev.t || 0,
        duration_ms: 0,
        input: "",
        output: "",
        is_error: false,
        tokens: "",
        running: true,
      };
      existing.tokens = (existing.tokens || "") + (ev.text || "");
      smap.set(ev.seq, existing);
    } else if (ev.type === "span_end") {
      const prev = smap.get(ev.seq);
      smap.set(ev.seq, {
        key,
        seq: ev.seq,
        kind: ev.kind,
        name: ev.name,
        offset_ms: ev.offset_ms !== undefined ? ev.offset_ms : ev.t || 0,
        duration_ms: ev.duration_ms || 0,
        input: ev.input || "",
        output: ev.output || "",
        is_error: Boolean(ev.is_error),
        tokens: prev ? prev.tokens || "" : "",
        running: false,
      });
    } else if (ev.type === "reply") {
      const turn = state.turns.get(key);
      if (turn) turn.output = (turn.output || "") + (ev.text || "");
    } else if (ev.type === "turn_end") {
      const turn = state.turns.get(key) || {
        key,
        turn_id: 0,
        source: "",
        model: "",
        input: "",
        started_at_ms: 0,
        origin: "live",
      };
      turn.status = ev.status || "ok";
      turn.error = ev.error || null;
      turn.tainted = Boolean(ev.tainted);
      turn.output = ev.output || "";
      turn.duration_ms = ev.duration_ms !== undefined ? ev.duration_ms : ev.t || 0;
      state.turns.set(key, turn);
      if (!state.paused) {
        renderTurns();
        if (state.selectedKey === key) renderDetail();
      }
      return;
    }

    if (!state.paused && state.selectedKey === key) {
      renderDetail();
    }
  }

  async function fetchJson(url, opts) {
    const resp = await fetch(url, opts);
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    return resp.json();
  }

  async function fetchTurns() {
    try {
      const data = await fetchJson("/api/turns?limit=200");
      state.turns.clear();
      for (const t of data.turns || []) state.turns.set(t.key, t);
      if (!state.selectedKey && data.turns && data.turns.length > 0) {
        state.selectedKey = data.turns[0].key;
        fetchTurnDetail(state.selectedKey);
      }
      renderTurns();
      renderDetail();
    } catch (_) {}
  }

  async function fetchTurnDetail(key) {
    try {
      const data = await fetchJson(`/api/turn/${encodeURIComponent(key)}`);
      if (data.turn) state.turns.set(key, data.turn);
      const smap = new Map();
      for (const s of data.spans || []) {
        smap.set(s.seq, {
          ...s,
          running: data.turn && data.turn.status === "running" && s.duration_ms === 0 && s.kind !== "note",
        });
      }
      state.spans.set(key, smap);
      if (state.selectedKey === key) renderDetail();
    } catch (_) {}
  }

  async function fetchLogs() {
    try {
      const data = await fetchJson("/api/logs");
      state.logs = data.logs || [];
      renderLogs();
    } catch (_) {}
  }

  async function fetchStats() {
    try {
      const data = await fetchJson("/api/stats");
      state.stats = data.stats || [];
      renderStatsHeader();
    } catch (_) {}
  }

  async function fetchSummary() {
    try {
      state.summary = await fetchJson("/api/summary");
      renderSummary();
    } catch (_) {}
  }

  function connectSse() {
    if (state.sseTimer) {
      clearTimeout(state.sseTimer);
      state.sseTimer = null;
    }
    const es = new EventSource("/events");
    es.onopen = () => {
      state.sseBackoff = 1000;
    };
    es.onmessage = (msg) => {
      let data;
      try {
        data = JSON.parse(msg.data);
      } catch (_) {
        return;
      }
      if (data.ch === "conn") {
        state.conn = data.ev || state.conn;
        renderConn();
      } else if (data.ch === "trace") {
        applyTraceEvent(data.ev || {});
      } else if (data.ch === "log") {
        state.logs.push(data.ev);
        if (state.logs.length > MAX_CLIENT_LOGS) {
          state.logs.splice(0, state.logs.length - MAX_CLIENT_LOGS);
        }
        if (!state.logsPaused && !state.paused) renderLogs();
      } else if (data.ch === "stats") {
        state.stats.push(data.ev);
        if (state.stats.length > MAX_CLIENT_STATS) {
          state.stats.splice(0, state.stats.length - MAX_CLIENT_STATS);
        }
        renderStatsHeader();
      }
    };
    es.onerror = () => {
      es.close();
      const delay = state.sseBackoff;
      state.sseBackoff = Math.min(15000, state.sseBackoff * 2);
      state.sseTimer = setTimeout(connectSse, delay);
    };
  }

  // Wire controls
  btnImport.addEventListener("click", async () => {
    btnImport.disabled = true;
    importStatus.textContent = "Importing…";
    try {
      const res = await fetchJson("/api/import", { method: "POST" });
      importStatus.textContent = `Imported ${res.inserted} new (${res.imported} total)`;
      await fetchTurns();
      await fetchSummary();
    } catch (e) {
      importStatus.textContent = `Import failed: ${e.message}`;
    } finally {
      btnImport.disabled = false;
    }
  });

  btnPause.addEventListener("click", () => {
    state.paused = !state.paused;
    btnPause.setAttribute("aria-pressed", String(state.paused));
    btnPause.textContent = state.paused ? "Resume live" : "Pause live";
    if (!state.paused) {
      renderTurns();
      renderDetail();
      renderLogs();
    }
  });

  filterQ.addEventListener("input", renderTurns);
  filterSource.addEventListener("change", renderTurns);
  filterStatus.addEventListener("change", renderTurns);

  tabLog.addEventListener("click", () => {
    tabLog.classList.add("active");
    tabStats.classList.remove("active");
    tabLog.setAttribute("aria-selected", "true");
    tabStats.setAttribute("aria-selected", "false");
    paneLog.classList.remove("hidden");
    paneStats.classList.add("hidden");
  });

  tabStats.addEventListener("click", () => {
    tabStats.classList.add("active");
    tabLog.classList.remove("active");
    tabStats.setAttribute("aria-selected", "true");
    tabLog.setAttribute("aria-selected", "false");
    paneStats.classList.remove("hidden");
    paneLog.classList.add("hidden");
    fetchSummary();
  });

  logFilter.addEventListener("input", renderLogs);

  btnLogPause.addEventListener("click", () => {
    state.logsPaused = !state.logsPaused;
    btnLogPause.setAttribute("aria-pressed", String(state.logsPaused));
    btnLogPause.textContent = state.logsPaused ? "Resume" : "Pause";
    if (!state.logsPaused) renderLogs();
  });

  btnLogScroll.addEventListener("click", () => {
    state.autoScrollLogs = !state.autoScrollLogs;
    btnLogScroll.setAttribute("aria-pressed", String(state.autoScrollLogs));
    btnLogScroll.classList.toggle("active", state.autoScrollLogs);
  });

  // Live growth timer for running turns/spans + connection pill freshness
  setInterval(() => {
    renderConn();
    if (state.paused) return;
    const sel = state.selectedKey ? state.turns.get(state.selectedKey) : null;
    if (sel && sel.status === "running") {
      renderTurns();
      renderDetail();
    }
  }, 200);

  // Refresh summary every 10s
  setInterval(fetchSummary, 10_000);

  // Init
  renderTagChips();
  renderConn();
  Promise.all([fetchTurns(), fetchLogs(), fetchStats(), fetchSummary()]).then(
    connectSse
  );
})();
