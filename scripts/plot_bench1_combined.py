#!/usr/bin/env python3
"""
bench1 line graphs: t_route and t_total as two separate PDF files.
3 modes per graph. Legend order: PL, ED, Redis (colors swapped for PL/ED).
X-axis: 9 compression factors (1 to 10000), log scale.
"""
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import numpy as np

# IEEE compliance: avoid Type 3 fonts
matplotlib.rcParams['pdf.fonttype'] = 42
matplotlib.rcParams['ps.fonttype'] = 42
matplotlib.rcParams['font.family'] = 'sans-serif'
matplotlib.rcParams['font.sans-serif'] = ['Liberation Sans']
matplotlib.rcParams['mathtext.fontset'] = 'custom'
matplotlib.rcParams['mathtext.rm'] = 'Liberation Sans'
matplotlib.rcParams['mathtext.it'] = 'Liberation Sans:italic'
matplotlib.rcParams['mathtext.bf'] = 'Liberation Sans:bold'

# --- Data from Table 1 (ms) ---
CF = [1, 5, 10, 50, 100, 500, 1000, 5000, 10000]

# t_route (ms)
route_ed    = [3595400, 719081, 359541, 71910, 35956, 7192, 3597, 724, 507]
route_pl    = [3595212, 719506, 359979, 72356, 35970, 25698, 25312, 24793, 23993]
route_redis = [3595405, 719086, 359546, 71915, 35962, 7210, 5848, 5741, 5738]

# t_total (ms)
total_ed    = [5813640, 1162328, 581865, 116618, 58763, 11994, 6399, 3723, 3500]
total_pl    = [5844435, 1172851, 593404, 126590, 60352, 28972, 27449, 25294, 23995]
total_redis = [5835700, 1118698, 574669, 116962, 58782, 21100, 18651, 16770, 16768]

OUT_BASE = '/home/kengo/UAVSimulator/tex/ICCT-Pacific/fig/fig1'

# (ylabel, output_path, [(label, color, marker, data), ...])
graphs = [
    ('Elapsed Time [ms]', f'{OUT_BASE}/bench1_t_route', [
        ('In-memory polling',      '#e74c3c', 's', route_pl),
        ('In-memory event-driven', '#3498db', 'o', route_ed),
        ('Redis',                  '#2ecc71', '^', route_redis),
    ]),
    ('Elapsed Time [ms]', f'{OUT_BASE}/bench1_t_total', [
        ('In-memory polling',      '#e74c3c', 's', total_pl),
        ('In-memory event-driven', '#3498db', 'o', total_ed),
        ('Redis',                  '#2ecc71', '^', total_redis),
    ]),
]

for ylabel, out_path, series_list in graphs:
    fig, ax = plt.subplots(figsize=(12, 7))

    for name, color, marker, vals in series_list:
        ax.plot(CF, vals, color=color, linewidth=2.5,
                marker=marker, markersize=8,
                markeredgecolor='white', markeredgewidth=1.2,
                label=name)

    ax.set_xscale('log')
    ax.set_yscale('log')
    ax.set_ylim(1e2, 1e7)
    ax.set_xlabel('Compression Factor $C$', fontsize=25, fontweight='bold')
    ax.set_ylabel(ylabel, fontsize=25, fontweight='bold')
    ax.set_xticks(CF)
    ax.set_xticklabels([str(c) for c in CF], fontsize=20)
    ax.tick_params(axis='y', labelsize=20)
    ax.tick_params(axis='x', which='minor', bottom=False)
    ax.grid(True, alpha=0.3, linestyle='--', color='black', which='major')
    ax.set_axisbelow(True)
    ax.legend(loc='upper right', fontsize=26, framealpha=0.95, edgecolor='black')

    for spine in ax.spines.values():
        spine.set_visible(True)
        spine.set_color('black')
        spine.set_linewidth(1.0)

    plt.tight_layout()
    fig.savefig(f'{out_path}.pdf', bbox_inches='tight', dpi=300)
    fig.savefig(f'{out_path}.png', bbox_inches='tight', dpi=300)
    print(f'Saved: {out_path}.pdf')
    plt.close()
