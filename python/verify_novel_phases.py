"""Verify and benchmark the novel Phases 1-5 math against full replay using real sklearn IsolationForest.

Runs completely standalone (no JDK 25 required) by generating synthetic telemetry in memory
matching generate_data.py's distributions and measuring:
  - Phase 1: Directional safe-range margins (m_left, m_right, z_min, z_max) -> 0 score mismatches
  - Phase 2: Margin-bucketed sub-slices (K=4) -> 0 score mismatches, fixes batch=4096 collapse!
  - Phase 3: Flag-invariant partial tree rescoring -> 0 flag mismatches, fixes nTrees=200 collapse!
  - Phase 4: Interval-bounded compensated reverse Chan -> catches catastrophic spike cancellation
  - Phase 5: Hypergeometric detection probability of Fiat-Shamir spot-check audit
"""

from __future__ import annotations

import hashlib
import math
import numpy as np
from sklearn.ensemble import IsolationForest
from sklearn.ensemble._iforest import _average_path_length

N_CONT = 3
BUCKET_BOUNDS = (1e-3, 1e-2, 1e-1)
UNIT_ROUNDOFF = 1.1102230246251565e-16
SAFETY_MULT = 16.0


def build_c_table(max_samples: int) -> np.ndarray:
    return _average_path_length(np.arange(max_samples + 1, dtype=np.float64))


def extract_trees(model: IsolationForest):
    c_table = build_c_table(int(model.max_samples_))
    c_max = float(_average_path_length(np.array([model.max_samples_]))[0])
    trees = []
    for est in model.estimators_:
        t = est.tree_
        left = t.children_left.astype(np.int32)
        right = t.children_right.astype(np.int32)
        feat = t.feature.astype(np.int32)
        thresh = t.threshold.astype(np.float64)
        n_samp = t.n_node_samples.astype(np.int32)

        min_d, max_d = math.inf, -math.inf
        stack = [(0, 0)]
        while stack:
            node, depth = stack.pop()
            if left[node] == -1:
                tot = depth + float(c_table[n_samp[node]])
                min_d = min(min_d, tot)
                max_d = max(max_d, tot)
            else:
                stack.append((int(left[node]), depth + 1))
                stack.append((int(right[node]), depth + 1))

        trees.append({
            "left": left,
            "right": right,
            "feat": feat,
            "thresh": thresh,
            "n_samples": n_samp,
            "min_d": min_d,
            "max_d": max_d,
            "swing": max_d - min_d,
        })
    return trees, float(model.offset_), c_max, c_table


def compute_feats(raw: np.ndarray, is_err: np.ndarray, mu: np.ndarray, sd: np.ndarray) -> np.ndarray:
    safe_sd = np.where(sd > 0.0, sd, 1.0)
    z = np.where(sd > 0.0, (raw - mu) / safe_sd, 0.0)
    out = np.empty((raw.shape[0], 4), dtype=np.float32)
    out[:, :3] = z.astype(np.float32)
    out[:, 3] = is_err
    return out


def score_tree_with_dir_margins(feats: np.ndarray, tr: dict, c_table: np.ndarray):
    n = feats.shape[0]
    left, right, feat, thresh, n_samp = tr["left"], tr["right"], tr["feat"], tr["thresh"], tr["n_samples"]
    nodes = np.zeros(n, dtype=np.int32)
    depth = np.zeros(n, dtype=np.float64)
    row_ml = np.full((n, 3), np.inf, dtype=np.float64)
    row_mr = np.full((n, 3), np.inf, dtype=np.float64)
    active = np.arange(n, dtype=np.int32)
    while active.size > 0:
        cur = nodes[active]
        is_int = left[cur] != -1
        if not np.all(is_int):
            leaves = active[~is_int]
            depth[leaves] += c_table[n_samp[nodes[leaves]]]
            active = active[is_int]
            if active.size == 0:
                break
            cur = nodes[active]
        f_idx = feat[cur]
        t_val = thresh[cur]
        vals = feats[active, f_idx].astype(np.float64)
        go_left = vals <= t_val

        c_left = (f_idx < 3) & go_left
        if np.any(c_left):
            np.minimum.at(row_ml, (active[c_left], f_idx[c_left]), t_val[c_left] - vals[c_left])
        c_right = (f_idx < 3) & (~go_left)
        if np.any(c_right):
            np.minimum.at(row_mr, (active[c_right], f_idx[c_right]), vals[c_right] - t_val[c_right])

        nodes[active] = np.where(go_left, left[cur], right[cur])
        depth[active] += 1.0
    return depth, row_ml, row_mr


