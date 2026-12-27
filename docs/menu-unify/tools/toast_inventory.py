#!/usr/bin/env python3
"""Finds every toast / transient-message call site in the Kotlin shell and the Rust engine and
writes the inventory tables of docs/menu-unify/TOASTS.md (between the GENERATED markers).

  python3 -I docs/menu-unify/tools/toast_inventory.py REPO            # rewrite the tables
  python3 -I docs/menu-unify/tools/toast_inventory.py REPO --check    # exit 1 when a call site has no
                                                                      # annotation, or an annotation no site

Annotations: ann_kt.txt / ann_rs.txt, one line per call site:
  ALIAS:line|when shown|kind|proposal[|current text, where the call passes a variable]
Kinds: F flash, N notice, E problem, P progress state, PAGE result or question page, ROW persistent
status, DROP removed, U upstream Link / RetroAchievements text left as is, - carrier (not a message).
Needs fontTools for the width columns (label.ttf); without it those columns are left out.
"""
import os, re, sys

KT = "android/app/src/main/java/fyi/slot/konkr"
RS = "crates/slot-android/src"
KT_ALIAS = {"A": "AppsActivity.kt", "L": "LowerScreenPanel.kt", "M": "MainActivity.kt",
            "RC": "roms/android/RomCleanUpPage.kt", "RS": "roms/android/RomSettingsPage.kt",
            "RU": "roms/android/RomUi.kt", "SL": "roms/android/ServerLibraryActivity.kt",
            "SU": "saves/android/SaveUi.kt", "CS": "saves/cloud/android/CloudStatesUi.kt",
            "CU": "saves/cloud/android/CloudUi.kt",
            "SN": "sync/android/SyncNowUi.kt"}
RS_ALIAS = {"R": "runtime.rs", "CL": "runtime/cart_library.rs", "CSt": "runtime/cart_studio.rs",
            "CH": "runtime/cheats_ui.rs", "CO": "runtime/controls_ui.rs",
            "runtime/koko_page.rs": "runtime/koko_page.rs"}
KT_PAT = re.compile(r'(SlotToast\.make(?:Ra)?Text\(|(?<![A-Za-z])Toast\.makeText\(|(?<![A-Za-z_])toast\()')
RS_PAT = re.compile(r'(?<![A-Za-z_:])(notify\(|set_error_message\(|hud\.toast\()')
NEEDS_ACTION = ("can't", "cannot", "couldn't", "failed", "unavailable", "paused", "mismatch", "needs", "check", "retry")


def balanced(src, start):
    i, depth, instr = start, 1, False
    while i < len(src) and depth > 0:
        c = src[i]
        if instr:
            if c == '\\': i += 1
            elif c == '"': instr = False
        elif c == '"': instr = True
        elif c == '(': depth += 1
        elif c == ')': depth -= 1
        i += 1
    return re.sub(r'\s+', ' ', src[start:i - 1]).strip()


def scan(root, base, pat, ext, skip):
    out = []
    for dp, _, fs in os.walk(os.path.join(root, base)):
        for f in sorted(fs):
            if not f.endswith(ext) or skip(f): continue
            p = os.path.join(dp, f)
            src = open(p, encoding="utf-8").read()
            for m in pat.finditer(src):
                ls = src.rfind('\n', 0, m.start()) + 1
                line_text = src[ls:src.find('\n', m.start())].strip()
                if re.match(r'(fn notify|fn set_error_message)', line_text) or line_text.startswith(('//', '*', '/*')):
                    continue
                if re.search(r'fun toast\(', line_text):
                    continue
                expr = balanced(src, src.find('(', m.start()) + 1)
                # the five Kotlin wrappers `fun toast(text) = ... SlotToast.makeText(activity, text, LONG)`
                # (`fun toast(...) = ui {` within the three lines above)
                prev = '\n'.join(src[:ls].split('\n')[-4:])
                if ext == ".kt" and re.search(r'fun toast\(', prev):
                    continue
                out.append((os.path.relpath(p, os.path.join(root, base)), src.count('\n', 0, m.start()) + 1,
                            m.group(1).rstrip('('), expr))
    return sorted(out)


def literals(expr):
    joined = re.sub(r'"\s*\+\s*"', '', expr)
    return re.findall(r'"((?:[^"\\]|\\.)*)"', joined)


def shown_text(expr):
    e = re.sub(r'^(this@MainActivity|this|activity|context), ', '', expr)
    e = re.sub(r', (if \(needsAction\) )?Toast\.LENGTH_\w+( else Toast\.LENGTH_\w+)?$', '', e)
    e = re.sub(r', (time|now|self\.born\.elapsed\(\)\.as_millis\(\) as u64)$', '', e)
    e = re.sub(r'"\s*\+\s*"', '', e)
    e = re.sub(r'\.into\(\)$', '', e)
    return e


