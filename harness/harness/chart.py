"""SVG chart of a load-test CSV (Step 32): throughput and p99 against concurrency.

Two panels side by side, one per measure (never two y-scales on one chart),
one line per scenario, log2 x axis (concurrency doubles each level). No
plotting library: the SVG is written directly, so the harness needs nothing
new. Light and dark colours are both defined; the dark ones apply when the
viewer's system is in dark mode.
"""

from __future__ import annotations

from pathlib import Path
from xml.sax.saxutils import escape

# Reference categorical palette, slots 1-2 (validated: CVD dE 24.7, contrast >= 3:1).
SERIES = {"spread": ("#2a78d6", "#3987e5"), "hot": ("#eb6834", "#d95926")}
LABELS = {"spread": "spread (1,000 accounts)", "hot": "hot account (90% to one)"}

PANEL_W, PANEL_H = 440, 300
PAD_L, PAD_R, PAD_T, PAD_B = 64, 96, 44, 52
GAP = 24


def _nice_step(v: float) -> float:
    """Smallest of 1, 2, 5 x 10^k that is at least v (so tick labels stay round)."""
    if v <= 0:
        return 1
    mag = 10 ** (len(str(int(v))) - 1) if v >= 1 else 10 ** -len(str(int(1 / v)))
    for m in (1, 2, 5, 10):
        if v <= m * mag:
            return m * mag
    return 10 * mag