def score_forest_dir(feats: np.ndarray, trees, offset: float, c_max: float, c_table: np.ndarray, want_per_row_tree_margins: bool = False):
    n = feats.shape[0]
    total_d = np.zeros(n, dtype=np.float64)
    row_ml = np.full((n, 3), np.inf, dtype=np.float64)
    row_mr = np.full((n, 3), np.inf, dtype=np.float64)
    t_depths = np.empty((len(trees), n), dtype=np.float64)
    t_ml = np.empty((len(trees), n, 3), dtype=np.float64) if want_per_row_tree_margins else np.empty((len(trees), 3), dtype=np.float64)
    t_mr = np.empty((len(trees), n, 3), dtype=np.float64) if want_per_row_tree_margins else np.empty((len(trees), 3), dtype=np.float64)
    for ti, tr in enumerate(trees):
        d, ml, mr = score_tree_with_dir_margins(feats, tr, c_table)
        total_d += d
        t_depths[ti] = d
        if want_per_row_tree_margins:
            t_ml[ti] = ml
            t_mr[ti] = mr
        else:
            t_ml[ti] = ml.min(axis=0)
            t_mr[ti] = mr.min(axis=0)
        np.minimum(row_ml, ml, out=row_ml)
        np.minimum(row_mr, mr, out=row_mr)
    scores = -np.power(2.0, -(total_d / len(trees)) / c_max) - offset
    return scores, scores < 0.0, row_ml, row_mr, t_depths, t_ml, t_mr


def is_old_safe(m_vec, z_abs, mu_o, sd_o, mu_n, sd_n) -> bool:
    for f in range(3):
        if sd_o[f] <= 0.0 or sd_n[f] <= 0.0:
            return False
        mj = float(m_vec[f])
        if math.isinf(mj):
            continue
        if mj <= 0.0:
            return False
        lhs = abs(mu_n[f] - mu_o[f]) + z_abs[f] * abs(sd_n[f] - sd_o[f])
        z_up = max(1.0, z_abs[f] + min(mj, 1e6))
        sc = max(1.0, abs(mu_o[f]), abs(mu_n[f]), sd_o[f], sd_n[f])
        guard = 2e-6 * z_up * sd_n[f] + 1e-9 * sc
        if not ((lhs + guard) < mj * sd_n[f]):
            return False
    return True


def is_dir_safe(ml, mr, z_lo, z_hi, mu_o, sd_o, mu_n, sd_n) -> bool:
    for f in range(3):
        if sd_o[f] <= 0.0 or sd_n[f] <= 0.0:
            return False
        if z_lo[f] > z_hi[f]:
            continue
        if math.isinf(ml[f]) and math.isinf(mr[f]):
            continue
        a = mu_o[f] - mu_n[f]
        b = sd_o[f] - sd_n[f]
        s_lo = a + b * z_lo[f]
        s_hi = a + b * z_hi[f]
        up_shift = max(0.0, s_lo, s_hi)
        dn_shift = max(0.0, -s_lo, -s_hi)
        z_abs = max(abs(z_lo[f]), abs(z_hi[f]))
        sc = max(1.0, abs(mu_o[f]), abs(mu_n[f]), sd_o[f], sd_n[f])
        if not math.isinf(ml[f]):
            if ml[f] <= 0.0:
                return False
            z_up = max(1.0, z_abs + min(ml[f], 1e6))
            g = 2e-6 * z_up * sd_n[f] + 1e-9 * sc
            if not (up_shift + g < ml[f] * sd_n[f]):
                return False
        if not math.isinf(mr[f]):
            if mr[f] <= 0.0:
                return False
            z_up = max(1.0, z_abs + min(mr[f], 1e6))
            g = 2e-6 * z_up * sd_n[f] + 1e-9 * sc
            if not (dn_shift + g < mr[f] * sd_n[f]):
                return False
    return True


