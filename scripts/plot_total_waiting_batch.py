#!/usr/bin/env python3
"""
待機UAV数 時系列比較グラフ（非対話版）
λ=1.5, 2.0, 2.5 の3枚を一括生成。
plot_total_waiting_comparison.py の関数を再利用。
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))

import matplotlib
matplotlib.use('Agg')

from plot_total_waiting_comparison import load_total_waiting, plot_comparison

BASE = '/home/kengo/UAVSimulator/src/result/12NS'
OUTPUT_BASE = '/home/kengo/UAVSimulator/output'

LAMBDAS = [
    (1.5, [('Dijkstra', 'Dijkstra', 1), ('PS', 'PS', 2), ('PG-EPS', 'Bisectional', 3)]),
    (2.0, [('Dijkstra', 'Dijkstra', 4), ('PS', 'PS', 5), ('PG-EPS', 'Bisectional', 6)]),
    (2.5, [('Dijkstra', 'Dijkstra', 7), ('PS', 'PS', 8), ('PG-EPS', 'Bisectional', 9)]),
]

BIN_S = 300.0

for lam, methods in LAMBDAS:
    print(f'\n=== λ={lam} ===')
    out_dir = f'{OUTPUT_BASE}/λ={lam}'
    os.makedirs(out_dir, exist_ok=True)
    output_file = f'{out_dir}/total_waiting_comparison_log.png'

    all_data = []
    for name, dir_name, sim_num in methods:
        result_dir = f'{BASE}/sim_{sim_num}/large_scale/{dir_name}'
        df, csv_path = load_total_waiting(result_dir, BIN_S)
        if df is None:
            print(f'  警告: {csv_path} が見つかりません')
        else:
            print(f'  {name} (sim_{sim_num}): {len(df)} 集計点')
        all_data.append((name, df))

    plot_comparison(all_data, log_scale=True,
                    x_max=36000, x_interval=6000,
                    y_min=1, y_max=10000,
                    y_interval=None,
                    output_file=output_file, bin_s=BIN_S)

print('\n完了')