def metrics(repo):
    try:
        from fontTools.ttLib import TTFont
    except ImportError:
        return None
    font = TTFont(os.path.join(repo, "crates/slot-ui/assets/label.ttf"))
    cmap, hmtx, upm = font.getBestCmap(), font["hmtx"], font["head"].unitsPerEm
    sp, ls = 12.5, 0.09           # SlotToast.kt: textSize 12.5f, letterSpacing .09f, upper case

    def w(s):
        return sum(hmtx[cmap.get(ord(c)) or cmap.get(ord('?'))][0] / upm * sp + ls * sp for c in s.upper())

    def lines(s, room):
        n, cur, space = 1, 0.0, w(' ')
        for word in s.split(' '):
            ww = w(word)
            if cur == 0: cur = ww
            elif cur + space + ww <= room: cur += space + ww
            else: n, cur = n + 1, ww
        return n
    # text room in dp = screen width in dp - 80 (17 + 19 padding, 32 logo, 12 gap); the density override gives
    # every screen a 426.67 dp short side
    return lambda s: (lines(s, 426.67 * 16 / 9 - 80), lines(s, 426.67 - 80))


def esc(s):
    return s.replace('|', '\\|').replace('\n', ' ')


def load(path, alias):
    ann = {}
    for raw in open(path, encoding="utf-8"):
        raw = raw.rstrip('\n')
        if not raw: continue
        parts = raw.split('|')
        a, line = parts[0].split(':')
        ann[(alias[a], int(line))] = parts[1:] + [''] * (5 - len(parts))
    return ann


def table(rows, ann, base, kotlin, measure):
    out = ["| Where | When | Current text (verbatim; `$x` and `${..}` are filled in at run time) | Shown | Size | Kind | Proposed |",
           "|---|---|---|---|---|---|---|"]
    missing = []
    for f, line, call, expr in rows:
        a = ann.get((f, line))
        if a is None:
            missing.append(f"{f}:{line}")
            continue
        when, kind, proposal, override = a[0], a[1], a[2], a[3]
        lits = literals(expr)
        longest = max(lits, key=len) if lits else ''
        if call == "hud.toast":
            shown, size = "HUD, 1.5 s", "1 line, 240 px"
        else:
            if kotlin:
                long_ = "LENGTH_SHORT" not in expr or "LENGTH_LONG" in expr
                both = "LENGTH_SHORT" in expr and "LENGTH_LONG" in expr
            else:
                text = ("couldn't " if call == "set_error_message" else "") + ' '.join(lits)
                long_ = any(k in text.lower() for k in NEEDS_ACTION)
                both = False
            shown = "3.5 s or 2 s" if both else ("3.5 s" if long_ else "2 s")
            size = ""
            if longest:
                size = f"{len(longest)} ch"
                if measure:
                    wide, square = measure(longest)
                    size += f", {wide} / {square} lines" + (" **cut**" if square > 3 else "")
        current = override if override else f"`{shown_text(expr)}`"
        out.append(f"| `{f}:{line}` | {esc(when)} | {esc(current)} | {shown} | {size} | {kind} | {esc(proposal)} |")
    return out, missing


def main():
    repo = sys.argv[1]
    check = "--check" in sys.argv
    here = os.path.dirname(os.path.abspath(__file__))
    kt = scan(repo, KT, KT_PAT, ".kt", lambda f: f == "SlotToast.kt")
    rs = scan(repo, RS, RS_PAT, ".rs", lambda f: f.endswith("_tests.rs") or f == "notify.rs")
    # set_error_message's own notify(notice) carries its callers' notices; the tests at the end of
    # runtime.rs are no call sites.
    with open(os.path.join(repo, RS, "runtime.rs"), encoding="utf-8") as src:
        tests = next((n for n, l in enumerate(src, 1) if l.startswith("mod error_notice_tests")), 10 ** 9)
    rs = [r for r in rs if not (r[0] == "runtime.rs" and (r[3] == "notice" or r[1] > tests))]
    ann_kt, ann_rs = load(os.path.join(here, "ann_kt.txt"), KT_ALIAS), load(os.path.join(here, "ann_rs.txt"), RS_ALIAS)
    measure = metrics(repo)
    t_kt, miss_kt = table(kt, ann_kt, KT, True, measure)
    t_rs, miss_rs = table(rs, ann_rs, RS, False, measure)
    stale = [f"{f}:{l}" for (f, l) in list(ann_kt) + list(ann_rs)
             if (f, l) not in {(r[0], r[1]) for r in kt + rs}]
    kinds = {}
    for a in list(ann_kt.values()) + list(ann_rs.values()):
        kinds[a[1]] = kinds.get(a[1], 0) + 1
    summary = (f"Call sites found: Kotlin {len(kt)}, Rust {len(rs)} "
               f"({sum(1 for r in rs if r[2] != 'hud.toast')} messages, {sum(1 for r in rs if r[2] == 'hud.toast')} HUD toast sites). "
               "By kind: " + ", ".join(f"{k} {v}" for k, v in sorted(kinds.items())) + ".")
    if check:
        for m in miss_kt + miss_rs: print("no annotation:", m)
        for s in stale: print("annotation without a call site:", s)
        print(summary)
        sys.exit(1 if miss_kt or miss_rs or stale else 0)
    doc = os.path.join(here, "..", "TOASTS.md")
    text = open(doc, encoding="utf-8").read()
    for tag, body in (("KOTLIN", t_kt), ("RUST", t_rs), ("COUNTS", [summary])):
        a, b = f"<!-- GENERATED:{tag} -->", f"<!-- /GENERATED:{tag} -->"
        i, j = text.index(a) + len(a), text.index(b)
        text = text[:i] + "\n" + "\n".join(body) + "\n" + text[j:]
    open(doc, "w", encoding="utf-8").write(text)
    print(summary)
    if miss_kt or miss_rs or stale: print("WARNING: run --check")


if __name__ == "__main__":
    main()