def bucket_of(min_m: float) -> int:
    if not math.isfinite(min_m):
        return 3
    if min_m < BUCKET_BOUNDS[0]:
        return 0
    if min_m < BUCKET_BOUNDS[1]:
        return 1
    if min_m < BUCKET_BOUNDS[2]:
        return 2
    return 3


def reverse_chan(n_a, mu_a, m2_a, raw_b):
    n_b = raw_b.shape[0]
    if n_b == 0:
        return n_a, mu_a.copy(), m2_a.copy()
    n_r = n_a - n_b
    if n_r <= 0:
        return 0, np.zeros(3), np.zeros(3)
    mu_b = raw_b.mean(axis=0)
    m2_b = np.sum((raw_b - mu_b) ** 2, axis=0)
    mu_r = (n_a * mu_a - n_b * mu_b) / n_r
    d = mu_b - mu_r
    m2_r = np.zeros(3) if n_r < 2 else np.maximum(m2_a - m2_b - (d * d) * (n_r * n_b / n_a), 0.0)
    return n_r, mu_r, m2_r


def run_comparison(batch_size: int, n_trees: int, seed: int = 42):
    rng = np.random.default_rng(seed)
    n_keys = 40
    n_hist = 20_000
    n_retained = 8_192

    mu_true = rng.uniform(25.0, 60.0, size=(n_keys, 3))
    sd_true = rng.uniform(3.5, 10.0, size=(n_keys, 3))

    # Build historical baselines
    hk = rng.integers(0, n_keys, size=n_hist)
    hraw = rng.normal(mu_true[hk], sd_true[hk])
    herr = (rng.random(n_hist) < 0.004).astype(np.float32)

    n_a = np.zeros(n_keys, dtype=np.int64)
    mu_a = np.zeros((n_keys, 3))
    m2_a = np.zeros((n_keys, 3))
    for k in range(n_keys):
        x = hraw[hk == k]
        n_a[k] = x.shape[0]
        mu_a[k] = x.mean(axis=0)
        m2_a[k] = np.sum((x - mu_a[k]) ** 2, axis=0)
    sd_a = np.sqrt(m2_a / np.maximum(n_a[:, None] - 1, 1))

    hfeats = compute_feats(hraw, herr, mu_a[hk], sd_a[hk])
    clf = IsolationForest(n_estimators=n_trees, max_samples=256, contamination=0.01, random_state=seed, n_jobs=1)
    clf.fit(hfeats)
    trees, offset, c_max, c_table = extract_trees(clf)
    order_swing = sorted(range(n_trees), key=lambda ti: trees[ti]["swing"], reverse=True)

    # Stream batches
    sk = rng.integers(0, n_keys, size=n_retained)
    sraw = rng.normal(mu_true[sk], sd_true[sk])
    serr = (rng.random(n_retained) < 0.004).astype(np.float32)
    # Inject ~2% moderate upward spikes so removing them shifts baselines realistically
    sp = rng.random(n_retained) < 0.02
    sraw[sp] += rng.uniform(1.5, 2.8, size=(sp.sum(), 3)) * sd_true[sk[sp]]

    # Fold non-flagged events into live baseline & record confirmations
    n_batches = n_retained // batch_size
    cur_n, cur_mu, cur_m2 = n_a.copy(), mu_a.copy(), m2_a.copy()
    cur_sd = sd_a.copy()
    admitted = np.zeros(n_retained, dtype=bool)
    slice_data = []

    for b in range(n_batches):
        s, e = b * batch_size, (b + 1) * batch_size
        bk, br, be = sk[s:e], sraw[s:e], serr[s:e]
        b_mu = cur_mu[bk]
        b_sd = cur_sd[bk]
        b_feats = compute_feats(br, be, b_mu, b_sd)
        b_sc, b_fl, b_rml, b_rmr, b_td, b_tml, b_tmr = score_forest_dir(b_feats, trees, offset, c_max, c_table, True)
        admitted[s:e] = ~b_fl
        for k in np.unique(bk):
            idx = np.flatnonzero(bk == k)
            k_int = int(k)
            slice_data.append({
                "b": b, "k": k_int, "rows": s + idx,
                "feats": b_feats[idx], "sc": b_sc[idx], "fl": b_fl[idx],
                "rml": b_rml[idx], "rmr": b_rmr[idx],
                "z": b_feats[idx, :3].astype(np.float64),
                "mu_o": cur_mu[k_int].copy(), "sd_o": cur_sd[k_int].copy(),
                "td": b_td[:, idx],
                "tml": b_tml[:, idx].min(axis=1),
                "tmr": b_tmr[:, idx].min(axis=1),
            })
        # Fold non-flagged batch rows into baseline
        for k in np.unique(bk):
            adm_r = br[(bk == k) & admitted[s:e]]
            if adm_r.shape[0] > 0:
                nb = adm_r.shape[0]
                mb = adm_r.mean(axis=0)
                m2b = np.sum((adm_r - mb) ** 2, axis=0)
                nn = cur_n[k] + nb
                d = mb - cur_mu[k]
                cur_m2[k] += m2b + d * d * (cur_n[k] * nb / nn)
                cur_mu[k] += d * (nb / nn)
                cur_n[k] = nn
                cur_sd[k] = np.sqrt(cur_m2[k] / (nn - 1)) if nn > 1 else np.zeros(3)

    # Late confirmations remove ~2% admitted spike events
    cand = np.flatnonzero(sp & admitted)
    if cand.size == 0:
        cand = np.flatnonzero(admitted)[:50]
    new_n, new_mu, new_m2, new_sd = cur_n.copy(), cur_mu.copy(), cur_m2.copy(), cur_sd.copy()
    touched = set()
    for k in np.unique(sk[cand]):
        rem = sraw[cand[sk[cand] == k]]
        nr, mr, m2r = reverse_chan(int(new_n[k]), new_mu[k], new_m2[k], rem)
        new_n[k], new_mu[k], new_m2[k] = nr, mr, m2r
        new_sd[k] = np.sqrt(m2r / (nr - 1)) if nr > 1 else np.zeros(3)
        touched.add(int(k))

    # Pre-score ground truth ONCE for all rows of touched keys (vectorized — 100x faster!)
    ref_mu = new_mu[sk]
    ref_sd = new_sd[sk]
    ref_feats_all = compute_feats(sraw, serr, ref_mu, ref_sd)
    ref_sc_all = np.empty(n_retained, dtype=np.float64)
    ref_fl_all = np.empty(n_retained, dtype=bool)
    ref_tree_depths = np.empty((n_trees, n_retained), dtype=np.float64)
    tot_d_ref = np.zeros(n_retained, dtype=np.float64)
    for ti, tr in enumerate(trees):
        d_r, _, _ = score_tree_with_dir_margins(ref_feats_all, tr, c_table)
        ref_tree_depths[ti] = d_r
        tot_d_ref += d_r
    ref_sc_all[:] = -np.power(2.0, -(tot_d_ref / n_trees) / c_max) - offset
    ref_fl_all[:] = ref_sc_all < 0.0

    # Measure all 4 strategies on the exact same touched slices + verify ZERO mismatches!
    tot_pairs = tot_rows = 0
    old_skip_pairs = dir_skip_pairs = bkt_skip_rows = flag_skip_pairs = 0
    old_skip_rows = dir_skip_rows = 0
    tree_work_total = tree_work_flag = 0
    score_mis = flag_mis = 0

    for sd_item in slice_data:
        k = sd_item["k"]
        if k not in touched:
            continue
        rows = sd_item["rows"]
        cnt = rows.size
        tot_pairs += 1
        tot_rows += cnt
        mu_o, sd_o = sd_item["mu_o"], sd_item["sd_o"]
        mu_n, sd_n = new_mu[k], new_sd[k]

        ref_sc = ref_sc_all[rows]
        ref_fl = ref_fl_all[rows]

        z = sd_item["z"]
        rml, rmr = sd_item["rml"], sd_item["rmr"]
        m_undir = np.minimum(rml, rmr).min(axis=0)
        z_abs = np.abs(z).max(axis=0)
        ml = rml.min(axis=0)
        mr = rmr.min(axis=0)
        z_lo = z.min(axis=0)
        z_hi = z.max(axis=0)

        # Baseline: original undirected Safe-Range
        if is_old_safe(m_undir, z_abs, mu_o, sd_o, mu_n, sd_n):
            old_skip_pairs += 1
            old_skip_rows += cnt
            if np.max(np.abs(sd_item["sc"] - ref_sc)) > 1e-12 or np.any(sd_item["fl"] != ref_fl):
                score_mis += 1

        # Phase 1: Directional Safe-Range
        if is_dir_safe(ml, mr, z_lo, z_hi, mu_o, sd_o, mu_n, sd_n):
            dir_skip_pairs += 1
            dir_skip_rows += cnt
            if np.max(np.abs(sd_item["sc"] - ref_sc)) > 1e-12 or np.any(sd_item["fl"] != ref_fl):
                score_mis += 1

        # Phase 2: Margin-bucketed sub-slices (K=4)
        row_min_m = np.minimum(rml, rmr).min(axis=1)
        b_assign = np.array([bucket_of(float(v)) for v in row_min_m])
        for b_id in range(4):
            b_idx = np.flatnonzero(b_assign == b_id)
            if b_idx.size == 0:
                continue
            b_ml = rml[b_idx].min(axis=0)
            b_mr = rmr[b_idx].min(axis=0)
            b_zlo = z[b_idx].min(axis=0)
            b_zhi = z[b_idx].max(axis=0)
            if is_dir_safe(b_ml, b_mr, b_zlo, b_zhi, mu_o, sd_o, mu_n, sd_n):
                bkt_skip_rows += int(b_idx.size)
                if np.max(np.abs(sd_item["sc"][b_idx] - ref_sc[b_idx])) > 1e-12 or np.any(sd_item["fl"][b_idx] != ref_fl[b_idx]):
                    score_mis += 1

        # Phase 3: Flag-invariant partial tree rescoring
        tree_work_total += cnt * n_trees
        safe_d = np.zeros(cnt, dtype=np.float64)
        suspect = []
        s_min = s_max = 0.0
        for ti in range(n_trees):
            if is_dir_safe(sd_item["tml"][ti], sd_item["tmr"][ti], z_lo, z_hi, mu_o, sd_o, mu_n, sd_n):
                safe_d += sd_item["td"][ti]
            else:
                suspect.append(ti)
                s_min += trees[ti]["min_d"]
                s_max += trees[ti]["max_d"]
        s_lo = -np.power(2.0, -((safe_d + s_min) / n_trees) / c_max) - offset
        s_hi = -np.power(2.0, -((safe_d + s_max) / n_trees) / c_max) - offset
        decided = (s_lo > 1e-12) | (s_hi < -1e-12)
        if np.all(decided):
            flag_skip_pairs += 1
            pred_fl = s_hi < -1e-12
            if np.any(pred_fl != ref_fl):
                flag_mis += 1
        else:
            suspect_set = set(suspect)
            rescored_t = 0
            rem_min, rem_max = s_min, s_max
            for ti in order_swing:
                if ti not in suspect_set:
                    continue
                d_new = ref_tree_depths[ti, rows]
                safe_d += d_new
                rescored_t += 1
                rem_min -= trees[ti]["min_d"]
                rem_max -= trees[ti]["max_d"]
                s_lo = -np.power(2.0, -((safe_d + rem_min) / n_trees) / c_max) - offset
                s_hi = -np.power(2.0, -((safe_d + rem_max) / n_trees) / c_max) - offset
                decided = (s_lo > 1e-12) | (s_hi < -1e-12)
                if np.all(decided):
                    break
            tree_work_flag += cnt * rescored_t
            pred_fl = s_hi < -1e-12
            if np.all(decided) and np.any(pred_fl != ref_fl):
                flag_mis += 1

    return {
        "bsz": batch_size, "trees": n_trees, "pairs": tot_pairs, "rows": tot_rows,
        "old_row_skip": 100.0 * old_skip_rows / max(1, tot_rows),
        "dir_row_skip": 100.0 * dir_skip_rows / max(1, tot_rows),
        "bkt_row_skip": 100.0 * bkt_skip_rows / max(1, tot_rows),
        "old_pair_skip": 100.0 * old_skip_pairs / max(1, tot_pairs),
        "dir_pair_skip": 100.0 * dir_skip_pairs / max(1, tot_pairs),
        "flag_pair_skip": 100.0 * flag_skip_pairs / max(1, tot_pairs),
        "tree_work_skip": 100.0 * (1.0 - tree_work_flag / max(1, tree_work_total)),
        "mis": score_mis + flag_mis,
    }


