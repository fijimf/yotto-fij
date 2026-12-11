/* Can You Beat Chalk? — the rule builder (/beat-chalk).
 *
 * The page state is one rule-set document in the exact shape the server stores
 * (docs/RULE_LANGUAGE_SPEC.md). Every edit re-posts it to /api/rules/backtest,
 * which validates it and replays it over every tournament on file; nothing is
 * evaluated in the browser, so what you see is what a pool would score.
 *
 * hx-boost re-executes this script on every navigation to the page, so all
 * window/document listeners go through one guarded dispatcher (bottom of file).
 */
(function () {
    "use strict";

    var root = document.getElementById("rule-builder");
    if (!root) return;

    var API = "/api/rules";
    var DRAFT_KEY = "rb.draft.v1";
    var HOW_KEY = "rb.how.hidden";
    var ROUNDS = [
        ["ROUND_OF_64", "Round of 64", "R64"], ["ROUND_OF_32", "Round of 32", "R32"],
        ["SWEET_16", "Sweet 16", "S16"], ["ELITE_8", "Elite 8", "E8"],
        ["FINAL_FOUR", "Final Four", "F4"], ["CHAMPIONSHIP", "Championship", "Final"]
    ];
    var ROLE_TEXT = {
        BETTER_SEED: "the better seed", WORSE_SEED: "the worse seed",
        FAVORITE: "the favorite", UNDERDOG: "the underdog",
        LEADER: "that team", TRAILER: "the other team", COIN_FLIP: "a coin flip"
    };
    var UNIT_TEXT = { STD_DEV: "std. dev.", PERCENT: "%" };
    var STEP_SHORT = { BETTER_SEED: "seed", WORSE_SEED: "worse seed", FAVORITE: "favorite", UNDERDOG: "underdog", COIN_FLIP: "coin flip" };

    var S = {
        boot: null,          // /bootstrap payload
        inputs: {},          // name -> summary row ({input, games, leaderWins, mean, stddev})
        doc: null,           // the rule-set document being edited
        name: "",
        savedId: null,
        res: null,           // last /backtest response
        seq: 0,              // request sequence; stale responses are dropped
        openGuards: {},      // rule id -> guard editor open
        tab: "seasons",
        metric: "games",
        gamesYear: null,
        gamesMode: "played",
        openGame: null,
        ex: null             // explorer state
    };

    // ── Tiny DOM helpers ──────────────────────────────────────────────────

    function el(tag, attrs, kids) {
        var n = document.createElement(tag);
        if (attrs) Object.keys(attrs).forEach(function (k) {
            var v = attrs[k];
            if (v === null || v === undefined || v === false) return;
            if (k === "class") n.className = v;
            else if (k === "text") n.textContent = v;
            else if (k.indexOf("on") === 0) n.addEventListener(k.slice(2), v);
            else if (v === true) n.setAttribute(k, "");
            else n.setAttribute(k, v);
        });
        (kids || []).forEach(function (c) {
            if (c === null || c === undefined || c === false) return;
            n.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
        });
        return n;
    }

    function select(options, value, onChange, attrs) {
        var s = el("select", Object.assign({ class: "rb-sel" }, attrs || {}));
        options.forEach(function (o) {
            var opt = el("option", { value: o[0], text: o[1] });
            if (String(o[0]) === String(value === null || value === undefined ? "" : value)) opt.selected = true;
            s.appendChild(opt);
        });
        s.addEventListener("change", function () { onChange(s.value); });
        return s;
    }

    function $(id) { return document.getElementById(id); }
    function clear(n) { while (n.firstChild) n.removeChild(n.firstChild); return n; }
    function pct(a, b) { return b ? Math.round(1000 * a / b) / 10 : 0; }
    function fmt(v, d) { return v === null || v === undefined ? "–" : Number(v).toFixed(d); }
    function trim(v, d) { return String(parseFloat(Number(v).toFixed(d === undefined ? 4 : d))); }
    function plural(n, w) { return n + " " + w + (n === 1 ? "" : "s"); }

    // ── Input metadata ────────────────────────────────────────────────────

    function input(name) { return S.inputs[name] ? S.inputs[name].input : null; }
    function defaultDir(inp) { return inp.higherIsBetter ? "HIGHER" : "LOWER"; }
    function absUnit(inp) { return inp.displayUnit || "raw"; }
    function unitLabel(inp, unit) { return unit === "ABSOLUTE" ? absUnit(inp) : UNIT_TEXT[unit]; }
    /** Stored threshold -> what the user reads, and back. Only ABSOLUTE is scaled. */
    function shown(inp, unit, by) { return unit === "ABSOLUTE" ? by * inp.displayScale : by; }
    function stored(inp, unit, v) { return unit === "ABSOLUTE" ? v / inp.displayScale : v; }
    function value(inp, v) {
        if (v === null || v === undefined) return "–";
        return fmt(v * inp.displayScale, inp.decimals) + (inp.displayScale === 100 ? "%" : "");
    }
    function sliderMax(inp, unit) {
        if (unit === "STD_DEV") return 3;
        if (unit === "PERCENT") return 50;
        if (inp.kind === "SEED") return 15;
        var sd = S.inputs[inp.name].stddev;
        var raw = (sd ? 3 * sd : 10) * inp.displayScale;
        var mag = Math.pow(10, Math.floor(Math.log10(raw)));
        return Math.ceil(raw / mag) * mag;
    }
    function sliderStep(inp, unit) {
        if (unit === "STD_DEV") return 0.05;
        if (unit === "PERCENT") return 1;
        if (inp.kind === "SEED") return 1;
        var max = sliderMax(inp, unit);
        return max >= 20 ? 0.5 : max >= 2 ? 0.1 : 0.01;
    }
    function thresholdHint(inp, c) {
        var sd = S.inputs[inp.name].stddev;
        if (!sd || inp.kind === "SEED") return c.unit === "ABSOLUTE" && inp.kind === "SEED"
            ? "A 4 seed is 4 lines better than an 8 seed." : "";
        if (c.unit === "STD_DEV") {
            return trim(c.by, 2) + " std. dev. ≈ " + trim(c.by * sd * inp.displayScale, inp.decimals + 1)
                + " " + absUnit(inp) + " (spread across all of Division I)";
        }
        if (c.unit === "ABSOLUTE") return "≈ " + trim(c.by / sd, 2) + " std. dev.";
        return "The larger value must exceed the smaller by more than " + trim(c.by, 2) + "%.";
    }

    // ── Document helpers ──────────────────────────────────────────────────

    function blankDoc() { return { schemaVersion: 1, rules: [], fallback: ["BETTER_SEED", "FAVORITE", "COIN_FLIP"] }; }

    function newId() {
        var id;
        do { id = "r" + Math.random().toString(36).slice(2, 6); }
        while (S.doc.rules.some(function (r) { return r.id === id; }));
        return id;
    }

    function ruleById(id) { return S.doc.rules.filter(function (r) { return r.id === id; })[0]; }

    /** The document as it goes over the wire: empty optionals pruned, defaults dropped. */
    function cleanDoc() {
        var out = { schemaVersion: 1, rules: [], fallback: S.doc.fallback.slice() };
        S.doc.rules.forEach(function (r) {
            var o = { id: r.id };
            if (r.label && r.label.trim()) o.label = r.label.trim().slice(0, 60);
            var g = r.guard || {}, og = {};
            if (g.seedMatchup && g.seedMatchup[0] && g.seedMatchup[1]) og.seedMatchup = g.seedMatchup.slice();
            if (g.seedGap && (g.seedGap.min != null || g.seedGap.max != null)) {
                og.seedGap = {};
                if (g.seedGap.min != null) og.seedGap.min = g.seedGap.min;
                if (g.seedGap.max != null) og.seedGap.max = g.seedGap.max;
            }
            if (g.rounds && g.rounds.length) og.rounds = g.rounds.slice();
            if (Object.keys(og).length) o.guard = og;
            if (r.compare) {
                var c = r.compare, inp = input(c.stat);
                o.compare = { stat: c.stat, by: c.by, unit: c.unit };
                if (c.prefer && inp && c.prefer !== defaultDir(inp)) o.compare.prefer = c.prefer;
                if (c.leaderMustBe) o.compare.leaderMustBe = c.leaderMustBe;
                if (r.pick && r.pick !== "LEADER") o.pick = r.pick;
            } else {
                o.pick = r.pick || "BETTER_SEED";
            }
            out.rules.push(o);
        });
        return out;
    }

    function adoptDoc(doc) {
        // Accepts a normalized server document; fills the UI-only defaults back in.
        var d = JSON.parse(JSON.stringify(doc));
        d.rules = (d.rules || []).filter(function (r) { return !r.compare || input(r.compare.stat); });
        d.rules.forEach(function (r) { if (r.compare && !r.pick) r.pick = "LEADER"; });
        if (!d.fallback || !d.fallback.length) d.fallback = ["COIN_FLIP"];
        d.schemaVersion = 1;
        S.doc = d;
        S.openGuards = {};
        S.openGame = null;
    }

    // ── Persistence: browser draft, share link, account saves ─────────────

    function b64(s) {
        return btoa(unescape(encodeURIComponent(s))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
    }
    function unb64(s) {
        s = s.replace(/-/g, "+").replace(/_/g, "/");
        while (s.length % 4) s += "=";
        return decodeURIComponent(escape(atob(s)));
    }

    function saveDraft() {
        try {
            localStorage.setItem(DRAFT_KEY, JSON.stringify({ name: S.name, doc: cleanDoc(), savedId: S.savedId }));
        } catch (e) { /* private mode: the draft just isn't remembered */ }
    }

    function loadInitial() {
        try {
            var m = /^#r=(.+)$/.exec(location.hash);
            if (m) {
                var shared = JSON.parse(unb64(m[1]));
                history.replaceState(null, "", location.pathname);
                return { name: shared.n || "", doc: shared.d, savedId: null };
            }
        } catch (e) { /* malformed link: fall through to the draft */ }
        try {
            var raw = localStorage.getItem(DRAFT_KEY);
            if (raw) return JSON.parse(raw);
        } catch (e) { /* ignore */ }
        return null;
    }

    function shareLink() {
        return location.origin + location.pathname + "#r=" + b64(JSON.stringify({ n: S.name, d: cleanDoc() }));
    }

    function csrf() {
        var t = $("rb-csrf");
        if (!t) return null;
        var h = { "Content-Type": "application/json", "Accept": "application/json" };
        h[t.getAttribute("data-header")] = t.value;
        return h;
    }

    function refreshSaved(selectId) {
        var sel = $("rb-saved");
        if (!sel) return;
        fetch("/account/rules", { headers: { "Accept": "application/json" } })
            .then(function (r) { return r.ok ? r.json() : []; })
            .then(function (list) {
                S.saved = list;
                clear(sel).appendChild(el("option", { value: "", text: "My rule sets…" }));
                list.forEach(function (s) { sel.appendChild(el("option", { value: s.id, text: s.name })); });
                sel.value = selectId || S.savedId || "";
                $("rb-delete").hidden = !S.savedId;
            })
            .catch(function () {});
    }

    // ── Leaderboard entry: one rule set per user per season, a copy taken when you enter ──

    function paintEntry() {
        var btn = $("rb-enter"), strip = $("rb-entry"), st = S.entryState;
        if (!btn || !st || !st.seasonYear) return;
        var entry = st.entry;
        btn.hidden = !st.open;
        btn.textContent = entry ? "Update my " + st.seasonYear + " entry" : "Enter the " + st.seasonYear + " leaderboard";
        clear(strip);
        strip.hidden = !entry && st.open;
        strip.classList.remove("rb-entry--stale");
        if (!entry) {
            if (!st.open) strip.appendChild(el("span", { text: "Entries for the " + st.seasonYear + " tournament are locked." }));
        } else {
            // Compared by the server's hash of the normalized document (jsonb does not keep key order)
            var same = !!(S.res && S.res.ok && S.res.hash === entry.hash);
            strip.appendChild(el("span", null, [
                el("strong", { text: "\u201C" + entry.name + "\u201D" }),
                " is your entry on the " + st.seasonYear + " leaderboard."]));
            if (st.open) {
                if (!same) {
                    strip.classList.add("rb-entry--stale");
                    strip.appendChild(el("span", { text: "The rules on screen are different from the ones you entered." }));
                    strip.appendChild(el("button", { type: "button", class: "rb-link", text: "load my entry",
                        onclick: function () {
                            adoptDoc(JSON.parse(entry.definition));
                            S.name = entry.name; $("rb-name").value = entry.name;
                            renderLadder(); changed(true);
                        } }));
                }
                strip.appendChild(el("button", { type: "button", class: "rb-link", text: "withdraw",
                    onclick: function () {
                        if (!confirm("Withdraw your entry from the " + st.seasonYear + " leaderboard?")) return;
                        fetch("/account/rules/entry", { method: "DELETE", headers: csrf() })
                            .then(function (r) { return r.json(); })
                            .then(function (b) { if (b.message) alert(b.message); else { S.entryState = b; paintEntry(); } });
                    } }));
                strip.appendChild(el("span", { class: "rb-note", text: st.lockText
                    ? "You can change it until " + st.lockText + "."
                    : "You can change it until the tournament tips off. Rules stay hidden until then." }));
            } else {
                strip.appendChild(el("span", { text: "Entries are locked, so it can no longer change." }));
            }
        }
        strip.appendChild(el("a", { href: "/beat-chalk/leaderboard", text: "Leaderboard" }));
    }

    function refreshEntry() {
        if (!$("rb-enter")) return;
        fetch("/account/rules/entry", { headers: { "Accept": "application/json" } })
            .then(function (r) { return r.ok ? r.json() : null; })
            .then(function (b) { S.entryState = b; paintEntry(); })
            .catch(function () {});
    }

    function flash(btn, text) {
        var old = btn.textContent;
        btn.textContent = text;
        setTimeout(function () { btn.textContent = old; }, 1600);
    }

    // ── Backtest round-trip ───────────────────────────────────────────────

    var timer = null;
    function changed(immediate) {
        saveDraft();
        clearTimeout(timer);
        timer = setTimeout(runBacktest, immediate ? 0 : 140);
    }

    function runBacktest() {
        var seq = ++S.seq;
        root.classList.add("rb-grid--busy");
        fetch(API + "/backtest", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(cleanDoc())
        })
            .then(function (r) { return r.json(); })
            .then(function (body) {
                if (seq !== S.seq) return;
                S.res = body;
                root.classList.remove("rb-grid--busy");
                paintResults();
            })
            .catch(function () {
                if (seq !== S.seq) return;
                root.classList.remove("rb-grid--busy");
                clear($("rb-issues")).appendChild(el("p", { class: "rb-issue rb-issue--error",
                    text: "Could not reach the server to test these rules. Your draft is safe; try again in a moment." }));
            });
    }

    // ── Ladder: rule cards ────────────────────────────────────────────────

    function renderLadder() {
        var host = clear($("rb-rules"));
        S.doc.rules.forEach(function (r, i) { host.appendChild(ruleCard(r, i)); });
        renderFallback();
        var n = S.doc.rules.length, max = S.boot.maxRules;
        $("rb-add-compare").disabled = $("rb-add-always").disabled = n >= max;
        $("rb-count").textContent = n >= max ? "That's the limit of " + max + " rules." : "";
    }

    function ruleCard(r, i) {
        var card = el("article", { class: "card rb-rule", "data-rule": r.id });

        var head = el("header", { class: "rb-rule__head" }, [
            el("span", { class: "rb-rule__grip", title: "Drag to reorder", "aria-hidden": "true", text: "⠇",
                onmousedown: function () { card.draggable = true; },
                onmouseup: function () { card.draggable = false; } }),
            el("span", { class: "rb-rule__num", text: String(i + 1) }),
            el("input", { class: "rb-rule__label", type: "text", maxlength: "60", value: r.label || "",
                placeholder: "Add a note (optional)", "aria-label": "Note for rule " + (i + 1),
                oninput: function (e) { r.label = e.target.value; saveDraft(); } }),
            iconBtn("↑", "Move rule up", i === 0, function () { move(i, i - 1); }),
            iconBtn("↓", "Move rule down", i === S.doc.rules.length - 1, function () { move(i, i + 1); }),
            iconBtn("⧉", "Duplicate rule", S.doc.rules.length >= S.boot.maxRules, function () {
                var copy = JSON.parse(JSON.stringify(r));
                copy.id = newId();
                S.doc.rules.splice(i + 1, 0, copy);
                renderLadder(); changed(true);
            }),
            iconBtn("✕", "Delete rule", false, function () {
                S.doc.rules.splice(i, 1);
                renderLadder(); changed(true);
            })
        ]);
        card.appendChild(head);
        card.appendChild(guardLine(r));
        if (S.openGuards[r.id]) card.appendChild(guardEditor(r));
        card.appendChild(r.compare ? compareSentence(r) : alwaysSentence(r));
        if (r.compare) card.appendChild(thresholdRow(r));
        card.appendChild(el("div", { class: "rb-rule__stat", "data-stat-for": r.id }));
        card.appendChild(el("div", { class: "rb-rule__issues", "data-issues-for": r.id }));

        card.addEventListener("dragstart", function (e) {
            e.dataTransfer.effectAllowed = "move";
            e.dataTransfer.setData("text/plain", r.id);
            card.classList.add("rb-rule--dragging");
        });
        card.addEventListener("dragend", function () {
            card.draggable = false;
            card.classList.remove("rb-rule--dragging");
        });
        card.addEventListener("dragover", function (e) { e.preventDefault(); card.classList.add("rb-rule--over"); });
        card.addEventListener("dragleave", function () { card.classList.remove("rb-rule--over"); });
        card.addEventListener("drop", function (e) {
            e.preventDefault();
            card.classList.remove("rb-rule--over");
            var from = S.doc.rules.findIndex(function (x) { return x.id === e.dataTransfer.getData("text/plain"); });
            if (from >= 0 && from !== i) move(from, i);
        });
        return card;
    }

    function iconBtn(glyph, label, disabled, fn) {
        return el("button", { type: "button", class: "rb-icon", title: label, "aria-label": label,
            disabled: disabled, text: glyph, onclick: fn });
    }

    function move(from, to) {
        var r = S.doc.rules.splice(from, 1)[0];
        S.doc.rules.splice(to, 0, r);
        renderLadder(); changed(true);
    }

    // "If [either team] has the [higher] [Win %] by more than [10] [%] -> pick [that team]"
    function compareSentence(r) {
        var c = r.compare, inp = input(c.stat);
        var who = select([["", "either team"], ["BETTER_SEED", "the better seed"], ["WORSE_SEED", "the worse seed"],
            ["FAVORITE", "the favorite"], ["UNDERDOG", "the underdog"]], c.leaderMustBe || "",
            function (v) { c.leaderMustBe = v || undefined; changed(true); },
            { "aria-label": "Which team must lead" });
        var dir = select([["HIGHER", "higher"], ["LOWER", "lower"]], c.prefer || defaultDir(inp),
            function (v) { c.prefer = v; changed(true); }, { "aria-label": "Direction" });
        var stat = el("button", { type: "button", class: "rb-statbtn", title: "Choose a statistic and see how well it predicts",
            onclick: function () { openExplorer(c.stat, r.id); } },
            [el("span", { text: inp.shortTitle }), el("span", { class: "rb-statbtn__caret", text: "▾" })]);
        var num = el("input", { class: "rb-num", type: "number", min: "0", step: String(sliderStep(inp, c.unit)),
            value: trim(shown(inp, c.unit, c.by)), "aria-label": "Threshold",
            oninput: function (e) {
                var v = parseFloat(e.target.value);
                if (!(v >= 0)) return;
                c.by = stored(inp, c.unit, v);
                syncThreshold(r, "num");
                changed();
            } });
        var unit = select(inp.units.map(function (u) { return [u, unitLabel(inp, u)]; }), c.unit, function (v) {
            // Keep the threshold roughly equivalent when switching between SD and absolute
            var sd = S.inputs[inp.name].stddev;
            if (sd && c.unit === "STD_DEV" && v === "ABSOLUTE") c.by = +(c.by * sd).toPrecision(3);
            else if (sd && c.unit === "ABSOLUTE" && v === "STD_DEV") c.by = Math.round(100 * c.by / sd) / 100;
            else c.by = v === "PERCENT" ? 10 : v === "STD_DEV" ? 0.5 : stored(inp, v, inp.kind === "SEED" ? 2 : 1);
            c.unit = v;
            renderLadder(); changed(true);
        }, { "aria-label": "Unit" });
        var pick = select([["LEADER", "that team"], ["TRAILER", "the other team"], ["BETTER_SEED", "the better seed"],
            ["WORSE_SEED", "the worse seed"], ["FAVORITE", "the favorite"], ["UNDERDOG", "the underdog"]],
            r.pick || "LEADER", function (v) { r.pick = v; changed(true); }, { "aria-label": "Team to pick" });

        // Each phrase wraps as a unit so a line never breaks between a number and its unit
        function phrase(kids) { return el("span", { class: "rb-phrase" }, kids); }
        return el("p", { class: "rb-sentence" }, [
            phrase([el("span", { class: "rb-kw", text: "If" }), who]),
            phrase(["has the", dir, stat]),
            phrase(["by more than", num, unit]),
            phrase([el("span", { class: "rb-arrow", "aria-hidden": "true", text: "\u2192" }),
                el("span", { class: "rb-kw", text: "pick" }), pick])
        ]);
    }

    function alwaysSentence(r) {
        var pick = select([["BETTER_SEED", "the better seed"], ["WORSE_SEED", "the worse seed"],
            ["FAVORITE", "the favorite"], ["UNDERDOG", "the underdog"]], r.pick || "BETTER_SEED",
            function (v) { r.pick = v; changed(true); }, { "aria-label": "Team to pick" });
        return el("p", { class: "rb-sentence" }, [
            el("span", { class: "rb-kw", text: "In those games, always pick" }), pick,
            el("button", { type: "button", class: "rb-link", text: "compare a statistic instead",
                onclick: function () { openExplorer(null, r.id); } })
        ]);
    }

    function thresholdRow(r) {
        var c = r.compare, inp = input(c.stat);
        var max = sliderMax(inp, c.unit), step = sliderStep(inp, c.unit);
        var range = el("input", { class: "rb-range", type: "range", min: "0", max: String(max), step: String(step),
            value: String(Math.min(max, shown(inp, c.unit, c.by))), "aria-label": "Threshold slider",
            oninput: function (e) {
                c.by = stored(inp, c.unit, parseFloat(e.target.value));
                syncThreshold(r, "range");
                changed();
            } });
        return el("div", { class: "rb-threshold" }, [
            el("span", { class: "rb-threshold__end", text: "any lead" }), range,
            el("span", { class: "rb-threshold__end", text: "only blowouts" }),
            el("span", { class: "rb-threshold__hint", "data-hint-for": r.id, text: thresholdHint(inp, c) })
        ]);
    }

    /** Keeps the number box, slider and hint in step without re-rendering the card (focus survives). */
    function syncThreshold(r, source) {
        var card = root.querySelector('[data-rule="' + r.id + '"]');
        if (!card) return;
        var c = r.compare, inp = input(c.stat), v = shown(inp, c.unit, c.by);
        if (source !== "num") card.querySelector(".rb-num").value = trim(v);
        if (source !== "range") card.querySelector(".rb-range").value = String(v);
        card.querySelector("[data-hint-for]").textContent = thresholdHint(inp, c);
    }

    // ── Guards ────────────────────────────────────────────────────────────

    function guardSummary(g) {
        var parts = [];
        if (g && g.seedMatchup && g.seedMatchup[0] && g.seedMatchup[1]) {
            parts.push(g.seedMatchup[0] + " seed vs " + g.seedMatchup[1] + " seed");
        }
        if (g && g.seedGap && (g.seedGap.min != null || g.seedGap.max != null)) {
            var a = g.seedGap.min, b = g.seedGap.max;
            parts.push(a != null && b != null ? (a === b ? "seeds exactly " + a + " apart" : "seeds " + a + "–" + b + " apart")
                : a != null ? "seeds at least " + a + " apart" : "seeds at most " + b + " apart");
        }
        if (g && g.rounds && g.rounds.length) {
            parts.push(ROUNDS.filter(function (x) { return g.rounds.indexOf(x[0]) >= 0; })
                .map(function (x) { return x[1]; }).join(", "));
        }
        return parts;
    }

    function guardLine(r) {
        var parts = guardSummary(r.guard), open = !!S.openGuards[r.id];
        return el("div", { class: "rb-guard" }, [
            el("span", { class: "rb-guard__lead", text: "Applies to" }),
            parts.length
                ? el("span", { class: "rb-guard__chips" }, parts.map(function (p) { return el("span", { class: "rb-chip", text: p }); }))
                : el("span", { class: "rb-guard__all", text: "every game" }),
            el("button", { type: "button", class: "rb-link", "aria-expanded": String(open),
                text: open ? "done" : (parts.length ? "change" : "limit to certain games"),
                onclick: function () { S.openGuards[r.id] = !open; renderLadder(); } })
        ]);
    }

    function guardEditor(r) {
        var g = r.guard = r.guard || {};
        var seeds = [["", "any"]].concat(d3.range(1, 17).map(function (n) { return [n, String(n)]; }));
        var gaps = [["", "—"]].concat(d3.range(0, 16).map(function (n) { return [n, String(n)]; }));
        function commit() { renderLadder(); changed(true); }
        function setSeed(idx, v) {
            g.seedMatchup = g.seedMatchup || [null, null];
            g.seedMatchup[idx] = v ? parseInt(v, 10) : null;
            if (!g.seedMatchup[0] && !g.seedMatchup[1]) delete g.seedMatchup;
            commit();
        }
        function setGap(key, v) {
            g.seedGap = g.seedGap || {};
            if (v === "") delete g.seedGap[key]; else g.seedGap[key] = parseInt(v, 10);
            commit();
        }
        var sm = g.seedMatchup || [null, null], gap = g.seedGap || {};
        return el("div", { class: "rb-guard-edit" }, [
            el("div", { class: "rb-guard-edit__row" }, [
                el("span", { class: "rb-guard-edit__name", text: "Seed matchup" }),
                select(seeds, sm[0], function (v) { setSeed(0, v); }, { "aria-label": "First seed" }),
                "vs",
                select(seeds, sm[1], function (v) { setSeed(1, v); }, { "aria-label": "Second seed" }),
                el("span", { class: "rb-guard-edit__note", text: "e.g. 5 vs 12" })
            ]),
            el("div", { class: "rb-guard-edit__row" }, [
                el("span", { class: "rb-guard-edit__name", text: "Seed gap" }),
                "at least", select(gaps, gap.min, function (v) { setGap("min", v); }, { "aria-label": "Minimum seed gap" }),
                "at most", select(gaps, gap.max, function (v) { setGap("max", v); }, { "aria-label": "Maximum seed gap" }),
                el("span", { class: "rb-guard-edit__note", text: "seed lines apart" })
            ]),
            el("div", { class: "rb-guard-edit__row" }, [
                el("span", { class: "rb-guard-edit__name", text: "Rounds" }),
                el("span", { class: "rb-rounds" }, ROUNDS.map(function (rd) {
                    var on = !!(g.rounds && g.rounds.indexOf(rd[0]) >= 0);
                    return el("button", { type: "button", class: "rb-round" + (on ? " rb-round--on" : ""),
                        "aria-pressed": String(on), title: rd[1], text: rd[2],
                        onclick: function () {
                            g.rounds = g.rounds || [];
                            if (on) g.rounds = g.rounds.filter(function (x) { return x !== rd[0]; });
                            else g.rounds.push(rd[0]);
                            if (!g.rounds.length) delete g.rounds;
                            commit();
                        } });
                })),
                el("span", { class: "rb-guard-edit__note", text: "none selected = all rounds" })
            ])
        ]);
    }

    // ── Fallback ──────────────────────────────────────────────────────────

    function renderFallback() {
        var host = clear($("rb-fallback"));
        var steps = S.doc.fallback.filter(function (s) { return s !== "COIN_FLIP"; });
        var roles = ["BETTER_SEED", "WORSE_SEED", "FAVORITE", "UNDERDOG"];
        var kids = [el("span", { class: "rb-kw", text: "If no rule fires, pick" })];
        for (var i = 0; i <= Math.min(steps.length, 2); i++) {
            (function (idx) {
                var opts = [["", idx === 0 ? "(skip straight to the coin)" : "(nothing more)"]].concat(roles
                    .filter(function (x) { return x === steps[idx] || steps.indexOf(x) < 0; })
                    .map(function (x) { return [x, ROLE_TEXT[x]]; }));
                if (idx > 0) kids.push("then");
                kids.push(select(opts, steps[idx] || "", function (v) {
                    if (v) steps[idx] = v; else steps.length = idx;
                    S.doc.fallback = steps.concat(["COIN_FLIP"]);
                    renderFallback(); changed(true);
                }, { "aria-label": "Fallback step " + (idx + 1) }));
            })(i);
        }
        kids.push("and if that still can't decide,");
        kids.push(el("span", { class: "rb-chip rb-chip--fixed", title: "The same two teams always flip the same way, so results never change on a re-run",
            text: "flip a coin" }));
        host.appendChild(el("article", { class: "card rb-rule rb-rule--fallback" }, [
            el("header", { class: "rb-rule__head" }, [
                el("span", { class: "rb-rule__num rb-rule__num--fallback", text: "…" }),
                el("span", { class: "rb-rule__title", text: "Fallback" }),
                el("span", { class: "rb-rule__sub", text: "Decides every game your rules leave open" })
            ]),
            el("p", { class: "rb-sentence" }, kids),
            el("div", { class: "rb-rule__stat", id: "rb-fallback-stat" })
        ]));
    }

    // ── Painting results onto the ladder ──────────────────────────────────

    function bar(parts, total, cls) {
        // parts: [[count, modifier, title]]; widths are shares of `total`
        var b = el("div", { class: "rb-bar" + (cls ? " " + cls : "") });
        parts.forEach(function (p) {
            if (!p[0]) return;
            b.appendChild(el("span", { class: "rb-bar__seg rb-bar__seg--" + p[1], title: p[2],
                style: "width:" + (100 * p[0] / total) + "%" }));
        });
        return b;
    }

    function paintResults() {
        var body = S.res, issuesHost = clear($("rb-issues"));
        root.querySelectorAll("[data-issues-for]").forEach(clear);

        function place(issue, kind) {
            var m = /^\$\.rules\[(\d+)\]/.exec(issue.path || "");
            var r = m ? S.doc.rules[parseInt(m[1], 10)] : null;
            var host = r ? root.querySelector('[data-issues-for="' + r.id + '"]') : null;
            (host || issuesHost).appendChild(el("p", { class: "rb-issue rb-issue--" + kind, text: issue.message }));
        }
        (body.errors || []).forEach(function (e) { place(e, "error"); });
        (body.warnings || []).forEach(function (w) { place(w, "warn"); });

        if (!body.ok) {
            root.querySelectorAll("[data-stat-for]").forEach(clear);
            clear($("rb-fallback-stat"));
            clear($("rb-score")).appendChild(el("div", { class: "card rb-score__card" }, [
                el("p", { class: "text-muted", text: "Finish the highlighted rule to see how this rule set performs." })]));
            $("rb-dock").hidden = true;
            return;
        }

        var res = body.result, G = res.totals.games;
        var years = S.boot.seasons;
        clear($("rb-start")).appendChild(el("span", {
            text: G + " tournament games · " + years[0] + "–" + years[years.length - 1]
                + " · Round of 64 through the title game" }));

        res.rules.forEach(function (st, i) {
            var host = root.querySelector('[data-stat-for="' + st.id + '"]');
            if (!host) return;
            clear(host);
            var passed = st.reached - st.fired;
            var text;
            if (!st.reached) text = "No games reach this rule — the rules above decide them all.";
            else if (!st.fired) text = "Saw " + plural(st.reached, "game") + " and never fired.";
            else text = "Saw " + plural(st.reached, "game") + " · decided " + st.fired + " · "
                    + st.correct + " right (" + pct(st.correct, st.fired) + "%)";
            host.appendChild(bar([
                [st.correct, "win", st.correct + " picked right"],
                [st.fired - st.correct, "loss", (st.fired - st.correct) + " picked wrong"],
                [passed, "pass", passed + " passed down"]
            ], G));
            var notes = [];
            if (st.guardSkipped) notes.push(st.guardSkipped + " outside its games");
            if (st.missing) notes.push(st.missing + " missing data");
            if (st.unbound) notes.push(st.unbound + " had no such team");
            host.appendChild(el("p", { class: "rb-rule__statline" }, [
                el("span", { text: text }),
                notes.length ? el("span", { class: "rb-rule__statnote", text: " (" + notes.join(", ") + ")" }) : null,
                el("span", { class: "rb-rule__flow", text: passed ? passed + " still undecided ↓" : "" })
            ]));
        });

        var fb = clear($("rb-fallback-stat"));
        var fbTotal = res.fallback.reduce(function (a, s) { return a + s.decided; }, 0);
        var fbRight = res.fallback.reduce(function (a, s) { return a + s.correct; }, 0);
        fb.appendChild(bar([[fbRight, "win", fbRight + " picked right"],
            [fbTotal - fbRight, "loss", (fbTotal - fbRight) + " picked wrong"]], G));
        fb.appendChild(el("p", { class: "rb-rule__statline" }, [el("span", {
            text: fbTotal ? res.fallback.filter(function (s) { return s.decided; }).map(function (s) {
                return ROLE_TEXT[s.step].replace(/^the |^a /, "") + ": " + s.decided + " decided, " + s.correct + " right";
            }).join(" · ") : "Your rules decided every game — the fallback was never needed." })]));
        if (res.totals.decidedByCoin > G * 0.1) {
            fb.appendChild(el("p", { class: "rb-issue rb-issue--warn",
                text: pct(res.totals.decidedByCoin, G) + "% of games came down to a coin flip. That measures luck more than your rules." }));
        }

        renderScore();
        paintEntry();
    }

    // ── Scoreboard ────────────────────────────────────────────────────────

    function team(season, id) { return season.teams[id] || { name: "?", abbr: "?", seed: 0 }; }

    function teamTag(season, id, opts) {
        var t = team(season, id);
        return el("span", { class: "rb-team" + (opts && opts.strong ? " rb-team--strong" : "") }, [
            opts && opts.logo && t.logoUrl ? el("img", { class: "rb-team__logo", src: t.logoUrl, alt: "", loading: "lazy" }) : null,
            el("span", { class: "rb-team__seed", text: t.seed ? String(t.seed) : "" }),
            el("span", { text: opts && opts.short ? t.abbr : t.name })
        ]);
    }

    function mark(ok) {
        return el("span", { class: "rb-mark rb-mark--" + (ok ? "ok" : "no"), title: ok ? "Correct" : "Wrong",
            text: ok ? "✓" : "✗" });
    }

    function seg(options, value, onPick, label) {
        return el("div", { class: "rb-seg", role: "group", "aria-label": label }, options.map(function (o) {
            return el("button", { type: "button", class: "rb-seg__btn", "aria-pressed": String(o[0] === value), text: o[1],
                onclick: function () { onPick(o[0]); } });
        }));
    }

    function renderScore() {
        var res = S.res.result, t = res.totals, host = clear($("rb-score"));
        var chalk = res.benchmarks.filter(function (b) { return b.key === "chalk"; })[0];
        var acc = pct(t.correct, t.games), chalkAcc = pct(chalk.correct, chalk.games);
        var avgPts = t.bracketPoints / t.seasons, chalkPts = chalk.bracketPoints / t.seasons;

        function delta(mine, theirs, unit) {
            var d = Math.round(10 * (mine - theirs)) / 10;
            if (d === 0) return el("span", { class: "rb-tile__delta", text: "level with chalk" });
            return el("span", { class: "rb-tile__delta " + (d > 0 ? "delta--good" : "delta--bad"),
                text: (d > 0 ? "▲ " : "▼ ") + Math.abs(d) + unit + (d > 0 ? " ahead of chalk" : " behind chalk") });
        }

        var card = el("div", { class: "card rb-score__card" });
        var gap = Math.round(10 * (acc - chalkAcc)) / 10, lead = t.correct - chalk.correct;
        card.appendChild(el("div", { class: "rb-verdict" + (lead > 0 ? " rb-verdict--win" : "") }, [
            el("span", { class: "rb-verdict__head", text: lead > 0 ? "You beat chalk." : lead === 0 ? "Dead level with chalk." : "Chalk wins." }),
            el("span", { class: "rb-verdict__sub", text: lead === 0
                ? "Both got " + t.correct + " of " + t.games + " games right."
                : "Your rules got " + t.correct + " of " + t.games + " games right, chalk got " + chalk.correct
                    + " (" + Math.abs(gap) + " points " + (lead > 0 ? "better" : "short") + ")." })
        ]));
        card.appendChild(el("h2", { class: "rb-score__title", text: "How these rules would have done" }));
        card.appendChild(el("div", { class: "rb-tiles" }, [
            el("div", { class: "rb-tile" }, [
                el("span", { class: "rb-tile__label", text: "Games picked right" }),
                el("span", { class: "rb-tile__value", text: acc + "%" }),
                el("span", { class: "rb-tile__sub", text: t.correct + " of " + t.games }),
                delta(acc, chalkAcc, " pts")
            ]),
            el("div", { class: "rb-tile" }, [
                el("span", { class: "rb-tile__label", text: "Bracket points" }),
                el("span", { class: "rb-tile__value", text: fmt(avgPts, 1) }),
                el("span", { class: "rb-tile__sub", text: "per tournament, of 192" }),
                delta(avgPts, chalkPts, "")
            ]),
            el("div", { class: "rb-tile" }, [
                el("span", { class: "rb-tile__label", text: "Champions called" }),
                el("span", { class: "rb-tile__value", text: t.championsCorrect + " of " + t.seasons }),
                el("span", { class: "rb-tile__sub", text: "your bracket's title pick" })
            ])
        ]));

        // Versus the benchmarks
        var games = S.metric === "games";
        var rows = [{ label: "Your rules", v: games ? acc : avgPts, me: true }].concat(res.benchmarks.map(function (b) {
            return { label: b.label, v: games ? pct(b.correct, b.games) : b.bracketPoints / t.seasons };
        }));
        var scaleMax = games ? 100 : 192;
        card.appendChild(el("div", { class: "rb-block" }, [
            el("div", { class: "rb-block__head" }, [
                el("h3", { class: "rb-block__title", text: "Against the obvious strategies" }),
                seg([["games", "Games right"], ["bracket", "Bracket points"]], S.metric,
                    function (m) { S.metric = m; renderScore(); }, "Scoring method")
            ]),
            el("div", { class: "rb-versus" }, rows.map(function (r) {
                return el("div", { class: "rb-versus__row" + (r.me ? " rb-versus__row--me" : "") }, [
                    el("span", { class: "rb-versus__label", text: r.label }),
                    el("span", { class: "rb-versus__track" }, [
                        el("span", { class: "rb-versus__fill", style: "width:" + (100 * r.v / scaleMax) + "%" })]),
                    el("span", { class: "rb-versus__val", text: games ? fmt(r.v, 1) + "%" : fmt(r.v, 1) })
                ]);
            })),
            el("p", { class: "rb-note", text: games
                ? "Chalk always takes the better seed. Massey favorite always takes the team the site's Massey rating prefers."
                : "A bracket filled out by the rules, scored 1-2-4-8-16-32 by round. A wrong early pick costs every later round too." })
        ]));

        // Where the picks came from
        var flow = [];
        res.rules.forEach(function (st, i) {
            if (st.fired) flow.push({ label: String(i + 1), name: "Rule " + (i + 1), n: st.fired, ok: st.correct });
        });
        res.fallback.forEach(function (s) {
            if (s.decided) flow.push({ label: STEP_SHORT[s.step],
                name: "Fallback: " + ROLE_TEXT[s.step], n: s.decided, ok: s.correct });
        });
        card.appendChild(el("div", { class: "rb-block" }, [
            el("h3", { class: "rb-block__title", text: "Which rule made each pick" }),
            el("div", { class: "rb-flow" }, flow.map(function (f) {
                var tip = f.name + ": " + f.n + " games, " + f.ok + " right (" + pct(f.ok, f.n) + "%)";
                return el("div", { class: "rb-flow__col", style: "flex-grow:" + f.n, title: tip }, [
                    el("span", { class: "rb-flow__label", text: f.label }),
                    bar([[f.ok, "win", tip], [f.n - f.ok, "loss", tip]], f.n, "rb-bar--tall"),
                    el("span", { class: "rb-flow__n", text: String(f.n) })
                ]);
            })),
            el("p", { class: "rb-legend" }, [
                el("span", { class: "rb-legend__key rb-legend__key--win" }), "picked right",
                el("span", { class: "rb-legend__key rb-legend__key--loss" }), "picked wrong",
                el("span", { class: "rb-legend__text", text: "Column width = games decided" })
            ])
        ]));

        // Detail tabs
        var tabs = [["seasons", "By season"], ["rounds", "By round"], ["games", "Game by game"], ["text", "As text"]];
        card.appendChild(el("div", { class: "tab-strip rb-tabs", role: "tablist" }, tabs.map(function (tb) {
            return el("button", { type: "button", role: "tab", "aria-selected": String(S.tab === tb[0]),
                class: "tab-strip__tab rb-tab" + (S.tab === tb[0] ? " tab-strip__tab--active" : ""), text: tb[1],
                onclick: function () { S.tab = tb[0]; renderScore(); } });
        })));
        var pane = el("div", { class: "rb-pane" });
        ({ seasons: paneSeasons, rounds: paneRounds, games: paneGames, text: paneText })[S.tab](pane, res, chalk);
        card.appendChild(pane);
        card.appendChild(el("p", { class: "rb-note rb-note--caveat",
            text: plural(t.seasons, "tournament") + " is a small sample. Rules tuned until they fit these years perfectly "
                + "are usually memorizing them, and the next bracket has not read your rules." }));
        host.appendChild(card);

        var dock = $("rb-dock");
        dock.hidden = false;
        dock.textContent = acc + "% right · " + fmt(avgPts, 0) + " bracket pts · see results ↓";
    }

    function meter(v, max, tick, tickTitle) {
        return el("span", { class: "rb-meter" }, [
            el("span", { class: "rb-meter__fill", style: "width:" + (100 * v / max) + "%" }),
            tick === null ? null : el("span", { class: "rb-meter__tick", style: "left:" + (100 * tick / max) + "%", title: tickTitle })
        ]);
    }

    function paneSeasons(pane, res, chalk) {
        var tbl = el("table", { class: "rb-table" }, [el("thead", null, [el("tr", null, [
            el("th", { text: "Year" }), el("th", { text: "Games right" }), el("th", { text: "Bracket pts" }),
            el("th", { text: "Your champion" })])])]);
        var tb = el("tbody");
        res.seasons.forEach(function (s, i) {
            var ch = s.champion;
            tb.appendChild(el("tr", null, [
                el("td", { class: "rb-table__year", text: String(s.year) }),
                el("td", null, [el("span", { class: "rb-table__num", text: s.correct + "/" + s.games }),
                    meter(s.correct, s.games, chalk.seasonCorrect[i], "Chalk: " + chalk.seasonCorrect[i])]),
                el("td", null, [el("span", { class: "rb-table__num", text: String(s.bracketPoints) }),
                    meter(s.bracketPoints, 192, chalk.seasonPoints[i], "Chalk: " + chalk.seasonPoints[i])]),
                el("td", null, [teamTag(s, ch.team, { logo: true }), mark(ch.correct),
                    ch.correct ? null : el("span", { class: "rb-table__actual", text: "won by " + team(s, ch.actual).name })])
            ]));
        });
        tbl.appendChild(tb);
        pane.appendChild(tbl);
        pane.appendChild(el("p", { class: "rb-legend" }, [
            el("span", { class: "rb-legend__tick" }), "what chalk scored that year"]));
    }

    function paneRounds(pane, res) {
        var rows = res.rounds.map(function (r) {
            return el("div", { class: "rb-versus__row" }, [
                el("span", { class: "rb-versus__label", text: r.label }),
                el("span", { class: "rb-versus__track" }, [
                    el("span", { class: "rb-versus__fill", style: "width:" + pct(r.correct, r.games) + "%" })]),
                el("span", { class: "rb-versus__val", text: r.correct + "/" + r.games + " · " + pct(r.correct, r.games) + "%" })
            ]);
        });
        pane.appendChild(el("div", { class: "rb-versus rb-versus--rounds" }, rows));
        pane.appendChild(el("p", { class: "rb-note",
            text: "Share of games picked right in each round, across all tournaments, using the matchups that were actually played." }));
    }

    function paneText(pane) {
        var pre = el("pre", { class: "rb-code", text: S.res.canonical });
        pane.appendChild(pre);
        pane.appendChild(el("p", { class: "rb-note",
            text: "The same rule set in compact notation. LEAD(x) > n means one team leads statistic x by more than n." }));
        pane.appendChild(el("details", { class: "rb-details" }, [
            el("summary", { text: "Stored document (JSON)" }),
            el("pre", { class: "rb-code", text: JSON.stringify(S.res.normalized, null, 2) })]));
    }

    function byText(by) {
        if (by === "BYE") return "advanced unopposed";
        if (by.indexOf("F:") === 0) return by === "F:COIN_FLIP" ? "coin flip" : "fallback: " + STEP_SHORT[by.slice(2)];
        var i = S.doc.rules.findIndex(function (r) { return r.id === by; });
        return "rule " + (i + 1);
    }

    function paneGames(pane, res) {
        if (!S.gamesYear || !res.seasons.some(function (s) { return s.year === S.gamesYear; })) {
            S.gamesYear = res.seasons[res.seasons.length - 1].year;
        }
        var season = res.seasons.filter(function (s) { return s.year === S.gamesYear; })[0];
        pane.appendChild(el("div", { class: "rb-games__bar" }, [
            select(res.seasons.map(function (s) { return [s.year, String(s.year)]; }).reverse(), S.gamesYear,
                function (v) { S.gamesYear = parseInt(v, 10); S.openGame = null; renderScore(); }, { "aria-label": "Tournament year" }),
            seg([["played", "Games as played"], ["bracket", "Your bracket"]], S.gamesMode,
                function (m) { S.gamesMode = m; S.openGame = null; renderScore(); }, "Game list")
        ]));
        var list = el("div", { class: "rb-games" });
        var items = S.gamesMode === "played" ? season.gameResults : season.bracket;
        var lastRound = null;
        items.forEach(function (g) {
            if (g.round !== lastRound) {
                lastRound = g.round;
                var label = ROUNDS.filter(function (r) { return r[0] === g.round; })[0][1];
                list.appendChild(el("h4", { class: "rb-games__round", text: label }));
            }
            list.appendChild(S.gamesMode === "played" ? playedRow(season, g) : slotRow(season, g));
        });
        if (S.gamesMode === "played") {
            pane.appendChild(el("p", { class: "rb-legend rb-legend--games" }, [
                el("span", { class: "rb-legend__pick" }), "your rules' pick",
                el("strong", { class: "rb-legend__won", text: "Bold" }), "the team that won"]));
        }
        pane.appendChild(list);
        pane.appendChild(el("p", { class: "rb-note", text: S.gamesMode === "played"
            ? "Every game that was actually played, with the rule set's pick. Select a game to see each rule's reasoning."
            : "The bracket these rules fill out on their own. Later rounds pair the teams the rules advanced, so one wrong pick carries forward." }));
    }

    function playedRow(season, g) {
        var open = S.openGame === g.index;
        var row = el("div", { class: "rb-game" + (open ? " rb-game--open" : "") });
        var a = team(season, g.a), b = team(season, g.b);
        function side(id, t, score) {
            return el("span", { class: "rb-game__side" + (g.winner === id ? " rb-game__side--won" : "")
                    + (g.pick === id ? " rb-game__side--picked" : "") }, [
                el("span", { class: "rb-team__seed", text: String(t.seed || "") }),
                el("span", { class: "rb-game__name", text: t.name }),
                el("span", { class: "rb-game__score", text: g.walkover ? "" : String(score) })
            ]);
        }
        row.appendChild(el("button", { type: "button", class: "rb-game__main", "aria-expanded": String(open),
            onclick: function () { S.openGame = open ? null : g.index; renderScore(); } }, [
            side(g.a, a, g.scoreA), side(g.b, b, g.scoreB),
            el("span", { class: "rb-game__by", text: g.walkover ? "not played" : byText(g.by) }),
            g.walkover ? el("span", { class: "rb-mark" }) : mark(g.correct)
        ]));
        if (open) row.appendChild(trace(season, g));
        return row;
    }

    function slotRow(season, g) {
        var other = g.pick === g.a ? g.b : g.a;
        return el("div", { class: "rb-game rb-game--slot" }, [el("div", { class: "rb-game__main" }, [
            el("span", { class: "rb-game__side rb-game__side--picked" }, [teamTag(season, g.pick, {})]),
            el("span", { class: "rb-game__side" }, [el("span", { class: "rb-game__over", text: "over" }), teamTag(season, other, {})]),
            el("span", { class: "rb-game__by", text: g.correct ? byText(g.by) : "won by " + team(season, g.actual).abbr }),
            g.walkover ? el("span", { class: "rb-mark" }) : mark(g.correct)
        ])]);
    }

    /** Step-by-step reasoning for one game: what each rule saw and why it did or did not fire. */
    function trace(season, g) {
        var box = el("ol", { class: "rb-trace" });
        g.steps.forEach(function (s) {
            var idx = S.doc.rules.findIndex(function (r) { return r.id === s.rule; });
            var rule = S.doc.rules[idx], c = rule && rule.compare, inp = c ? input(c.stat) : null;
            var text;
            if (s.outcome === "SKIPPED_GUARD") text = "does not apply to this game.";
            else if (s.outcome === "SKIPPED_MISSING") text = "has no data for one of these teams.";
            else if (!c) text = s.outcome === "FIRED" ? "applies, so it picks " + team(season, g.pick).name + "."
                : "applies, but there is no " + ROLE_TEXT[rule.pick].replace("the ", "") + " in this game.";
            else if (s.leader === null) text = inp.shortTitle + " is dead even, so it cannot fire.";
            else {
                var lead = team(season, s.leader).name, trail = team(season, s.leader === g.a ? g.b : g.a).name;
                var u = unitLabel(inp, c.unit).replace(/\.$/, "");
                var adv = s.advantage === null ? "an unlimited margin"
                    : shown(inp, c.unit, s.advantage).toFixed(c.unit === "ABSOLUTE" ? Math.min(3, inp.decimals + 1) : 2) + " " + u;
                var need = trim(shown(inp, c.unit, c.by)) + " " + u;
                var facts = inp.shortTitle + ": " + lead + " " + (inp.kind === "SEED" ? s.leaderValue : value(inp, s.leaderValue))
                    + ", " + trail + " " + (inp.kind === "SEED" ? s.trailerValue : value(inp, s.trailerValue))
                    + ". Lead of " + adv + "; needs more than " + need + ". ";
                if (s.outcome === "FIRED") text = facts + "Fires and picks " + team(season, g.pick).name + ".";
                else if (s.outcome === "SKIPPED_UNBOUND") text = facts + "Would fire, but there is no "
                    + ROLE_TEXT[rule.pick].replace("the ", "") + " in this game.";
                else if (s.advantage !== null && s.advantage > c.by) text = facts + "Big enough, but the leader is not "
                    + ROLE_TEXT[c.leaderMustBe] + ".";
                else text = facts + "Too close, so it falls through.";
            }
            box.appendChild(el("li", { class: "rb-trace__step rb-trace__step--" + (s.outcome === "FIRED" ? "fired" : "pass") }, [
                el("span", { class: "rb-trace__rule", text: "Rule " + (idx + 1) }), el("span", { text: text })]));
        });
        if (g.by.indexOf("F:") === 0) {
            box.appendChild(el("li", { class: "rb-trace__step rb-trace__step--fired" }, [
                el("span", { class: "rb-trace__rule", text: "Fallback" }),
                el("span", { text: "No rule fired. " + ROLE_TEXT[g.by.slice(2)].replace(/^./, function (ch) { return ch.toUpperCase(); })
                    + " decides: " + team(season, g.pick).name + "." })]));
        }
        box.appendChild(el("li", { class: "rb-trace__step rb-trace__step--result" }, [
            el("span", { class: "rb-trace__rule", text: "Result" }),
            el("span", { text: team(season, g.winner).name + " won" + (g.walkover ? " (game not played)" : ", " + Math.max(g.scoreA, g.scoreB)
                + "–" + Math.min(g.scoreA, g.scoreB)) + ". The pick was " + (g.correct ? "right." : "wrong.") })]));
        return box;
    }

    // ── Stat explorer ─────────────────────────────────────────────────────

    var details = {};   // input name -> /inputs/{name} payload
    var UNIT_KEY = { STD_DEV: "sd", PERCENT: "pct", ABSOLUTE: "abs" };

    function power(row) { return row.games ? row.leaderWins / row.games : 0; }

    function openExplorer(stat, ruleId) {
        var rule = ruleId ? ruleById(ruleId) : null;
        var c = rule && rule.compare && (!stat || rule.compare.stat === stat) ? rule.compare : null;
        var first = stat || S.boot.inputs.slice().sort(function (a, b) { return power(b) - power(a); })[0].input.name;
        S.ex = { ruleId: ruleId || null, stat: first, sort: (S.ex && S.ex.sort) || "power", query: "",
            unit: c ? c.unit : null, by: c ? c.by : null, dir: c ? c.prefer || null : null };
        $("rb-ex-search").value = "";
        var dlg = $("rb-explorer");
        if (!dlg.open) dlg.showModal();
        renderExplorerList();
        selectStat(first, true);
    }

    function closeExplorer() {
        var dlg = $("rb-explorer");
        if (dlg.open) dlg.close();
        S.ex = null;
    }

    function renderExplorerList() {
        var host = clear($("rb-ex-items")), ex = S.ex, q = ex.query.trim().toLowerCase();
        var rows = S.boot.inputs.filter(function (r) {
            return !q || (r.input.title + " " + r.input.shortTitle + " " + r.input.category).toLowerCase().indexOf(q) >= 0;
        });
        if (ex.sort === "power") rows = rows.slice().sort(function (a, b) { return power(b) - power(a); });
        var lastCat = null;
        rows.forEach(function (r) {
            if (ex.sort === "category" && r.input.category !== lastCat) {
                lastCat = r.input.category;
                host.appendChild(el("h4", { class: "rb-ex-cat", text: lastCat }));
            }
            var p = 100 * power(r);
            host.appendChild(el("button", { type: "button", "data-stat": r.input.name,
                class: "rb-ex-item" + (r.input.name === ex.stat ? " rb-ex-item--on" : ""),
                onclick: function () { selectStat(r.input.name, false); } }, [
                el("span", { class: "rb-ex-item__name", text: r.input.shortTitle }),
                el("span", { class: "rb-ex-item__cat", text: ex.sort === "power" ? r.input.category : "" }),
                el("span", { class: "rb-ex-item__track" }, [
                    el("span", { class: "rb-ex-item__fill", style: "width:" + Math.max(0, Math.min(100, (p - 50) * 4)) + "%" })]),
                el("span", { class: "rb-ex-item__val", text: fmt(p, 0) + "%" })
            ]));
        });
        if (!rows.length) host.appendChild(el("p", { class: "text-muted rb-ex-empty", text: "No statistic matches that search." }));
        document.querySelectorAll("#rb-explorer [data-sort]").forEach(function (b) {
            b.setAttribute("aria-pressed", String(b.getAttribute("data-sort") === ex.sort));
        });
    }

    function selectStat(name, keepThreshold) {
        var ex = S.ex, inp = input(name);
        ex.stat = name;
        if (!keepThreshold || !ex.unit || inp.units.indexOf(ex.unit) < 0) {
            ex.unit = inp.units.indexOf("STD_DEV") >= 0 ? "STD_DEV" : inp.units[0];
            ex.by = ex.unit === "STD_DEV" ? 0.5 : inp.kind === "SEED" ? 2 : 1;
            ex.dir = null;
        }
        document.querySelectorAll("#rb-ex-items .rb-ex-item").forEach(function (b) {
            b.classList.toggle("rb-ex-item--on", b.getAttribute("data-stat") === name);
        });
        var host = $("rb-ex-detail");
        if (details[name]) return renderDetail();
        clear(host).appendChild(el("p", { class: "text-muted", text: "Loading…" }));
        fetch(API + "/inputs/" + encodeURIComponent(name))
            .then(function (r) { return r.json(); })
            .then(function (d) { details[name] = d; if (S.ex && S.ex.stat === name) renderDetail(); })
            .catch(function () { clear(host).appendChild(el("p", { class: "rb-issue rb-issue--error", text: "Could not load this statistic." })); });
    }

    function renderDetail() {
        var ex = S.ex, d = details[ex.stat], inp = d.input, sum = S.inputs[inp.name];
        var host = clear($("rb-ex-detail"));
        var dir = ex.dir || defaultDir(inp);
        var better = inp.neutral ? "A style statistic: neither high nor low is better"
            : inp.higherIsBetter ? "Higher is better" : "Lower is better";

        host.appendChild(el("header", { class: "rb-ex-head" }, [
            el("h2", { class: "rb-ex-title", text: inp.title }),
            el("p", { class: "rb-ex-tags" }, [el("span", { class: "rb-chip", text: inp.category }),
                el("span", { class: "rb-chip rb-chip--fixed", text: better })]),
            inp.description ? el("p", { class: "rb-ex-desc", text: inp.description }) : null,
            inp.mechanics ? el("details", { class: "rb-details" }, [
                el("summary", { text: "How it is calculated" }), el("p", { text: inp.mechanics })]) : null
        ]));

        if (inp.kind !== "SEED" && d.binCounts.length) {
            var nTeams = d.binCounts.reduce(function (a, b) { return a + b; }, 0);
            host.appendChild(el("section", { class: "rb-ex-sec" }, [
                el("h3", { class: "rb-block__title", text: "Where teams sit" }),
                el("div", { class: "rb-chart", id: "rb-ex-dist" }),
                el("p", { class: "rb-note", text: "Bars: all " + nTeams + " Division I teams entering the " + d.season
                    + " tournament. Dots: the teams that made the field. One standard deviation is "
                    + trim(d.stddev * inp.displayScale, inp.decimals + 1) + (inp.displayUnit ? " " + inp.displayUnit : "")
                    + ", and tournament teams are bunched together, so a full standard deviation between two of them is a big gap." })
            ]));
        }

        var p = pct(sum.leaderWins, sum.games);
        var verdict = p >= 65 ? "a strong signal" : p >= 57 ? "a useful signal" : p >= 53 ? "a weak signal" : "no better than a coin flip";
        host.appendChild(el("section", { class: "rb-ex-sec" }, [
            el("h3", { class: "rb-block__title", text: "Does leading this statistic predict the winner?" }),
            el("p", { class: "rb-ex-headline" }, [
                el("strong", { text: p + "%" }),
                " of " + sum.games + " tournament games were won by the team with the "
                + (inp.higherIsBetter ? "higher" : "lower") + " " + inp.shortTitle + " — " + verdict
                + ". Always taking the better seed gets " + pct(S.inputs.seed.leaderWins, S.inputs.seed.games) + "%."
            ]),
            el("div", { class: "rb-ex-controls" }, [
                el("span", { class: "rb-ex-controls__label", text: "Measure the lead in" }),
                seg(inp.units.map(function (u) { return [u, u === "ABSOLUTE" ? absUnit(inp) : UNIT_TEXT[u]]; }), ex.unit, function (u) {
                    var sd = d.stddev;
                    if (sd && ex.unit === "STD_DEV" && u === "ABSOLUTE") ex.by = +(ex.by * sd).toPrecision(3);
                    else if (sd && ex.unit === "ABSOLUTE" && u === "STD_DEV") ex.by = Math.round(100 * ex.by / sd) / 100;
                    else ex.by = u === "PERCENT" ? 10 : u === "STD_DEV" ? 0.5 : 1;
                    ex.unit = u;
                    renderDetail();
                }, "Unit"),
                inp.neutral || ex.dir ? seg([["HIGHER", "higher leads"], ["LOWER", "lower leads"]], dir, function (v) {
                    ex.dir = v === defaultDir(inp) ? null : v; renderDetail(); }, "Direction") : null
            ]),
            el("p", { class: "rb-chart__title", text: "How often the leader wins, when the lead is bigger than…" }),
            el("div", { class: "rb-chart", id: "rb-ex-curve" }),
            el("p", { class: "rb-chart__title", text: "Share of games with a lead that big" }),
            el("div", { class: "rb-chart", id: "rb-ex-cover" }),
            el("p", { class: "rb-ex-readout", id: "rb-ex-readout" }),
            el("p", { class: "rb-note", text: "Raising the threshold makes a rule more accurate but lets it decide fewer games. "
                + "Click the chart to set the threshold. The line is dashed where fewer than 20 games remain." })
        ]));

        var rule = ex.ruleId ? ruleById(ex.ruleId) : null;
        host.appendChild(el("footer", { class: "rb-ex-foot" }, [
            el("button", { type: "button", class: "btn btn--primary", id: "rb-ex-apply", onclick: applyExplorer,
                text: rule ? "Use " + inp.shortTitle + " in this rule" : "Add a rule with " + inp.shortTitle }),
            el("button", { type: "button", class: "btn btn--outline", text: "Cancel", onclick: closeExplorer }),
            inp.kind === "STAT" ? el("a", { class: "rb-link", href: "/stats/" + inp.name, target: "_blank", rel: "noopener",
                text: "Full statistic page" }) : null
        ]));

        drawDistribution(d);
        drawCurves(d);
    }

    function applyExplorer() {
        var ex = S.ex, inp = input(ex.stat);
        var compare = { stat: ex.stat, by: ex.by, unit: ex.unit };
        if (ex.dir && ex.dir !== defaultDir(inp)) compare.prefer = ex.dir;
        var rule = ex.ruleId ? ruleById(ex.ruleId) : null;
        if (rule) {
            if (rule.compare && rule.compare.leaderMustBe) compare.leaderMustBe = rule.compare.leaderMustBe;
            if (!rule.compare) rule.pick = "LEADER";
            rule.compare = compare;
        } else {
            S.doc.rules.push({ id: newId(), compare: compare, pick: "LEADER" });
        }
        closeExplorer();
        renderLadder();
        changed(true);
    }

    /** Leads in the explorer's unit as [{v, won}], display-scaled; infinite percent leads become Infinity. */
    function leadSeries(d) {
        var ex = S.ex, inp = d.input, key = UNIT_KEY[ex.unit];
        var flip = ex.dir && ex.dir !== defaultDir(inp);
        return d.leads.map(function (r) {
            var v = r[key];
            if (v === null || v === undefined) v = ex.unit === "PERCENT" ? Infinity : null;
            return v === null ? null : { v: shown(inp, ex.unit, v), won: flip ? !r.won : r.won };
        }).filter(Boolean);
    }

    function statsAbove(rows, t) {
        var n = 0, w = 0;
        for (var i = 0; i < rows.length; i++) if (rows[i].v > t) { n++; if (rows[i].won) w++; }
        return { n: n, w: w, rate: n ? w / n : null };
    }

    function svgIn(id, height) {
        var host = clear($(id));
        var width = Math.max(280, host.clientWidth);
        var svg = d3.select(host).append("svg").attr("viewBox", "0 0 " + width + " " + height)
            .attr("width", "100%").attr("height", height).attr("role", "img");
        return { svg: svg, w: width, h: height, host: host };
    }

    function exTip(evt, lines) {
        var tip = $("rb-ex-tip");
        if (!tip) {
            tip = el("div", { class: "rb-tip", id: "rb-ex-tip", role: "tooltip" });
            $("rb-explorer").appendChild(tip);   // inside the dialog: the top layer hides anything outside it
        }
        if (!lines) { tip.hidden = true; return; }
        clear(tip);
        lines.forEach(function (l, i) { tip.appendChild(el("div", { class: i ? "rb-tip__line" : "rb-tip__head", text: l })); });
        tip.hidden = false;
        var box = $("rb-explorer").getBoundingClientRect();
        var x = evt.clientX - box.left + 14, y = evt.clientY - box.top + 14;
        if (x + tip.offsetWidth > box.width - 8) x = evt.clientX - box.left - tip.offsetWidth - 14;
        tip.style.left = x + "px";
        tip.style.top = y + "px";
    }

    function drawCurves(d) {
        var ex = S.ex, inp = d.input, rows = leadSeries(d);
        if (!rows.length) return;
        var finite = rows.map(function (r) { return r.v; }).filter(isFinite).sort(d3.ascending);
        var xmax = d3.quantile(finite, 0.95) || 1;
        var marker = shown(inp, ex.unit, ex.by);
        xmax = Math.max(xmax, marker * 1.15, 1e-9);
        var N = rows.length, steps = 60, pts = [];
        for (var i = 0; i <= steps; i++) {
            var t = xmax * i / steps, s = statsAbove(rows, t);
            pts.push({ t: t, n: s.n, rate: s.rate, cover: s.n / N });
        }
        var unitTxt = unitLabel(inp, ex.unit), m = { l: 40, r: 12, t: 8, b: 22 };

        function panel(id, height, yDomain, yTicks, yFmt, draw) {
            var c = svgIn(id, height);
            var x = d3.scaleLinear().domain([0, xmax]).range([m.l, c.w - m.r]);
            var y = d3.scaleLinear().domain(yDomain).range([height - m.b, m.t]);
            var g = c.svg.append("g").attr("class", "rb-axis");
            yTicks.forEach(function (v) {
                g.append("line").attr("class", "rb-grid-line").attr("x1", m.l).attr("x2", c.w - m.r).attr("y1", y(v)).attr("y2", y(v));
                g.append("text").attr("x", m.l - 6).attr("y", y(v)).attr("dy", "0.32em").attr("text-anchor", "end").text(yFmt(v));
            });
            x.ticks(6).forEach(function (v) {
                g.append("text").attr("x", x(v)).attr("y", height - 6).attr("text-anchor", "middle")
                    .text(trim(v, 2) + (v === 0 ? "" : ex.unit === "PERCENT" ? "%" : ""));
            });
            draw(c.svg, x, y);
            c.svg.append("line").attr("class", "rb-marker").attr("x1", x(marker)).attr("x2", x(marker))
                .attr("y1", m.t).attr("y2", height - m.b);
            var cross = c.svg.append("line").attr("class", "rb-cross").attr("y1", m.t).attr("y2", height - m.b).style("display", "none");
            c.svg.append("rect").attr("class", "rb-hit").attr("x", m.l).attr("y", 0).attr("width", c.w - m.l - m.r).attr("height", height)
                .on("mousemove", function (evt) {
                    var t = Math.max(0, Math.min(xmax, x.invert(d3.pointer(evt)[0]))), s = statsAbove(rows, t);
                    cross.style("display", null).attr("x1", x(t)).attr("x2", x(t));
                    exTip(evt, ["Lead bigger than " + trim(t, 2) + " " + unitTxt,
                        s.n ? "Leader won " + pct(s.w, s.n) + "% (" + s.w + " of " + s.n + ")" : "No games with a lead that big",
                        pct(s.n, N) + "% of games qualify"]);
                })
                .on("mouseleave", function () { cross.style("display", "none"); exTip(null, null); })
                .on("click", function (evt) {
                    var step = sliderStep(inp, ex.unit);
                    var t = Math.max(0, Math.round(x.invert(d3.pointer(evt)[0]) / step) * step);
                    ex.by = stored(inp, ex.unit, +t.toFixed(4));
                    exTip(null, null);
                    drawCurves(d);
                });
        }

        var lo = Math.min(0.4, d3.min(pts, function (p) { return p.rate === null ? 1 : p.rate; }));
        panel("rb-ex-curve", 150, [Math.floor(lo * 10) / 10, 1], [0.5, 0.75, 1], function (v) { return Math.round(v * 100) + "%"; },
            function (svg, x, y) {
                svg.append("text").attr("class", "rb-ref-label").attr("x", x(xmax)).attr("y", y(0.5) - 4)
                    .attr("text-anchor", "end").text("coin flip");
                svg.select(".rb-grid-line").classed("rb-grid-line--ref", true);
                var line = d3.line().x(function (p) { return x(p.t); }).y(function (p) { return y(p.rate); });
                var solid = pts.filter(function (p) { return p.rate !== null && p.n >= 20; });
                var thin = pts.filter(function (p) { return p.rate !== null && p.n < 20 && p.n > 0; });
                if (solid.length && thin.length) thin.unshift(solid[solid.length - 1]);
                svg.append("path").attr("class", "rb-line").attr("d", line(solid));
                svg.append("path").attr("class", "rb-line rb-line--thin").attr("d", line(thin));
            });
        panel("rb-ex-cover", 80, [0, 1], [0, 0.5, 1], function (v) { return Math.round(v * 100) + "%"; },
            function (svg, x, y) {
                svg.append("path").attr("class", "rb-area").attr("d", d3.area()
                    .x(function (p) { return x(p.t); }).y0(y(0)).y1(function (p) { return y(p.cover); })(pts));
            });

        var s = statsAbove(rows, marker), readout = clear($("rb-ex-readout"));
        readout.appendChild(el("span", { class: "rb-ex-readout__key" }));
        readout.appendChild(el("span", null, [
            "With a threshold of ", el("strong", { text: trim(marker, 2) + " " + unitTxt }), ", this rule on its own would decide ",
            el("strong", { text: s.n + " of " + N + " games (" + pct(s.n, N) + "%)" }),
            s.n ? " and get " : "", s.n ? el("strong", { text: pct(s.w, s.n) + "% of them right" }) : null, "."]));
        var apply = $("rb-ex-apply");
        if (apply) apply.textContent = (ex.ruleId && ruleById(ex.ruleId) ? "Use " : "Add a rule: ")
            + inp.shortTitle + " by more than " + trim(marker, 2) + " " + unitTxt;
    }

    function drawDistribution(d) {
        if (!$("rb-ex-dist")) return;
        var inp = d.input, k = inp.displayScale, c = svgIn("rb-ex-dist", 160);
        var m = { l: 12, r: 12, t: 46, b: 22 };
        var edges = d.binEdges.map(function (e) { return e * k; });
        var x = d3.scaleLinear().domain([edges[0], edges[edges.length - 1]]).range([m.l, c.w - m.r]);
        var y = d3.scaleLinear().domain([0, d3.max(d.binCounts)]).range([c.h - m.b, m.t]);
        var g = c.svg.append("g");
        d.binCounts.forEach(function (n, i) {
            g.append("rect").attr("class", "rb-hist").attr("x", x(edges[i]) + 1).attr("width", Math.max(1, x(edges[i + 1]) - x(edges[i]) - 2))
                .attr("y", y(n)).attr("height", y(0) - y(n))
                .on("mousemove", function (evt) { exTip(evt, [trim(edges[i], inp.decimals) + " to " + trim(edges[i + 1], inp.decimals), plural(n, "team")]); })
                .on("mouseleave", function () { exTip(null, null); });
        });
        var axis = c.svg.append("g").attr("class", "rb-axis");
        axis.append("line").attr("class", "rb-grid-line").attr("x1", m.l).attr("x2", c.w - m.r).attr("y1", y(0)).attr("y2", y(0));
        x.ticks(7).forEach(function (v) {
            axis.append("text").attr("x", x(v)).attr("y", c.h - 6).attr("text-anchor", "middle")
                .text(trim(v, inp.decimals) + (k === 100 ? "%" : ""));
        });
        if (d.mean !== null) {
            c.svg.append("line").attr("class", "rb-marker rb-marker--mean").attr("x1", x(d.mean * k)).attr("x2", x(d.mean * k))
                .attr("y1", m.t - 4).attr("y2", y(0));
            c.svg.append("text").attr("class", "rb-ref-label").attr("x", x(d.mean * k) + 5).attr("y", m.t + 8).text("Division I average");
        }
        // Tournament field: one dot per team, stacked upward where they collide
        var cols = {}, r = 3.5;
        d.field.forEach(function (t) {
            var px = x(t.value * k), col = Math.round(px / (2 * r + 1)), n = cols[col] = (cols[col] || 0) + 1;
            c.svg.append("circle").attr("class", "rb-dot").attr("cx", col * (2 * r + 1)).attr("cy", m.t - 10 - (n - 1) * (2 * r + 1)).attr("r", r)
                .on("mousemove", function (evt) { exTip(evt, [t.name, "Seed " + t.seed, inp.shortTitle + ": " + value(inp, t.value)]); })
                .on("mouseleave", function () { exTip(null, null); });
        });
    }

    // ── Starters, header actions, init ────────────────────────────────────

    function renderStarters() {
        var host = clear($("rb-starters"));
        host.appendChild(el("span", { class: "rb-starters__lead", text: "Start from an example:" }));
        function load(name, doc) {
            if (S.doc.rules.length && !confirm("Replace the rules you have now with this example?")) return;
            adoptDoc(doc);
            S.name = name; S.savedId = null;
            $("rb-name").value = name;
            if ($("rb-saved")) { $("rb-saved").value = ""; $("rb-delete").hidden = true; }
            renderLadder(); changed(true);
        }
        S.boot.templates.forEach(function (t) {
            host.appendChild(el("button", { type: "button", class: "rb-starter", title: t.blurb, text: t.name,
                onclick: function () { load(t.name, JSON.parse(t.json)); } }));
        });
        host.appendChild(el("button", { type: "button", class: "rb-starter rb-starter--blank", text: "Blank",
            title: "Start with no rules", onclick: function () { load("", blankDoc()); } }));
    }

    function bindHeader() {
        var name = $("rb-name");
        name.value = S.name;
        name.addEventListener("input", function () { S.name = name.value; saveDraft(); });

        $("rb-share").addEventListener("click", function (e) {
            var link = shareLink(), btn = e.currentTarget;
            if (navigator.clipboard && navigator.clipboard.writeText) {
                navigator.clipboard.writeText(link).then(function () { flash(btn, "Link copied"); },
                    function () { prompt("Copy this link", link); });
            } else prompt("Copy this link", link);
        });

        $("rb-add-compare").addEventListener("click", function () { openExplorer(null, null); });
        $("rb-add-always").addEventListener("click", function () {
            var r = { id: newId(), guard: { seedMatchup: [1, 16] }, pick: "BETTER_SEED" };
            S.doc.rules.unshift(r);
            S.openGuards[r.id] = true;
            renderLadder(); changed(true);
        });

        var how = $("rb-how");
        try { if (localStorage.getItem(HOW_KEY)) how.hidden = true; } catch (e) { /* ignore */ }
        $("rb-how-close").addEventListener("click", function () {
            how.hidden = true;
            try { localStorage.setItem(HOW_KEY, "1"); } catch (e) { /* ignore */ }
        });

        var dlg = $("rb-explorer");
        $("rb-ex-close").addEventListener("click", closeExplorer);
        dlg.addEventListener("click", function (e) { if (e.target === dlg) closeExplorer(); });
        dlg.addEventListener("close", function () { S.ex = null; });
        $("rb-ex-search").addEventListener("input", function (e) { if (S.ex) { S.ex.query = e.target.value; renderExplorerList(); } });
        dlg.querySelectorAll("[data-sort]").forEach(function (b) {
            b.addEventListener("click", function () { if (S.ex) { S.ex.sort = b.getAttribute("data-sort"); renderExplorerList(); } });
        });

        var save = $("rb-save");
        if (!save) return;
        save.addEventListener("click", function () {
            if (!S.name.trim()) { name.focus(); name.classList.add("rb-name--needed"); return; }
            name.classList.remove("rb-name--needed");
            fetch("/account/rules", { method: "POST", headers: csrf(),
                body: JSON.stringify({ id: S.savedId, name: S.name, definition: JSON.stringify(cleanDoc()) }) })
                .then(function (r) { return r.json().then(function (b) { return { ok: r.ok, body: b }; }); })
                .then(function (r) {
                    if (!r.ok) { alert(r.body.message || "Could not save this rule set."); return; }
                    S.savedId = r.body.id;
                    saveDraft(); refreshSaved(r.body.id); flash(save, "Saved");
                })
                .catch(function () { alert("Could not save this rule set."); });
        });
        $("rb-enter").addEventListener("click", function () {
            if (!S.name.trim()) { name.focus(); name.classList.add("rb-name--needed"); return; }
            name.classList.remove("rb-name--needed");
            if (!S.res || !S.res.ok) { alert("Finish the highlighted rule before entering."); return; }
            fetch("/account/rules/entry", { method: "POST", headers: csrf(),
                body: JSON.stringify({ name: S.name, definition: JSON.stringify(cleanDoc()) }) })
                .then(function (r) { return r.json().then(function (b) { return { ok: r.ok, body: b }; }); })
                .then(function (r) {
                    if (!r.ok) { alert(r.body.message || "Could not enter this rule set."); return; }
                    S.entryState = r.body; paintEntry();
                })
                .catch(function () { alert("Could not enter this rule set."); });
        });
        $("rb-saved").addEventListener("change", function (e) {
            var pick = (S.saved || []).filter(function (s) { return String(s.id) === e.target.value; })[0];
            if (!pick) { S.savedId = null; $("rb-delete").hidden = true; return; }
            adoptDoc(JSON.parse(pick.definition));
            S.name = pick.name; S.savedId = pick.id;
            name.value = pick.name;
            $("rb-delete").hidden = false;
            renderLadder(); changed(true);
        });
        $("rb-delete").addEventListener("click", function () {
            if (!S.savedId || !confirm("Delete the saved rule set “" + S.name + "”? Your rules stay on screen.")) return;
            fetch("/account/rules/" + S.savedId, { method: "DELETE", headers: csrf() }).then(function () {
                S.savedId = null; saveDraft(); refreshSaved("");
            });
        });
    }

    function init() {
        fetch(API + "/bootstrap")
            .then(function (r) { return r.json(); })
            .then(function (boot) {
                S.boot = boot;
                boot.inputs.forEach(function (r) { S.inputs[r.input.name] = r; });
                if (!boot.seasons.length) {
                    clear($("rb-score")).appendChild(el("div", { class: "card rb-score__card" }, [
                        el("p", { class: "text-muted", text: "No completed tournaments are on file yet, so there is nothing to test rules against." })]));
                }
                var initial = loadInitial();
                try {
                    adoptDoc(initial && initial.doc ? initial.doc : JSON.parse(boot.templates[0].json));
                } catch (e) {
                    adoptDoc(blankDoc());
                }
                S.name = initial ? initial.name || "" : boot.templates[0].name;
                S.savedId = initial ? initial.savedId || null : null;
                renderStarters();
                bindHeader();
                renderLadder();
                refreshSaved();
                refreshEntry();
                if (boot.seasons.length) changed(true);
            })
            .catch(function () {
                clear($("rb-score")).appendChild(el("div", { class: "card rb-score__card" }, [
                    el("p", { class: "rb-issue rb-issue--error", text: "The rule builder could not load. Refresh to try again." })]));
            });
    }

    // One window listener for the life of the document; it always talks to the newest instance.
    window.__ruleBuilder = {
        resize: function () { if (S.ex && details[S.ex.stat]) { drawDistribution(details[S.ex.stat]); drawCurves(details[S.ex.stat]); } }
    };
    if (!window.__ruleBuilderBound) {
        window.__ruleBuilderBound = true;
        var resizeTimer = null;
        window.addEventListener("resize", function () {
            clearTimeout(resizeTimer);
            resizeTimer = setTimeout(function () { if (window.__ruleBuilder) window.__ruleBuilder.resize(); }, 150);
        });
    }

    if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", init);
    else init();
})();
