#!/usr/bin/env python3
"""
bench1 combined stacked bar chart.
3 modes side-by-side at each compression factor.
Stacked: t_route (bottom, dark) + t_drain (top, contrasting) = t_total.
Abbreviated mode labels: ED, PL, Redis.
Designed for IEEE 2-column spanning figure.
"""
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.transforms as mtransforms
import numpy as np
from matplotlib.patches import Patch

# IEEE compliance: avoid Type 3 fonts, use Liberation Sans (Arial-compatible)
matplotlib.rcParams['pdf.fonttype'] = 42       # TrueType embedding
matplotlib.rcParams['ps.fonttype'] = 42
matplotlib.rcParams['font.family'] = 'sans-serif'
matplotlib.rcParams['font.sans-serif'] = ['Liberation Sans']
matplotlib.rcParams['mathtext.fontset'] = 'custom'
matplotlib.rcParams['mathtext.rm'] = 'Liberation Sans'
matplotlib.rcParams['mathtext.it'] = 'Liberation Sans:italic'
matplotlib.rcParams['mathtext.bf'] = 'Liberation Sans:bold'

# --- Data (seconds) ---
cf_labels = ['1x', '5x', '10x', '50x', '100x', '500x', '1000x']

route_event = [3595.400, 719.080, 359.541, 71.909, 35.955, 7.193, 3.598]
route_poll  = [3599.983, 719.982, 359.980, 71.980, 44.768, 40.268, 40.256]
route_redis = [3595.444, 719.126, 359.590, 71.967, 49.905, 35.293, 32.827]

total_event = [5845.564, 1162.122, 581.565, 121.917, 64.962, 12.196, 7.606]
total_poll  = [5843.177, 1169.023, 585.004, 122.989, 68.775, 44.270, 41.258]
total_redis = [5806.685, 1163.582, 581.822, 117.016, 67.929, 39.301, 38.841]

drain_event = [t - r for t, r in zip(total_event, route_event)]
drain_poll  = [t - r for t, r in zip(total_poll, route_poll)]
drain_redis = [t - r for t, r in zip(total_redis, route_redis)]

# --- Colors: two distinct dark colors ---
c_route = '#1F3864'   # dark navy — t_route
c_drain = '#BF5700'   # dark burnt orange — t_drain

# --- Plot ---
fig, ax = plt.subplots(figsize=(20, 4.5))

x = np.arange(len(cf_labels)) * 3.2   # wider group spacing
width = 0.46
gap = 0.42

x_event = x - width - gap
x_poll  = x
x_redis = x + width + gap

# Stacked bars with ±1% error bars on t_total
err_pct = 0.01
for x_pos, route, drain, total in [
    (x_event, route_event, drain_event, total_event),
    (x_poll,  route_poll,  drain_poll,  total_poll),
    (x_redis, route_redis, drain_redis, total_redis),
]:
    err = [t * err_pct for t in total]
    ax.bar(x_pos, route, width, color=c_route)
    ax.bar(x_pos, drain, width, bottom=route, color=c_drain,
           yerr=err, error_kw=dict(ecolor='black', capsize=3, capthick=0.8,
                                   elinewidth=0.8))

# Log scale
ax.set_yscale('log')
ax.set_ylim(1, 15000)

# --- Two-level x-axis: abbreviated mode names + CF labels ---
ax.set_xticks(x)
ax.set_xticklabels(cf_labels, fontsize=16)
ax.tick_params(axis='x', which='major', pad=26)

trans = mtransforms.blended_transform_factory(ax.transData, ax.transAxes)
for i in range(len(cf_labels)):
    ax.text(x_event[i], -0.02, 'ED', ha='center', va='top', fontsize=13.8,
            fontweight='semibold', transform=trans, clip_on=False)
    ax.text(x_poll[i], -0.02, 'PL', ha='center', va='top', fontsize=13.8,
            fontweight='semibold', transform=trans, clip_on=False)
    ax.text(x_redis[i], -0.02, 'Redis', ha='center', va='top', fontsize=13.8,
            fontweight='semibold', transform=trans, clip_on=False)

# Axis labels
ax.set_xlabel('Compression Factor $C$', fontsize=17)
ax.set_ylabel('Elapsed Time [s]', fontsize=17)
ax.tick_params(axis='y', labelsize=14)

# Legend — time segments + abbreviation definitions + Polling note
legend_elements = [
    Patch(facecolor=c_route,
          label='$t_{\\mathrm{route}}$: schedule dispatch + route search'),
    Patch(facecolor=c_drain,
          label='$t_{\\mathrm{drain}}$: post-dispatch flight completion'
                ' ($t_{\\mathrm{total}} - t_{\\mathrm{route}}$)'),
    Patch(facecolor='none', edgecolor='none',
          label='ED: In-memory Event-Driven'),
    Patch(facecolor='none', edgecolor='none',
          label='PL: In-memory Polling'
                ' ($t_{\\mathrm{loop}} = t_{\\mathrm{route}}$)'),
    Patch(facecolor='none', edgecolor='none',
          label='Redis: Proposed inter-process coordination'),
]
ax.legend(handles=legend_elements, loc='upper right', fontsize=14, ncol=1,
          handlelength=1.4, handleheight=1.0, framealpha=0.9)

# Grid (major only)
ax.grid(axis='y', alpha=0.3, which='major')
ax.set_axisbelow(True)

plt.tight_layout()

out = '/home/kengo/UAVSimulator/tex/ICCT-Pacific/fig/fig1/bench1_scalability.pdf'
fig.savefig(out, bbox_inches='tight', dpi=300)
print(f'Saved: {out}')
plt.close()