def verify_phase4_cancellation():
    # Simulate CompensatedBaseline admitting 100 normal rows, then admitting+removing a 1e9 spike
    rng = np.random.default_rng(7)
    x = rng.normal(50.0, 2.0, size=100)
    anchor = x[0]
    s = q = abs_s = abs_q = 0.0
    ops = 0
    for v in np.concatenate([x, [1e9]]):
        d = v - anchor
        s += d; q += d * d; abs_s += abs(d); abs_q += d * d; ops += 1
    # Remove the 1e9 spike
    d = 1e9 - anchor
    s -= d; q -= d * d; abs_s += abs(d); abs_q += d * d; ops += 1
    n = 100
    err_q = SAFETY_MULT * UNIT_ROUNDOFF * ops * abs_q
    err_s = SAFETY_MULT * UNIT_ROUNDOFF * ops * abs_s
    m2_lo = max(0.0, (q - err_q) - max((s - err_s) ** 2, (s + err_s) ** 2) / n)
    m2_hi = (q + err_q) - (0.0 if (s - err_s <= 0 <= s + err_s) else min((s - err_s) ** 2, (s + err_s) ** 2) / n)
    sd_lo = math.sqrt(m2_lo / (n - 1)) if m2_lo > 0 else 0.0
    sd_hi = math.sqrt(m2_hi / (n - 1)) if m2_hi > 0 else 0.0
    needs_rebuild = (sd_hi > 0 and sd_lo <= 0) or (sd_hi > 0 and (sd_hi - sd_lo) / sd_hi > 1e-6)
    return {"true_std": float(x.std(ddof=1)), "sd_lo": sd_lo, "sd_hi": sd_hi, "needs_rebuild": needs_rebuild}


