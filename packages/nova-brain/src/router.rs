//! Small multi-label linear tool router (one-vs-rest logistic regression) over signed hashed
//! features (lowercased word unigrams, word bigrams, char trigrams; 8192 buckets).
//!
//! Weights are trained offline by `tools/router/train.py` (Python stdlib only), quantized to
//! signed `i8` per label, and embedded via `include_bytes!`.

use std::collections::HashMap;
use std::sync::LazyLock;

const WEIGHTS: &[u8] = include_bytes!("router_weights.bin");

const MAGIC: &[u8; 4] = b"NVRT";
const VERSION: u32 = 1;
const UNIGRAM_W: f32 = 2.0;
const BIGRAM_W: f32 = 1.5;
const CHAR3_W: f32 = 0.5;

struct RouterModel {
    num_buckets: usize,
    threshold: f32,
    max_tools: usize,
    labels: Vec<&'static str>,
    scales: Vec<f32>,
    biases: Vec<f32>,
    weights: &'static [u8],
}

static MODEL: LazyLock<RouterModel> = LazyLock::new(|| parse_model(WEIGHTS));

fn read_u16(buf: &[u8], pos: &mut usize) -> u16 {
    let bytes: [u8; 2] = buf[*pos..*pos + 2].try_into().expect("truncated u16");
    *pos += 2;
    u16::from_le_bytes(bytes)
}

fn read_u32(buf: &[u8], pos: &mut usize) -> u32 {
    let bytes: [u8; 4] = buf[*pos..*pos + 4].try_into().expect("truncated u32");
    *pos += 4;
    u32::from_le_bytes(bytes)
}

fn read_f32(buf: &[u8], pos: &mut usize) -> f32 {
    let bytes: [u8; 4] = buf[*pos..*pos + 4].try_into().expect("truncated f32");
    *pos += 4;
    f32::from_le_bytes(bytes)
}

fn parse_model(buf: &'static [u8]) -> RouterModel {
    assert!(buf.len() >= 24, "router_weights.bin too short");
    assert_eq!(&buf[0..4], MAGIC, "bad router_weights.bin magic");
    let mut pos = 4;
    let version = read_u32(buf, &mut pos);
    assert_eq!(version, VERSION, "unsupported router_weights.bin version");
    let num_buckets = read_u32(buf, &mut pos) as usize;
    assert!(
        num_buckets > 0 && num_buckets.is_power_of_two(),
        "num_buckets must be a power of two"
    );
    let num_labels = read_u32(buf, &mut pos) as usize;
    let threshold = read_f32(buf, &mut pos);
    let max_tools = read_u32(buf, &mut pos) as usize;

    let mut labels = Vec::with_capacity(num_labels);
    for _ in 0..num_labels {
        let len = read_u16(buf, &mut pos) as usize;
        let name = std::str::from_utf8(&buf[pos..pos + len]).expect("label must be UTF-8");
        pos += len;
        labels.push(name);
    }

    let mut scales = Vec::with_capacity(num_labels);
    let mut biases = Vec::with_capacity(num_labels);
    for _ in 0..num_labels {
        scales.push(read_f32(buf, &mut pos));
        biases.push(read_f32(buf, &mut pos));
    }

    let expected_weights = num_labels * num_buckets;
    assert_eq!(
        buf.len() - pos,
        expected_weights,
        "router_weights.bin size mismatch"
    );
    RouterModel {
        num_buckets,
        threshold,
        max_tools,
        labels,
        scales,
        biases,
        weights: &buf[pos..],
    }
}

fn fnv1a_32(bytes: &[u8]) -> u32 {
    let mut h: u32 = 0x811c_9dc5;
    for &b in bytes {
        h ^= u32::from(b);
        h = h.wrapping_mul(0x0100_0193);
    }
    h
}

fn tokenize(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    for ch in text.chars() {
        if ch.is_ascii_uppercase() {
            cur.push(ch.to_ascii_lowercase());
        } else if ch.is_ascii_lowercase() || ch.is_ascii_digit() {
            cur.push(ch);
        } else if !cur.is_empty() {
            out.push(std::mem::take(&mut cur));
        }
    }
    if !cur.is_empty() {
        out.push(cur);
    }
    out
}

fn extract_features(text: &str, num_buckets: usize) -> Vec<(usize, f32)> {
    let words = tokenize(text);
    if words.is_empty() {
        return Vec::new();
    }
    let mask = num_buckets - 1;
    let mut acc: HashMap<usize, f32> = HashMap::new();
    let mut add = |key: &[u8], weight: f32| {
        let h = fnv1a_32(key);
        let bucket = (h as usize) & mask;
        let sign = if (h >> 31) == 0 { 1.0 } else { -1.0 };
        *acc.entry(bucket).or_insert(0.0) += sign * weight;
    };

    let mut key = Vec::with_capacity(32);
    let mut padded = Vec::with_capacity(32);
    for w in &words {
        let wb = w.as_bytes();
        key.clear();
        key.extend_from_slice(b"w:");
        key.extend_from_slice(wb);
        add(&key, UNIGRAM_W);

        padded.clear();
        padded.push(b' ');
        padded.extend_from_slice(wb);
        padded.push(b' ');
        for tri in padded.windows(3) {
            key.clear();
            key.extend_from_slice(b"c:");
            key.extend_from_slice(tri);
            add(&key, CHAR3_W);
        }
    }
    for pair in words.windows(2) {
        key.clear();
        key.extend_from_slice(b"b:");
        key.extend_from_slice(pair[0].as_bytes());
        key.push(b'_');
        key.extend_from_slice(pair[1].as_bytes());
        add(&key, BIGRAM_W);
    }

    let norm_sq: f32 = acc.values().map(|v| v * v).sum();
    if norm_sq <= 0.0 {
        return Vec::new();
    }
    let inv_norm = 1.0 / norm_sq.sqrt();
    let mut out: Vec<(usize, f32)> = acc
        .into_iter()
        .filter(|(_, v)| *v != 0.0)
        .map(|(b, v)| (b, v * inv_norm))
        .collect();
    out.sort_unstable_by_key(|(b, _)| *b);
    out
}

