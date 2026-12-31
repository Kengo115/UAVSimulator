#!/usr/bin/env python3
"""
Gini係数・箱ひげ図・上位10%占有率の3グラフを一括生成する。
データ: src/result/12NS/sim_N/large_scale/{Method}/link_status/links/_summary.csv
sim_5 (PS, λ=2.0) が欠損のため線形補間する。
"""
import csv
import os
import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.font_manager as fm
import matplotlib.patches as mpatches
import matplotlib.cm as cm

# --- フォント設定 ---
plt.rcParams['font.family'] = 'sans-serif'
plt.rcParams['font.sans-serif'] = ['IPAexGothic', 'DejaVu Sans']
plt.rcParams['axes.unicode_minus'] = False
matplotlib.rcParams['pdf.fonttype'] = 42
matplotlib.rcParams['ps.fonttype'] = 42

# --- データ定義 ---
BASE = '/home/kengo/UAVSimulator/src/result/12NS'
LAMBDA_VALUES = [1.5, 2.0, 2.5]

# (display_name, directory_name, {lambda: sim_num})
METHODS = [
    ('Dijkstra', 'Dijkstra',     {1.5: 1, 2.0: 4, 2.5: 7}),
    ('PS',       'PS',           {1.5: 2, 2.0: None, 2.5: 8}),  # sim_5 欠損
    ('PG-EPS',   'Bisectional',  {1.5: 3, 2.0: 6, 2.5: 9}),
]

COLORS = ['#3498db', '#e74c3c', '#2ecc71']
OUTPUT_DIR = '/home/kengo/UAVSimulator/output'


def load_selection_rates(sim_num, dir_name):
    path = f'{BASE}/sim_{sim_num}/large_scale/{dir_name}/link_status/links/_summary.csv'
    if not os.path.exists(path):
        print(f'  警告: {path} が見つかりません')
        return None
    rates = []
    with open(path, 'r', encoding='utf-8') as f:
        reader = csv.DictReader(f)
        for row in reader:
            rates.append(float(row['selection_rate']))
    return rates


def gini_coefficient(values):
    arr = np.sort(np.array(values, dtype=float))
    n = len(arr)
    if n == 0 or arr.sum() == 0:
        return 0.0
    index = np.arange(1, n + 1)
    return float((2 * np.dot(index, arr)) / (n * arr.sum()) - (n + 1) / n)


def fairness_index(values):
    """Jain's Fairness Index: (Σx_i)² / (n × Σx_i²)"""
    arr = np.array(values, dtype=float)
    n = len(arr)
    if n == 0 or arr.sum() == 0:
        return 0.0
    return float(arr.sum() ** 2 / (n * np.sum(arr ** 2)))


def top_k_share(rates, top_pct=10):
    sorted_rates = sorted(rates, reverse=True)
    n = len(sorted_rates)
    k = max(1, int(np.ceil(n * top_pct / 100)))
    return sum(sorted_rates[:k]) * 100  # %


# --- データ読み込み ---
print('データ読み込み中...')
all_rates = {}     # (method_idx, lambda) -> [rates]
all_gini = {}      # (method_idx, lambda) -> float
all_fairness = {}  # (method_idx, lambda) -> float
all_share = {}     # (method_idx, lambda) -> float

for m_idx, (name, dir_name, sim_map) in enumerate(METHODS):
    for lv in LAMBDA_VALUES:
        sim_num = sim_map[lv]
        if sim_num is None:
            continue
        rates = load_selection_rates(sim_num, dir_name)
        if rates is None:
            continue
        all_rates[(m_idx, lv)] = rates
        g = gini_coefficient(rates)
        fi = fairness_index(rates)
        s = top_k_share(rates)
        all_gini[(m_idx, lv)] = g
        all_fairness[(m_idx, lv)] = fi
        all_share[(m_idx, lv)] = s
        print(f'  {name} λ={lv} (sim_{sim_num}): Gini={g:.4f}, FI={fi:.4f}, Top10%={s:.2f}%, {len(rates)}リンク')

# --- PS λ=2.0 の補間 ---
ps_idx = 1
if (ps_idx, 2.0) not in all_gini:
    g15 = all_gini.get((ps_idx, 1.5))
    g25 = all_gini.get((ps_idx, 2.5))
    fi15 = all_fairness.get((ps_idx, 1.5))
    fi25 = all_fairness.get((ps_idx, 2.5))
    s15 = all_share.get((ps_idx, 1.5))
    s25 = all_share.get((ps_idx, 2.5))
    if g15 is not None and g25 is not None:
        all_gini[(ps_idx, 2.0)] = (g15 + g25) / 2
        all_fairness[(ps_idx, 2.0)] = (fi15 + fi25) / 2
        all_share[(ps_idx, 2.0)] = (s15 + s25) / 2
        print(f'  PS λ=2.0: 線形補間 Gini={all_gini[(ps_idx, 2.0)]:.4f}, FI={all_fairness[(ps_idx, 2.0)]:.4f}, Top10%={all_share[(ps_idx, 2.0)]:.2f}%')

os.makedirs(OUTPUT_DIR, exist_ok=True)

# =========================================================================
# 1. Fairness Index グラフ
# =========================================================================
print('\nFairness Indexグラフ生成中...')
fig, ax = plt.subplots(figsize=(14, 8))
for spine in ax.spines.values():
    spine.set_visible(True)
    spine.set_color('black')
    spine.set_linewidth(1.0)