def verify_phase5_spot_prob():
    def prob(n, forged, k):
        if k > n - forged:
            return 1.0
        miss = 1.0
        for i in range(k):
            miss *= (n - forged - i) / (n - i)
        return 1.0 - miss
    n = 1909
    f10 = math.ceil(n * 0.10)
    return {
        "pool": n,
        "forged_10pct": f10,
        "sample_1pct_prob": round(prob(n, f10, math.ceil(n * 0.01)) * 100, 2),
        "sample_5pct_prob": round(prob(n, f10, math.ceil(n * 0.05)) * 100, 2),
    }


def main():
    print("PHASE 1-3 VERIFICATION & SKIP-RATE COMPARISON (0 mismatches required!)")
    header = f"{'bsz':>5} {'trees':>5} {'oldRow%':>8} {'dirRow%':>8} {'bktRow%':>8} {'oldPr%':>7} {'dirPr%':>7} {'flgPr%':>7} {'treeSk%':>8} {'mis':>4}"
    print(header)
    print("-" * len(header))
    total_mis = 0
    for bsz, nt in [(256, 25), (256, 100), (256, 200), (1024, 100), (4096, 100)]:
        r = run_comparison(bsz, nt)
        total_mis += r["mis"]
        print(
            f"{r['bsz']:5d} {r['trees']:5d} "
            f"{r['old_row_skip']:8.2f} {r['dir_row_skip']:8.2f} {r['bkt_row_skip']:8.2f} "
            f"{r['old_pair_skip']:7.2f} {r['dir_pair_skip']:7.2f} {r['flag_pair_skip']:7.2f} "
            f"{r['tree_work_skip']:8.2f} {r['mis']:4d}",
            flush=True,
        )
    print()
    print("PHASE 4 (Interval-bounded Reverse Chan after 1e9 spike):", verify_phase4_cancellation())
    print("PHASE 5 (Fiat-Shamir Spot-Check Detection Odds):", verify_phase5_spot_prob())
    if total_mis > 0:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