def _axis(vmax: float) -> tuple[float, list[float]]:
    """(top, ticks): about four round steps from 0 to just above vmax."""
    step = _nice_step(vmax / 4)
    n = max(1, -(-vmax // step))          # ceil
    return n * step, [i * step for i in range(int(n) + 1)]


def _fmt(v: float) -> str:
    return f"{v:,.0f}" if v >= 10 or v == 0 else f"{v:g}"


def _panel(x0: float, title: str, unit: str, rows_by_scenario: dict[str, list[dict]], key: str,
           levels: list[int], mark_peak: bool = False) -> list[str]:
    # 10% headroom, so the highest point and its label stay clear of the panel title.
    top, ticks = _axis(1.1 * max(float(r[key]) for rows in rows_by_scenario.values() for r in rows))
    plot_w, plot_h = PANEL_W - PAD_L - PAD_R, PANEL_H - PAD_T - PAD_B
    n = len(levels)

    def px(i: int) -> float:
        return x0 + PAD_L + (plot_w * i / (n - 1) if n > 1 else plot_w / 2)

    def py(v: float) -> float:
        return PAD_T + plot_h * (1 - v / top)

    out = [f'<text class="title" x="{x0 + PAD_L}" y="22">{escape(title)}</text>',
           f'<text class="muted" x="{x0 + PAD_L}" y="38">{escape(unit)}</text>']
    for t in ticks:
        y = py(t)
        cls = "axis" if t == 0 else "grid"
        out.append(f'<line class="{cls}" x1="{x0 + PAD_L}" x2="{x0 + PAD_L + plot_w}" y1="{y:.1f}" y2="{y:.1f}"/>')
        out.append(f'<text class="muted" x="{x0 + PAD_L - 8}" y="{y + 4:.1f}" text-anchor="end">{_fmt(t)}</text>')
    for i, c in enumerate(levels):
        out.append(f'<text class="muted" x="{px(i):.1f}" y="{PAD_T + plot_h + 18}" text-anchor="middle">{c}</text>')
    out.append(f'<text class="muted" x="{x0 + PAD_L + plot_w / 2:.1f}" y="{PANEL_H - 12}" '
               f'text-anchor="middle">concurrent clients</text>')

    # Direct labels at line ends, nudged apart if they'd collide.
    ends = []
    for name, rows in rows_by_scenario.items():
        by_c = {int(r["concurrency"]): float(r[key]) for r in rows}
        pts = [(px(i), py(by_c[c]), c, by_c[c]) for i, c in enumerate(levels) if c in by_c]
        path = " ".join(f"{'M' if j == 0 else 'L'}{x:.1f},{y:.1f}" for j, (x, y, _, _) in enumerate(pts))
        out.append(f'<path class="line s-{name}" d="{path}"/>')
        for x, y, c, v in pts:
            out.append(f'<circle class="dot s-{name}" cx="{x:.1f}" cy="{y:.1f}" r="4">'
                       f'<title>{escape(LABELS[name])}: {c} clients, {_fmt(v)} {escape(unit)}</title></circle>')
        if pts:
            ends.append([pts[-1][1], name, pts[-1][3]])
            if mark_peak:
                x, y, c, v = max(pts, key=lambda p: p[3])
                if (x, y) != pts[-1][:2]:
                    # Up and to the left: the lines are still climbing there, so it's empty.
                    out.append(f'<text class="label" x="{x - 8:.1f}" y="{y - 8:.1f}" text-anchor="end">'
                               f'peak {_fmt(v)}</text>')
    ends.sort()
    for j in range(1, len(ends)):
        if ends[j][0] - ends[j - 1][0] < 16:
            ends[j][0] = ends[j - 1][0] + 16
    for y, name, v in ends:
        out.append(f'<text class="label" x="{x0 + PAD_L + plot_w + 10}" y="{y + 4:.1f}">{name} {_fmt(v)}</text>')
    return out


def render(rows: list[dict], subtitle: str = "") -> str:
    scenarios = [s for s in SERIES if any(r["scenario"] == s for r in rows)]
    by = {s: [r for r in rows if r["scenario"] == s] for s in scenarios}
    levels = sorted({int(r["concurrency"]) for r in rows})
    width = 2 * PANEL_W + GAP
    height = PANEL_H + 40
    css_light = "".join(f".s-{s}{{stroke:{c[0]};}} .dot.s-{s}{{fill:{c[0]};}} .key.s-{s}{{fill:{c[0]};}}"
                        for s, c in SERIES.items())
    css_dark = "".join(f".s-{s}{{stroke:{c[1]};}} .dot.s-{s}{{fill:{c[1]};}} .key.s-{s}{{fill:{c[1]};}}"
                       for s, c in SERIES.items())
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" width="{width}" '
           f'height="{height}" font-family="-apple-system, BlinkMacSystemFont, Segoe UI, Helvetica, Arial, sans-serif" '
           f'font-size="12" role="img" aria-label="Ledger throughput and p99 latency against concurrency">',
           "<style>"
           ".bg{fill:#fcfcfb;} .title{fill:#0b0b0b;font-size:14px;font-weight:600;} "
           ".muted{fill:#898781;} .label{fill:#52514e;} .grid{stroke:#e1e0d9;stroke-width:1;} "
           ".axis{stroke:#c3c2b7;stroke-width:1;} .line{fill:none;stroke-width:2;stroke-linejoin:round;} "
           ".dot{stroke:#fcfcfb;stroke-width:2;} " + css_light +
           "@media (prefers-color-scheme: dark){.bg{fill:#1a1a19;} .title{fill:#f0efec;} .label{fill:#c3c2b7;} "
           ".grid{stroke:#2c2c2a;} .axis{stroke:#383835;} .dot{stroke:#1a1a19;} " + css_dark + "}"
           "</style>",
           f'<rect class="bg" width="{width}" height="{height}" rx="8"/>']
    out += _panel(0, "Throughput", "completed payments per second", by, "throughput_per_s", levels, mark_peak=True)
    out += _panel(PANEL_W + GAP, "p99 latency", "milliseconds, client-side", by, "p99_ms", levels)
    # Legend, one row under both panels.
    x = PAD_L
    y = PANEL_H + 20
    for s in scenarios:
        out.append(f'<rect class="key s-{s}" x="{x}" y="{y - 9}" width="10" height="10" rx="2"/>')
        out.append(f'<text class="label" x="{x + 16}" y="{y}">{escape(LABELS[s])}</text>')
        x += 16 + 7.2 * len(LABELS[s]) + 24
    if subtitle:
        out.append(f'<text class="muted" x="{width - 16}" y="{y}" text-anchor="end">{escape(subtitle)}</text>')
    out.append("</svg>")
    return "\n".join(out) + "\n"


def write(rows: list[dict], path: Path, subtitle: str = "") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(render(rows, subtitle))
