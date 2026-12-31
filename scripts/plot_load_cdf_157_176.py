#!/usr/bin/env python3
"""
最大負荷率 CDF 比較グラフ（λ=2.5, 非対話版）
plot_load_cdf_comparison.py の関数を再利用。
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))

import matplotlib
matplotlib.use('Agg')

# 既存モジュールの関数を流用
from plot_load_cdf_comparison import load_summary, plot_comparison

BASE = '/home/kengo/UAVSimulator/src/result/12NS'
METHODS = [
    ('Dijkstra',  'Dijkstra',    7),
    ('PS',        'PS',          8),
    ('PG-EPS',    'Bisectional', 9),
]
OUTPUT = '/home/kengo/UAVSimulator/output/λ=2.5/load_cdf_comparison.png'

print('データ読み込み中...')
all_data = []
for name, dir_name, sim_num in METHODS:
    path = f'{BASE}/sim_{sim_num}/large_scale/{dir_name}/link_status/links/_summary.csv'
    if not os.path.exists(path):
        print(f'  警告: {path} が見つかりません')
        all_data.append((name, []))
    else:
        loads = load_summary(path)
        print(f'  {name} (sim_{sim_num}): {len(loads)} リンク')
        all_data.append((name, loads))

print('グラフ生成中...')
plot_comparison(all_data, x_min=None, x_max=None, output_file=OUTPUT)
print('完了')
