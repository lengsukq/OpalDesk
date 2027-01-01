//! Reed-Solomon erasure coding over GF(2^8), ported byte-for-byte from the
//! daemon's `ReedSolomonFec.java` (bridge, 217 lines).
//!
//! Systematic Cauchy generator matrix over GF(2^8) with primitive polynomial
//! `0x11D`, decoded by Gauss-Jordan elimination. No third-party FEC crate is
//! used (task brief §5.5). The math (tables, Cauchy coefficients, encode and
//! decode paths, including the exact audio/zero-parity special cases) is
//! identical to the Java original; golden vectors extracted from the Java
//! classes lock the port byte-for-byte in `tests/fec_recovery.rs`.

use std::sync::OnceLock;

use opal_contract::TransportError;

/// Primitive polynomial of GF(2^8) (`0x11D`, as in the daemon).
const PRIMITIVE_POLY: u16 = 0x11D;
/// Field size (2^8).
const FIELD_SIZE: usize = 256;
/// Hard limit on the total shard count (one byte of shard index).
const MAX_TOTAL_SHARDS: usize = 255;

struct Tables {
    exp: [u8; 512],
    log: [u8; 256],
    /// Flat 256x256 multiplication table (`MUL_TABLE[a][b]` at `a << 8 | b`).
    mul: Vec<u8>,
}

static TABLES: OnceLock<Tables> = OnceLock::new();

fn tables() -> &'static Tables {
    TABLES.get_or_init(|| {
        let mut exp = [0u8; 512];
        let mut log = [0u8; 256];
        let mut x: u16 = 1;
        // Index loops mirror the Java static initializer exactly; the exp
        // table is written and later read at `i` and `i - 255` respectively.
        #[allow(clippy::needless_range_loop)]
        for i in 0..255usize {
            exp[i] = x as u8;
            log[x as usize] = i as u8;
            x <<= 1;
            if x & 0x100 != 0 {
                x ^= PRIMITIVE_POLY;
            }
        }
        for i in 255..512usize {
            exp[i] = exp[i - 255];
        }
        let mut mul = vec![0u8; FIELD_SIZE * FIELD_SIZE];
        for a in 0..FIELD_SIZE {
            for b in 0..FIELD_SIZE {
                let v = if a == 0 || b == 0 {
                    0
                } else {
                    exp[log[a] as usize + log[b] as usize] as usize
                };
                mul[(a << 8) | b] = v as u8;
            }
        }
        Tables { exp, log, mul }
    })
}

/// GF(2^8) multiplication (identical to `ReedSolomonFec.gfMul`).
fn gf_mul(a: u8, b: u8) -> u8 {
    let t = tables();
    t.mul[(usize::from(a) << 8) | usize::from(b)]
}

/// GF(2^8) multiplicative inverse (identical to `ReedSolomonFec.gfInv`).
///
/// Returns an error for the zero element, mirroring the Java
/// `ArithmeticException("Division by zero in GF(2^8)")`.
fn gf_inv(a: u8) -> Result<u8, TransportError> {
    if a == 0 {
        return Err(TransportError::Protocol(
            "Division by zero in GF(2^8)".to_string(),
        ));
    }
    let t = tables();
    Ok(t.exp[255 - usize::from(t.log[usize::from(a)])])
}

/// Cauchy coefficient for parity row `parity_row` and data column `data_col`
/// (identical to `ReedSolomonFec.cauchyCoeff`).
fn cauchy_coeff(
    parity_row: usize,
    data_col: usize,
    parity_count: usize,
) -> Result<u8, TransportError> {
    gf_inv((parity_row ^ (parity_count + data_col)) as u8)
}

/// Validates shard geometry the same way the Java encoder does.
fn validate_data_shards(data_shards: &[Vec<u8>]) -> Result<usize, TransportError> {
    if data_shards.is_empty() {
        return Err(TransportError::Protocol(
            "dataShards must be non-empty".to_string(),
        ));
    }
    let shard_len = data_shards[0].len();
    for (i, shard) in data_shards.iter().enumerate() {
        if shard.len() != shard_len {
            return Err(TransportError::Protocol(format!(
                "All data shards must be non-null and equal length (shard {i}: {} vs {shard_len})",
                shard.len()
            )));
        }
    }
    Ok(shard_len)
}

