#!/usr/bin/env python3
"""
リンク 157→176 の負荷率遷移比較（λ=2.5）
load_rate=0 を 0.1 に置換して対数スケールでの急落を防ぐ。
"""
import os
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import matplotlib.font_manager as fm
import matplotlib.ticker as ticker
import numpy as np
import pandas as pd

# --- スタイル ---
plt.rcParams['font.family'] = 'sans-serif'
plt.rcParams['font.sans-serif'] = ['IPAexGothic', 'DejaVu Sans']
plt.rcParams['axes.unicode_minus'] = False
matplotlib.rcParams['pdf.fonttype'] = 42
matplotlib.rcParams['ps.fonttype'] = 42
plt.rcParams['agg.path.chunksize'] = 10000

FONT_SIZE_LABEL  = 34
FONT_SIZE_TICK   = 29
FONT_SIZE_LEGEND = 29
LINE_WIDTH       = 3.0
COLORS = ['#3498db', '#e74c3c', '#2ecc71']

BASE = '/home/kengo/UAVSimulator/src/result/12NS'
FROM_NODE = 157
TO_NODE = 176
BIN_S = 300.0
ZERO_FLOOR = 1.0  # 0 を置き換える値 (10^0 = 縦軸下限)

METHODS = [
    ('Dijkstra',  'Dijkstra',     7),
    ('PS',        'PS',           8),
    ('PG-EPS',    'Bisectional',  9),
]

OUTPUT = '/home/kengo/UAVSimulator/output/λ=2.5/link_load_comparison_157_176_log_λ=2.5'


def load_link_load(sim_num, dir_name):
    csv_path = f'{BASE}/sim_{sim_num}/large_scale/{dir_name}/link_status/link_status.csv'
    if not os.path.exists(csv_path):
        print(f'  警告: {csv_path} が見つかりません')
        return None

    df = pd.read_csv(csv_path)
    link_df = df[(df['link_from'] == FROM_NODE) & (df['link_to'] == TO_NODE)].copy()
    if link_df.empty:
        print(f'  警告: リンク {FROM_NODE}→{TO_NODE} のデータなし (sim_{sim_num})')
        return None

    link_df = link_df.sort_values('timestamp').reset_index(drop=True)
    t_max = float(df['timestamp'].max())

    bin_ts = np.arange(0.0, t_max, BIN_S)
    if len(bin_ts) == 0 or bin_ts[-1] < t_max:
        bin_ts = np.append(bin_ts, t_max)

    ts = link_df['timestamp'].values
    lr = link_df['load_rate'].values

    idxs = np.searchsorted(ts, bin_ts, side='right') - 1
    load_rates = np.where(idxs >= 0, lr[idxs], 0.0)

    # 0 を ZERO_FLOOR に置換（対数スケール用）
    load_rates = np.where(load_rates <= 0, ZERO_FLOOR, load_rates)

    return pd.DataFrame({'timestamp': bin_ts, 'load_rate': load_rates})


# --- データ読み込み ---
print('データ読み込み中...')
all_data = []
for name, dir_name, sim_num in METHODS:
    df = load_link_load(sim_num, dir_name)
    if df is not None:
        print(f'  {name} (sim_{sim_num}): {len(df)} 集計点')
    all_data.append((name, df))

# --- プロット ---
print('グラフ生成中...')
fig, ax = plt.subplots(figsize=(14, 8))

for spine in ax.spines.values():
    spine.set_visible(True)
    spine.set_color('black')
    spine.set_linewidth(1.0)

for idx, (name, df) in enumerate(all_data):
    if df is None:
        continue
    ax.plot(df['timestamp'], df['load_rate'],
            label=name, linewidth=LINE_WIDTH, color=COLORS[idx],
            marker='o', markersize=4)

ax.axhline(y=100, color='red', linestyle='--', linewidth=2.0,
           label='容量上限 (100%)', alpha=0.8)

# X軸
ax.set_xlabel('シミュレーション時間 [s]', fontsize=FONT_SIZE_LABEL, fontweight='bold')
ax.set_xlim(0, 36000)
ax.set_xticks(np.arange(0, 36001, 6000))
ax.tick_params(axis='x', labelsize=FONT_SIZE_TICK, direction='in')

# Y軸（対数）
ax.set_yscale('log')
ax.set_ylim(1, 1e6)
ax.yaxis.set_major_locator(ticker.LogLocator(base=10.0, subs=(1.0,), numticks=20))
ax.yaxis.set_minor_locator(
    ticker.LogLocator(base=10.0, subs=np.arange(2, 10) * 0.1, numticks=100))
ax.yaxis.set_minor_formatter(ticker.NullFormatter())
ax.set_ylabel('リンク負荷率 [%]',
              fontsize=FONT_SIZE_LABEL, fontweight='bold')
ax.tick_params(axis='y', labelsize=FONT_SIZE_TICK, direction='in')

ax.grid(True, alpha=0.3, linestyle='--', color='black')
ax.set_axisbelow(True)

legend = ax.legend(loc='upper left', framealpha=1.0,
                   fontsize=int(FONT_SIZE_LEGEND * 0.88), edgecolor='black')
for text in legend.get_texts():
    text.set_color('black')

plt.tight_layout()
os.makedirs(os.path.dirname(OUTPUT), exist_ok=True)
fig.savefig(f'{OUTPUT}.png', dpi=300, bbox_inches='tight')
fig.savefig(f'{OUTPUT}.pdf', bbox_inches='tight')
print(f'保存: {OUTPUT}.pdf')
plt.close()