fn sigmoid(z: f32) -> f32 {
    if z >= 0.0 {
        1.0 / (1.0 + (-z).exp())
    } else {
        let ez = z.exp();
        ez / (1.0 + ez)
    }
}

fn score_all_with(model: &RouterModel, input: &str) -> Vec<f32> {
    let feats = extract_features(input, model.num_buckets);
    if feats.is_empty() {
        return vec![0.0; model.labels.len()];
    }
    let mut probs = Vec::with_capacity(model.labels.len());
    for l in 0..model.labels.len() {
        let row = &model.weights[l * model.num_buckets..(l + 1) * model.num_buckets];
        let mut dot = 0.0_f32;
        for &(b, val) in &feats {
            dot += f32::from(row[b] as i8) * val;
        }
        probs.push(sigmoid(model.biases[l] + model.scales[l] * dot));
    }
    probs
}

/// Predicts up to 3 model-facing tool names for `input`, or an empty list for chit-chat and
/// general questions.
pub fn predict(input: &str) -> Vec<&'static str> {
    let model = &*MODEL;
    let probs = score_all_with(model, input);
    let mut hits: Vec<(usize, f32)> = probs
        .into_iter()
        .enumerate()
        .filter(|(_, p)| *p >= model.threshold)
        .collect();
    hits.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    hits.into_iter()
        .take(model.max_tools)
        .map(|(i, _)| model.labels[i])
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;
    use std::collections::HashSet;

    #[test]
    fn weights_are_small_and_cover_model_tools() {
        assert!(
            WEIGHTS.len() < 1_000_000,
            "weights exceed 1 MB: {} bytes",
            WEIGHTS.len()
        );
        let model = &*MODEL;
        let model_names: HashSet<String> = crate::tool_specs::model_specs()
            .into_iter()
            .map(|s| s.name)
            .filter(|n| n != "search_tools" && n != "skill_read")
            .collect();
        let label_set: HashSet<String> = model.labels.iter().map(|s| (*s).to_string()).collect();
        assert_eq!(label_set, model_names);
    }

    #[test]
    fn matches_python_parity_vectors() {
        let raw = include_str!("../../../tools/router/parity.json");
        let doc: Value = serde_json::from_str(raw).expect("valid parity.json");
        let model = &*MODEL;

        let py_labels: Vec<&str> = doc["labels"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(model.labels, py_labels);

        let py_th = doc["threshold"].as_f64().unwrap() as f32;
        assert!((model.threshold - py_th).abs() < 1e-6);

        let mut max_diff = 0.0_f32;
        for vec in doc["vectors"].as_array().unwrap() {
            let text = vec["text"].as_str().unwrap();
            let expected_probs: Vec<f32> = vec["probs"]
                .as_array()
                .unwrap()
                .iter()
                .map(|v| v.as_f64().unwrap() as f32)
                .collect();
            let expected_pred: Vec<&str> = vec["predicted"]
                .as_array()
                .unwrap()
                .iter()
                .map(|v| v.as_str().unwrap())
                .collect();

            let got_probs = score_all_with(model, text);
            assert_eq!(got_probs.len(), expected_probs.len());
            for (i, (&got, &exp)) in got_probs.iter().zip(&expected_probs).enumerate() {
                let diff = (got - exp).abs();
                if diff > max_diff {
                    max_diff = diff;
                }
                assert!(
                    diff < 1e-4,
                    "text={text:?} label={} got={got} exp={exp} diff={diff}",
                    model.labels[i]
                );
            }
            let got_pred = predict(text);
            assert_eq!(got_pred, expected_pred, "text={text:?}");
        }
        eprintln!("parity max probability diff: {max_diff:.2e}");
    }
}

#[cfg(test)]
mod fresh {
    /// Prints the picks for each line of `ROUTER_FRESH` (`request|tool,tool`) and the coverage.
    #[test]
    #[ignore]
    fn router_fresh_report() {
        let Ok(path) = std::env::var("ROUTER_FRESH") else {
            return;
        };
        let text = std::fs::read_to_string(path).expect("read fresh set");
        let (mut want, mut got, mut full, mut total, mut extra) = (0, 0, 0, 0, 0);
        for line in text.lines().filter(|l| l.contains('|')) {
            let (req, gold) = line.split_once('|').expect("request|tools");
            let gold: Vec<&str> = gold.split(',').filter(|g| !g.is_empty()).collect();
            let picks = super::predict(req);
            let hit = gold
                .iter()
                .filter(|g| picks.iter().any(|p| p == *g))
                .count();
            total += 1;
            want += gold.len();
            got += hit;
            extra += picks.len() - hit;
            if hit == gold.len() && (!gold.is_empty() || picks.is_empty()) {
                full += 1;
            } else {
                println!("MISS {req} | want {gold:?} got {picks:?}");
            }
        }
        println!("FRESH full={full}/{total} tools={got}/{want} extra_picks={extra}");
    }
}
