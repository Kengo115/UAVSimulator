#!/usr/bin/env python3
"""Compute mean and SD of routeElapsedMs and totalElapsedMs per mode/CF from individual trial files."""
import os, csv, math

BASE = '/home/kengo/UAVSimulator/src/bench'

MODES = [
    ('MemoryEventDriven', 'Mem_event'),
    ('MemoryPolling',     'Mem_poll'),
    ('Redis',             'Redis'),
]

CFS = [1, 5, 10, 50, 100, 500, 1000]

def read_trial(path, cf):
    """Read a bench1_result.csv and return (routeElapsedMs, totalElapsedMs) for given CF."""
    if not os.path.exists(path):
        return None
    with open(path) as f:
        reader = csv.DictReader(f)
        for row in reader:
            if int(float(row['compressionFactor'])) == cf:
                return float(row['routeElapsedMs']), float(row['totalElapsedMs'])
    return None

def mean_sd(vals):
    n = len(vals)
    if n < 2:
        return (vals[0] if n == 1 else 0), 0, n
    m = sum(vals) / n
    var = sum((v - m) ** 2 for v in vals) / (n - 1)
    return m, math.sqrt(var), n

results = []

for mode_name, mode_dir in MODES:
    for cf in CFS:
        route_vals = []
        total_vals = []

        # Batch 2 (top-level)
        for trial in range(1, 6):
            path = f'{BASE}/{mode_dir}/{trial}/bench1_result.csv'
            # For C=1, some trials may not exist
            result = read_trial(path, cf)
            if result:
                route_vals.append(result[0])
                total_vals.append(result[1])

        # Also try per-CF subdirectory pattern
        if not route_vals:
            for trial in range(1, 6):
                path = f'{BASE}/{mode_dir}/{trial}/c{cf}/bench1_result.csv'
                result = read_trial(path, cf)
                if result:
                    route_vals.append(result[0])
                    total_vals.append(result[1])

        # Batch 1 (1回目)
        for trial in range(1, 6):
            path = f'{BASE}/1回目/{mode_dir}/{trial}/bench1_result.csv'
            result = read_trial(path, cf)
            if result:
                route_vals.append(result[0])
                total_vals.append(result[1])

        # Also try per-CF subdirectory
        if len(route_vals) <= 5:  # Only batch2 found so far
            for trial in range(1, 6):
                path = f'{BASE}/1回目/{mode_dir}/{trial}/c{cf}/bench1_result.csv'
                result = read_trial(path, cf)
                if result:
                    route_vals.append(result[0])
                    total_vals.append(result[1])

        if route_vals:
            r_mean, r_sd, n = mean_sd(route_vals)
            t_mean, t_sd, _ = mean_sd(total_vals)
            results.append((mode_name, cf, n, r_mean, r_sd, t_mean, t_sd))

# Print table
print(f'{"Mode":<22} {"C":>5} {"N":>3} {"route_mean":>12} {"route_sd":>10} {"total_mean":>12} {"total_sd":>10}')
print('-' * 80)
for mode, cf, n, rm, rsd, tm, tsd in results:
    print(f'{mode:<22} {cf:>5} {n:>3} {rm:>12.0f} {rsd:>10.0f} {tm:>12.0f} {tsd:>10.0f}')

# Write CSV
out_path = f'{BASE}/bench1_sd_all.csv'
with open(out_path, 'w', newline='') as f:
    w = csv.writer(f)
    w.writerow(['mode', 'compressionFactor', 'n_trials', 'route_mean', 'route_sd', 'total_mean', 'total_sd'])
    for mode, cf, n, rm, rsd, tm, tsd in results:
        w.writerow([mode, cf, n, f'{rm:.1f}', f'{rsd:.1f}', f'{tm:.1f}', f'{tsd:.1f}'])
print(f'\nSaved: {out_path}')