/// Encodes `parity_count` Reed-Solomon parity shards from equal-length
/// `data_shards`. Port of `ReedSolomonFec.encodeParity`.
pub fn encode_parity(
    data_shards: &[Vec<u8>],
    parity_count: usize,
) -> Result<Vec<Vec<u8>>, TransportError> {
    if parity_count > MAX_TOTAL_SHARDS {
        return Err(TransportError::Protocol(format!(
            "parityCount must be <= {MAX_TOTAL_SHARDS}"
        )));
    }
    let data_count = data_shards.len();
    if data_count + parity_count > MAX_TOTAL_SHARDS {
        return Err(TransportError::Protocol(format!(
            "Total shards exceed GF(2^8) limit: {}",
            data_count + parity_count
        )));
    }
    let shard_len = validate_data_shards(data_shards)?;
    if parity_count == 0 {
        return Ok(Vec::new());
    }
    let t = tables();
    let mut parity = vec![vec![0u8; shard_len]; parity_count];
    for (p, dst) in parity.iter_mut().enumerate() {
        for (j, src) in data_shards.iter().enumerate() {
            let coeff = cauchy_coeff(p, j, parity_count)?;
            let row = &t.mul[(usize::from(coeff)) << 8..(usize::from(coeff) + 1) << 8];
            for (b, dst_byte) in dst.iter_mut().enumerate() {
                *dst_byte ^= row[usize::from(src[b])];
            }
        }
    }
    Ok(parity)
}

/// Recovers all `data_count` data shards from any `data_count` present shards
/// among `shards[0 .. data_count + parity_count - 1]`.
///
/// `shards[i] == None` marks a missing shard. Port of `ReedSolomonFec.decode`
/// (the `boolean[] present` flag array becomes `Option`).
pub fn decode_shards(
    shards: &[Option<Vec<u8>>],
    data_count: usize,
    parity_count: usize,
) -> Result<Vec<Vec<u8>>, TransportError> {
    if data_count == 0 || data_count + parity_count > MAX_TOTAL_SHARDS {
        return Err(TransportError::Protocol(format!(
            "Invalid shard counts: data={data_count} parity={parity_count}"
        )));
    }
    let total = data_count + parity_count;
    if shards.len() < total {
        return Err(TransportError::Protocol(format!(
            "shards array must have length >= {total}, got {}",
            shards.len()
        )));
    }

    let mut shard_len: Option<usize> = None;
    let mut selected = Vec::with_capacity(data_count);
    let mut all_data_present = true;
    for (i, slot) in shards.iter().enumerate().take(total) {
        if let Some(shard) = slot {
            let len = shard.len();
            match shard_len {
                None => shard_len = Some(len),
                Some(prev) if prev != len => {
                    return Err(TransportError::Protocol(format!(
                        "Mismatched shard length at index {i}: {len} vs {prev}"
                    )));
                }
                _ => {}
            }
            if selected.len() < data_count {
                selected.push(i);
            }
        } else if i < data_count {
            all_data_present = false;
        }
    }
    if selected.len() < data_count {
        return Err(TransportError::Protocol(format!(
            "Insufficient shards to decode: need {data_count}, got {}",
            selected.len()
        )));
    }
    let shard_len = shard_len.unwrap_or_default();

    if all_data_present {
        return Ok((0..data_count)
            .map(|d| shards[d].clone().unwrap_or_default())
            .collect());
    }

    // Build the square encoding matrix of the selected shards: identity rows
    // for present data shards, Cauchy rows for parity shards.
    let mut mat = vec![vec![0u8; data_count]; data_count];
    for (r, &idx) in selected.iter().enumerate() {
        if idx < data_count {
            mat[r][idx] = 1;
        } else {
            let p = idx - data_count;
            for (c, cell) in mat[r].iter_mut().enumerate() {
                *cell = cauchy_coeff(p, c, parity_count)?;
            }
        }
    }
    let inv = invert_matrix(&mat)?;

    let mut out = vec![Vec::new(); data_count];
    for (d, out_d) in out.iter_mut().enumerate() {
        if let Some(shard) = &shards[d] {
            *out_d = shard.clone();
            continue;
        }
        let mut dst = vec![0u8; shard_len];
        for (c, &coeff) in inv[d].iter().enumerate() {
            if coeff == 0 {
                continue;
            }
            let t = tables();
            let row = &t.mul[(usize::from(coeff)) << 8..(usize::from(coeff) + 1) << 8];
            let src = shards[selected[c]]
                .as_ref()
                .expect("selected shards are present by construction");
            for (b, dst_byte) in dst.iter_mut().enumerate() {
                *dst_byte ^= row[usize::from(src[b])];
            }
        }
        *out_d = dst;
    }
    Ok(out)
}

