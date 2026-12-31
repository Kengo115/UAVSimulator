#!/usr/bin/env python3
"""
Scalability benchmark bar chart generator.

Reads bench1_result.csv from 3 simulation directories and generates
one bar chart per communication mode, comparing theoretical vs measured
elapsed time at each compression factor.

Usage:
    python scripts/plot_bench1_scalability.py

Output:
    output/bench1_memory_event.{png,pdf}
    output/bench1_redis.{png,pdf}
    output/bench1_memory_polling.{png,pdf}
"""

import os
import sys

import matplotlib.pyplot as plt
import matplotlib.font_manager as fm
import numpy as np
import pandas as pd


# =============================================================================
# Style
# =============================================================================
def setup_style():
    plt.rcParams['text.color'] = 'black'
    plt.rcParams['axes.labelcolor'] = 'black'
    plt.rcParams['xtick.color'] = 'black'
    plt.rcParams['ytick.color'] = 'black'
    plt.rcParams['axes.edgecolor'] = 'black'
    plt.rcParams['xtick.direction'] = 'in'
    plt.rcParams['ytick.direction'] = 'in'

    target_fonts = [
        'IPAexGothic', 'IPAGothic', 'Noto Sans CJK JP', 'Noto Sans JP',
        'Hiragino Maru Gothic Pro', 'Hiragino Kaku Gothic ProN',
        'Yu Gothic', 'MS Gothic', 'Meiryo', 'DejaVu Sans'
    ]
    available_fonts = set(f.name for f in fm.fontManager.ttflist)
    for font_name in target_fonts:
        if font_name in available_fonts:
            plt.rcParams['font.family'] = 'sans-serif'
            plt.rcParams['font.sans-serif'] = [font_name] + plt.rcParams['font.sans-serif']
            break
    plt.rcParams['axes.unicode_minus'] = False


setup_style()

FONT_SIZE_LABEL = 56
FONT_SIZE_TICK = 44
FONT_SIZE_LEGEND = 40
FONT_SIZE_ANNOTATION = 32

COLOR_THEORETICAL = '#3498db'
COLOR_MEASURED = '#e74c3c'


# =============================================================================
# Data
# =============================================================================
# CSV paths and display names
MODES = [
    {
        'csv': 'src/result/sim_3/bench1_result.csv',
        'display_name': 'MemoryEventDriven',
        'output_base': 'bench1_memory_event',
    },
    {
        'csv': 'src/result/sim_1/bench1_result.csv',
        'display_name': 'Redis (Event-Driven)',
        'output_base': 'bench1_redis',
    },
    {
        'csv': 'src/result/sim_2/bench1_result.csv',
        'display_name': 'MemoryPolling',
        'output_base': 'bench1_memory_polling',
    },
]


def load_bench1(csv_path: str) -> pd.DataFrame:
    df = pd.read_csv(csv_path)
    df = df.sort_values('compressionFactor').reset_index(drop=True)
    return df


# =============================================================================
# Plot
# =============================================================================
def plot_scalability(df: pd.DataFrame, display_name: str, output_base: str,
                     output_dir: str = 'output'):
    cfs = df['compressionFactor'].values
    theoretical = df['theoreticalMs'].values
    measured = df['totalElapsedMs'].values

    x = np.arange(len(cfs))
    bar_width = 0.35

    fig, ax = plt.subplots(figsize=(20, 14))

    for spine in ax.spines.values():
        spine.set_visible(True)
        spine.set_color('black')
        spine.set_linewidth(1.0)

    bars_theo = ax.bar(x - bar_width / 2, theoretical, bar_width,
                       label='Theoretical', color=COLOR_THEORETICAL, alpha=0.85,
                       edgecolor='black', linewidth=0.5)
    bars_meas = ax.bar(x + bar_width / 2, measured, bar_width,
                       label='Measured', color=COLOR_MEASURED, alpha=0.85,
                       edgecolor='black', linewidth=0.5)

    # Annotate ratio where measured > theoretical * 1.05
    for i, (t, m) in enumerate(zip(theoretical, measured)):
        if m > t * 1.05:
            ratio = m / t
            ax.annotate(f'{ratio:.1f}x',
                        xy=(x[i] + bar_width / 2, m),
                        xytext=(0, 8), textcoords='offset points',
                        ha='center', va='bottom',
                        fontsize=FONT_SIZE_ANNOTATION, fontweight='bold',
                        color=COLOR_MEASURED)

    ax.set_xlabel('Compression Factor', fontsize=FONT_SIZE_LABEL,
                  fontweight='bold', color='black')
    ax.set_ylabel('Elapsed Time [ms]', fontsize=FONT_SIZE_LABEL,
                  fontweight='bold', color='black')
    ax.set_xticks(x)
    ax.set_xticklabels([f'{c}x' for c in cfs], fontsize=FONT_SIZE_TICK)
    ax.tick_params(axis='y', labelsize=FONT_SIZE_TICK, direction='in')
    ax.tick_params(axis='x', labelsize=FONT_SIZE_TICK, direction='in')

    # Log scale for y-axis to handle large range (720,000 ms to 3,600 ms)
    ax.set_yscale('log')
    ax.set_ylim(bottom=1000, top=1_000_000)

    ax.grid(True, alpha=0.3, linestyle='--', color='black', which='major')
    ax.set_axisbelow(True)

    legend = ax.legend(loc='upper right', framealpha=1.0,
                       fontsize=FONT_SIZE_LEGEND, edgecolor='black')
    for text in legend.get_texts():
        text.set_color('black')

    plt.tight_layout()

    os.makedirs(output_dir, exist_ok=True)

    png_path = os.path.join(output_dir, f'{output_base}.png')
    plt.savefig(png_path, dpi=300, bbox_inches='tight')
    print(f"  Saved: {png_path}")

    pdf_path = os.path.join(output_dir, f'{output_base}.pdf')
    plt.savefig(pdf_path, bbox_inches='tight')
    print(f"  Saved: {pdf_path}")

    plt.close()


# =============================================================================
# Main
# =============================================================================
def main():
    print("=" * 60)
    print("  Scalability Benchmark Bar Charts")
    print("=" * 60)

    for mode in MODES:
        csv_path = mode['csv']
        if not os.path.exists(csv_path):
            print(f"  WARNING: {csv_path} not found, skipping {mode['display_name']}")
            continue

        print(f"\n  Processing: {mode['display_name']}")
        df = load_bench1(csv_path)
        print(f"    Rows: {len(df)}, CFs: {df['compressionFactor'].tolist()}")

        plot_scalability(df, mode['display_name'], mode['output_base'])

    print("\n" + "=" * 60)
    print("  Done")
    print("=" * 60)


if __name__ == "__main__":
    main()