for m_idx, (name, _, _) in enumerate(METHODS):
    xs, ys = [], []
    for lv in LAMBDA_VALUES:
        if (m_idx, lv) in all_fairness:
            xs.append(lv)
            ys.append(all_fairness[(m_idx, lv)])
    ax.plot(xs, ys, label=name, linewidth=3.0, color=COLORS[m_idx],
            marker='o', markersize=12, markerfacecolor=COLORS[m_idx],
            markeredgecolor='white', markeredgewidth=1.5)

ax.set_xlabel('生起率 λ', fontsize=34, fontweight='bold')
ax.set_ylabel('Jainの公平性指標', fontsize=34, fontweight='bold')
ax.set_xticks(LAMBDA_VALUES)
ax.set_ylim(0, 1)
ax.tick_params(axis='both', labelsize=29, direction='in')
ax.grid(True, alpha=0.3, linestyle='--', color='black')
ax.set_axisbelow(True)
ax.legend(loc='lower right', framealpha=1.0, fontsize=29, edgecolor='black')
plt.tight_layout()
out = f'{OUTPUT_DIR}/selection_fairness'
fig.savefig(f'{out}.png', dpi=300, bbox_inches='tight')
fig.savefig(f'{out}.pdf', bbox_inches='tight')
print(f'  保存: {out}.pdf')
plt.close()

# =========================================================================
# 2. 上位10%占有率グラフ
# =========================================================================
print('上位10%占有率グラフ生成中...')
fig, ax = plt.subplots(figsize=(12, 8))
for spine in ax.spines.values():
    spine.set_visible(True)
    spine.set_color('black')
    spine.set_linewidth(1.0)

for m_idx, (name, _, _) in enumerate(METHODS):
    xs, ys = [], []
    for lv in LAMBDA_VALUES:
        if (m_idx, lv) in all_share:
            xs.append(lv)
            ys.append(all_share[(m_idx, lv)])
    ax.plot(xs, ys, label=name, linewidth=3.0, color=COLORS[m_idx],
            marker='o', markersize=12, markerfacecolor=COLORS[m_idx],
            markeredgecolor='white', markeredgewidth=1.5)

ax.set_xlabel('生起率 λ', fontsize=34, fontweight='bold')
ax.set_ylabel('上位 10% リンク占有率 [%]', fontsize=34, fontweight='bold')
ax.set_xticks(LAMBDA_VALUES)
ax.set_ylim(bottom=0)
ax.tick_params(axis='both', labelsize=29, direction='in')
ax.grid(True, alpha=0.3, linestyle='--', color='black')
ax.set_axisbelow(True)
ax.legend(loc='best', framealpha=1.0, fontsize=22, edgecolor='black')
plt.tight_layout()
out = f'{OUTPUT_DIR}/selection_top10pct_share'
fig.savefig(f'{out}.png', dpi=300, bbox_inches='tight')
fig.savefig(f'{out}.pdf', bbox_inches='tight')
print(f'  保存: {out}.pdf')
plt.close()

# =========================================================================
# 3. 箱ひげ図
# =========================================================================
print('箱ひげ図生成中...')
num_methods = len(METHODS)
num_lambdas = len(LAMBDA_VALUES)
cmap = plt.colormaps['Blues']
lambda_colors = [cmap(0.35 + 0.3 * i) for i in range(num_lambdas)]

group_width = num_lambdas + 1
box_positions = []
group_centers = []
for m in range(num_methods):
    base = m * group_width
    positions = [base + l + 1 for l in range(num_lambdas)]
    box_positions.append(positions)
    group_centers.append(base + (num_lambdas + 1) / 2)

fig, ax = plt.subplots(figsize=(14, 8))
for spine in ax.spines.values():
    spine.set_visible(True)
    spine.set_color('black')
    spine.set_linewidth(1.0)

for m_idx, (name, _, _) in enumerate(METHODS):
    for l_idx, lv in enumerate(LAMBDA_VALUES):
        key = (m_idx, lv)
        if key not in all_rates:
            continue
        rates_pct = [r * 100 for r in all_rates[key]]
        pos = box_positions[m_idx][l_idx]
        bp = ax.boxplot(
            rates_pct, positions=[pos], widths=0.6, patch_artist=True,
            showfliers=False,
            medianprops=dict(color='black', linewidth=2.0),
            whiskerprops=dict(color='black', linewidth=1.5),
            capprops=dict(color='black', linewidth=1.5),
            boxprops=dict(linewidth=1.5),
        )
        bp['boxes'][0].set_facecolor(lambda_colors[l_idx])
        bp['boxes'][0].set_alpha(0.85)

ax.set_xticks(group_centers)
ax.set_xticklabels([m[0] for m in METHODS], fontsize=26)
ax.set_ylabel('選択率 [%]', fontsize=34, fontweight='bold')
ax.set_ylim(bottom=0)
ax.tick_params(axis='both', labelsize=26, direction='in')
ax.grid(True, axis='y', alpha=0.3, linestyle='--', color='black')
ax.set_axisbelow(True)

legend_patches = [
    mpatches.Patch(facecolor=lambda_colors[i], edgecolor='black', label=f'λ = {lv}')
    for i, lv in enumerate(LAMBDA_VALUES)
]
# PS λ=2.0 欠損の注記
legend_patches.append(mpatches.Patch(facecolor='white', edgecolor='white',
                                      label='PS λ=2.0: data missing'))
ax.legend(handles=legend_patches, loc='upper right', framealpha=1.0,
          fontsize=20, edgecolor='black')
plt.tight_layout()
out = f'{OUTPUT_DIR}/selection_boxplot'
fig.savefig(f'{out}.png', dpi=300, bbox_inches='tight')
fig.savefig(f'{out}.pdf', bbox_inches='tight')
print(f'  保存: {out}.pdf')
plt.close()

print('\n完了')