/// Gauss-Jordan inversion over GF(2^8). Port of `ReedSolomonFec.invertMatrix`.
fn invert_matrix(matrix: &[Vec<u8>]) -> Result<Vec<Vec<u8>>, TransportError> {
    let n = matrix.len();
    let mut aug = vec![vec![0u8; 2 * n]; n];
    for (r, row) in matrix.iter().enumerate() {
        aug[r][..n].copy_from_slice(row);
        aug[r][n + r] = 1;
    }
    for col in 0..n {
        let mut pivot = col;
        while pivot < n && aug[pivot][col] == 0 {
            pivot += 1;
        }
        if pivot == n {
            return Err(TransportError::Protocol(
                "Singular GF(2^8) decoding matrix".to_string(),
            ));
        }
        if pivot != col {
            aug.swap(col, pivot);
        }
        let inv_pivot = gf_inv(aug[col][col])?;
        for cell in aug[col].iter_mut() {
            *cell = gf_mul(*cell, inv_pivot);
        }
        for r in 0..n {
            if r == col {
                continue;
            }
            let factor = aug[r][col];
            if factor == 0 {
                continue;
            }
            for j in 0..2 * n {
                aug[r][j] ^= gf_mul(factor, aug[col][j]);
            }
        }
    }
    Ok(aug.iter().map(|row| row[n..].to_vec()).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn data_shard(byte: u8, len: usize) -> Vec<u8> {
        (0..len).map(|i| byte.wrapping_add(i as u8)).collect()
    }

    #[test]
    fn gf_arithmetic_basics() {
        assert_eq!(gf_mul(0, 123), 0);
        assert_eq!(gf_mul(1, 201), 201);
        // a * inv(a) == 1
        for a in 1..=255u8 {
            assert_eq!(gf_mul(a, gf_inv(a).unwrap()), 1, "inverse of {a}");
        }
        // Distributivity sanity: (x ^ y) * z == x*z ^ y*z
        for (x, y, z) in [(3u8, 200u8, 77u8), (255, 128, 9), (17, 17, 200)] {
            let left = gf_mul(x ^ y, z);
            let right = gf_mul(x, z) ^ gf_mul(y, z);
            assert_eq!(left, right);
        }
    }

    #[test]
    fn encode_rejects_invalid_input() {
        assert!(encode_parity(&[], 1).is_err());
        let shards = vec![vec![1u8; 8], vec![1u8; 9]];
        assert!(encode_parity(&shards, 1).is_err());
        let shards = vec![vec![1u8; 8]; 250];
        assert!(encode_parity(&shards, 10).is_err());
    }

    #[test]
    fn decode_rejects_insufficient_shards() {
        let shards = vec![Some(vec![1u8; 4]), None, Some(vec![2u8; 4])];
        assert!(decode_shards(&shards, 2, 2).is_err());
    }

    #[test]
    fn roundtrip_two_data_one_parity_all_combinations() {
        let data = vec![data_shard(10, 64), data_shard(200, 64)];
        let parity = encode_parity(&data, 1).unwrap();
        assert_eq!(parity.len(), 1);
        // Recover with each single shard missing.
        for missing in 0..2usize {
            let mut slots: Vec<Option<Vec<u8>>> = data.iter().cloned().map(Some).collect();
            slots[missing] = None;
            slots.push(Some(parity[0].clone()));
            let out = decode_shards(&slots, 2, 1).unwrap();
            assert_eq!(out, data, "missing shard {missing}");
        }
    }

    #[test]
    fn roundtrip_mixed_loss_matrix() {
        // 8 data shards, 4 parity: every combination of exactly 4 losses must
        // recover (MDS property of the Cauchy construction).
        let data: Vec<Vec<u8>> = (0..8).map(|i| data_shard(i * 17 + 3, 33)).collect();
        let parity = encode_parity(&data, 4).unwrap();
        let mut all: Vec<Vec<u8>> = data.clone();
        all.extend(parity.iter().cloned());

        // Sample deterministic loss patterns (not all C(12,4) = 495, but
        // covering every shard position as missing at least once).
        let patterns: Vec<Vec<usize>> = vec![
            vec![0, 1, 2, 3],
            vec![0, 4, 8, 9],
            vec![3, 7, 10, 11],
            vec![4, 5, 6, 7],
            vec![0, 5, 7, 8],
            vec![1, 6, 9, 11],
        ];
        for pattern in patterns {
            let slots: Vec<Option<Vec<u8>>> = all
                .iter()
                .enumerate()
                .map(|(i, s)| {
                    if pattern.contains(&i) {
                        None
                    } else {
                        Some(s.clone())
                    }
                })
                .collect();
            let out = decode_shards(&slots, 8, 4).unwrap();
            assert_eq!(out, data, "loss pattern {pattern:?}");
        }
    }

    #[test]
    fn all_data_present_fast_path() {
        let data = vec![data_shard(1, 10), data_shard(2, 10)];
        let slots = data.iter().cloned().map(Some).collect::<Vec<_>>();
        let out = decode_shards(&slots, 2, 0).unwrap();
        assert_eq!(out, data);
    }
}
