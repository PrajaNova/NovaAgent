//! Embedding + BM25 retrieval eval over `fresh.txt` or `heldout.txt`.
//!
//! EMBED_MODEL=/path/to/embed.gguf EVAL_SET=tools/eval/heldout.txt EMBED_GRID=1 \
//!   EVAL_BASELINE_OUT=tools/eval/embed_out.json \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release retrieval_embed_report -- --ignored --nocapture

use std::collections::{BTreeMap, HashSet};
use std::path::PathBuf;
use std::time::Instant;

use nova_brain::retrieval::{select_results, CatalogIndex, RetrievalConfig, ScoredEntry};
use nova_brain::search_tools::MAX_HITS;
use nova_ports::Embedder;
use runtime_llamacpp::LlamaEmbedder;

fn resolve_path(raw: &str, must_exist: bool) -> PathBuf {
    let p = PathBuf::from(raw);
    if p.is_absolute() || (must_exist && p.exists()) {
        return p;
    }
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../..")
        .join(p)
}

fn load_shipped_skills() -> Vec<nova_types::Skill> {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
    let mut folders: Vec<PathBuf> = std::fs::read_dir(&root)
        .expect("packages/skills exists")
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.is_dir())
        .collect();
    folders.sort();
    let names: HashSet<String> = nova_brain::tool_specs::all_specs()
        .into_iter()
        .map(|s| s.name)
        .collect();
    folders
        .into_iter()
        .filter_map(|dir| {
            let id = dir.file_name()?.to_str()?;
            let text = std::fs::read_to_string(dir.join("SKILL.md")).ok()?;
            nova_brain::skills::parse_skill(id, &text, &names)
        })
        .collect()
}

fn round4(x: f64) -> f64 {
    (x * 10_000.0).round() / 10_000.0
}

struct EvalRow<'a> {
    group: Option<&'a str>,
    req: &'a str,
    ctx_req: Option<String>,
    gold: Vec<&'a str>,
    skill: Option<&'a str>,
}

#[derive(Default)]
struct Stats {
    lines: usize,
    want: usize,
    hit1: usize,
    hit3: usize,
    full: usize,
    chitchat_lines: usize,
    chitchat_wrong: usize,
    extra: usize,
    skill_lines: usize,
    skill_hit3: usize,
}

impl Stats {
    fn record(&mut self, row: &EvalRow<'_>, picks: &[String]) {
        let top1 = &picks[..picks.len().min(1)];
        let top3 = &picks[..picks.len().min(3)];
        let h1 = row
            .gold
            .iter()
            .filter(|g| top1.iter().any(|p| p == *g))
            .count();
        let h3 = row
            .gold
            .iter()
            .filter(|g| top3.iter().any(|p| p == *g))
            .count();
        let wrong = picks
            .iter()
            .filter(|p| {
                !row.gold.contains(&p.as_str()) && row.skill.is_none_or(|sk| p.as_str() != sk)
            })
            .count();
        let s_hit = row.skill.is_some_and(|sk| top3.iter().any(|p| p == sk));
        let is_full = if row.gold.is_empty() {
            picks.is_empty()
        } else {
            h3 == row.gold.len()
        };

        self.lines += 1;
        self.want += row.gold.len();
        self.hit1 += h1;
        self.hit3 += h3;
        self.extra += wrong;
        if row.gold.is_empty() {
            self.chitchat_lines += 1;
            self.chitchat_wrong += picks.len();
        }
        if is_full {
            self.full += 1;
        }
        if row.skill.is_some() {
            self.skill_lines += 1;
            if s_hit {
                self.skill_hit3 += 1;
            }
        }
    }

    fn ratio(num: usize, den: usize) -> f64 {
        if den > 0 {
            num as f64 / den as f64
        } else {
            0.0
        }
    }

    fn to_json(&self, with_skill: bool) -> serde_json::Value {
        let mut obj = serde_json::json!({
            "recall_at_1": round4(Self::ratio(self.hit1, self.want)),
            "recall_at_3": round4(Self::ratio(self.hit3, self.want)),
            "hit_at_1": self.hit1,
            "hit_at_3": self.hit3,
            "gold_total": self.want,
            "full_match": self.full,
            "lines": self.lines,
            "chitchat_lines": self.chitchat_lines,
            "chitchat_wrong": self.chitchat_wrong,
            "extra_picks": self.extra,
        });
        if with_skill {
            let map = obj.as_object_mut().expect("object");
            map.insert(
                "skill_recall_at_3".to_string(),
                serde_json::json!(round4(Self::ratio(self.skill_hit3, self.skill_lines))),
            );
            map.insert(
                "skill_hit_at_3".to_string(),
                serde_json::json!(self.skill_hit3),
            );
            map.insert(
                "skill_lines".to_string(),
                serde_json::json!(self.skill_lines),
            );
        }
        obj
    }
}

fn picks_from_scored(scored: &[ScoredEntry<'_>], limit: usize) -> Vec<String> {
    scored
        .iter()
        .take(limit)
        .map(|s| s.entry.id.clone())
        .collect()
}

#[test]
#[ignore]
fn retrieval_embed_report() {
    let Ok(model_path) = std::env::var("EMBED_MODEL") else {
        return;
    };
    let Ok(eval_set) = std::env::var("EVAL_SET") else {
        return;
    };
    let text = std::fs::read_to_string(resolve_path(&eval_set, true)).expect("read EVAL_SET");
    let specs = nova_brain::tool_specs::model_specs();
    let skills = load_shipped_skills();

    let is_heldout = eval_set.ends_with("heldout.txt")
        || text
            .lines()
            .map(str::trim)
            .find(|l| !l.is_empty() && !l.starts_with('#') && l.contains('|'))
            .is_some_and(|l| l.split('|').count() == 4);

    let rows: Vec<EvalRow<'_>> = if is_heldout {
        text.lines()
            .map(str::trim)
            .filter(|l| !l.is_empty() && !l.starts_with('#') && l.contains('|'))
            .map(|line| {
                let mut parts = line.splitn(4, '|');
                let group = parts.next().expect("group").trim();
                let raw_req = parts.next().expect("request").trim();
                let (req, ctx_req) = if group == "followup" {
                    if let Some((earlier, follow)) = raw_req.split_once(" >> ") {
                        let follow = follow.trim();
                        (follow, Some(format!("{} {follow}", earlier.trim())))
                    } else {
                        (raw_req, None)
                    }
                } else {
                    (raw_req, None)
                };
                let gold: Vec<&str> = parts
                    .next()
                    .expect("tools")
                    .split(',')
                    .map(str::trim)
                    .filter(|g| !g.is_empty())
                    .collect();
                let skill = parts.next().map(str::trim).filter(|s| !s.is_empty());
                EvalRow {
                    group: Some(group),
                    req,
                    ctx_req,
                    gold,
                    skill,
                }
            })
            .collect()
    } else {
        text.lines()
            .filter(|l| l.contains('|'))
            .map(|line| {
                let (req, gold) = line.split_once('|').expect("request|tools");
                let gold: Vec<&str> = gold
                    .split(',')
                    .map(str::trim)
                    .filter(|g| !g.is_empty())
                    .collect();
                EvalRow {
                    group: None,
                    req: req.trim(),
                    ctx_req: None,
                    gold,
                    skill: None,
                }
            })
            .collect()
    };

    let embedder = LlamaEmbedder::load(&model_path).expect("load embedding model");
    let cat_start = Instant::now();
    let index = CatalogIndex::build(&embedder, &specs, &skills).expect("embed catalog");
    let catalog_embed_ms = cat_start.elapsed().as_secs_f64() * 1000.0;

    let mut req_vecs: Vec<Vec<f32>> = Vec::with_capacity(rows.len());
    let mut ctx_vecs: Vec<Option<Vec<f32>>> = Vec::with_capacity(rows.len());
    let mut req_times_ms: Vec<f64> = Vec::with_capacity(rows.len());

    for row in &rows {
        let t0 = Instant::now();
        let mut vecs = embedder
            .embed(&[row.req.to_string()])
            .expect("embed request");
        req_times_ms.push(t0.elapsed().as_secs_f64() * 1000.0);
        req_vecs.push(vecs.pop().expect("one vector"));

        if let Some(ctx) = &row.ctx_req {
            let mut cv = embedder
                .embed(std::slice::from_ref(ctx))
                .expect("embed ctx request");
            ctx_vecs.push(cv.pop());
        } else {
            ctx_vecs.push(None);
        }
    }

    let mean_ms = if req_times_ms.is_empty() {
        0.0
    } else {
        req_times_ms.iter().sum::<f64>() / req_times_ms.len() as f64
    };
    let mut sorted_times = req_times_ms.clone();
    sorted_times.sort_by(f64::total_cmp);
    let p95_ms = if sorted_times.is_empty() {
        0.0
    } else {
        let idx = ((sorted_times.len() as f64) * 0.95).ceil() as usize;
        sorted_times[idx.saturating_sub(1).min(sorted_times.len() - 1)]
    };
    println!(
        "TIMING model={} catalog_embed_ms={catalog_embed_ms:.1} request_embed_mean_ms={mean_ms:.2} request_embed_p95_ms={p95_ms:.2} requests={}",
        embedder.model_id(),
        rows.len()
    );

    let default_cfg = RetrievalConfig::default();
    let emb_only_cfg = RetrievalConfig {
        w_emb: 1.0,
        w_bm25: 0.0,
        ..default_cfg
    };

    let mut pickers = vec!["embed", "embed+bm25", "embed+bm25+cut"];
    if is_heldout {
        pickers.push("embed+bm25 ctx");
    }

    let mut pickers_json = serde_json::Map::new();
    for picker in pickers {
        let mut total = Stats::default();
        let mut by_group: BTreeMap<String, Stats> = BTreeMap::new();

        for (i, row) in rows.iter().enumerate() {
            let picks = match picker {
                "embed" => {
                    let ranked = index.score_with_embedding(row.req, &req_vecs[i], &emb_only_cfg);
                    picks_from_scored(&ranked, MAX_HITS)
                }
                "embed+bm25" => {
                    let ranked = index.score_with_embedding(row.req, &req_vecs[i], &default_cfg);
                    picks_from_scored(&ranked, MAX_HITS)
                }
                "embed+bm25+cut" => {
                    let ranked = index.score_with_embedding(row.req, &req_vecs[i], &default_cfg);
                    let cut = select_results(&ranked, &default_cfg);
                    picks_from_scored(&cut, cut.len())
                }
                "embed+bm25 ctx" => {
                    let (q, v) = match (&row.ctx_req, &ctx_vecs[i]) {
                        (Some(cq), Some(cv)) => (cq.as_str(), cv.as_slice()),
                        _ => (row.req, req_vecs[i].as_slice()),
                    };
                    let ranked = index.score_with_embedding(q, v, &default_cfg);
                    picks_from_scored(&ranked, MAX_HITS)
                }
                _ => unreachable!(),
            };

            total.record(row, &picks);
            if let Some(g) = row.group {
                by_group
                    .entry(g.to_string())
                    .or_default()
                    .record(row, &picks);
            }
        }

        let r1 = Stats::ratio(total.hit1, total.want);
        let r3 = Stats::ratio(total.hit3, total.want);
        if is_heldout {
            let sr3 = Stats::ratio(total.skill_hit3, total.skill_lines);
            println!(
                "BASELINE {picker}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) skill@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
                r1 * 100.0,
                total.hit1,
                total.want,
                r3 * 100.0,
                total.hit3,
                total.want,
                sr3 * 100.0,
                total.skill_hit3,
                total.skill_lines,
                total.full,
                total.lines,
                total.chitchat_wrong,
                total.extra,
            );
            let mut groups_json = serde_json::Map::new();
            for (g, st) in &by_group {
                let gr1 = Stats::ratio(st.hit1, st.want);
                let gr3 = Stats::ratio(st.hit3, st.want);
                let gsr3 = Stats::ratio(st.skill_hit3, st.skill_lines);
                println!(
                    "  GROUP {picker}/{g}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) skill@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
                    gr1 * 100.0,
                    st.hit1,
                    st.want,
                    gr3 * 100.0,
                    st.hit3,
                    st.want,
                    gsr3 * 100.0,
                    st.skill_hit3,
                    st.skill_lines,
                    st.full,
                    st.lines,
                    st.chitchat_wrong,
                    st.extra,
                );
                groups_json.insert(g.clone(), st.to_json(true));
            }
            let mut entry = total.to_json(true);
            entry
                .as_object_mut()
                .expect("object")
                .insert("groups".to_string(), serde_json::Value::Object(groups_json));
            pickers_json.insert(picker.to_string(), entry);
        } else {
            println!(
                "BASELINE {picker}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
                r1 * 100.0,
                total.hit1,
                total.want,
                r3 * 100.0,
                total.hit3,
                total.want,
                total.full,
                total.lines,
                total.chitchat_wrong,
                total.extra,
            );
            pickers_json.insert(picker.to_string(), total.to_json(false));
        }
    }

    if std::env::var("EMBED_GRID").as_deref() == Ok("1") {
        for w_emb in [0.5_f32, 0.6, 0.7, 0.8] {
            for t_lo in [0.3_f32, 0.35, 0.4, 0.45] {
                let cfg = RetrievalConfig {
                    w_emb,
                    w_bm25: 1.0 - w_emb,
                    t_lo,
                    ..default_cfg
                };
                let mut total = Stats::default();
                for (i, row) in rows.iter().enumerate() {
                    let ranked = index.score_with_embedding(row.req, &req_vecs[i], &cfg);
                    let cut = select_results(&ranked, &cfg);
                    let picks = picks_from_scored(&cut, cut.len());
                    total.record(row, &picks);
                }
                let r3 = Stats::ratio(total.hit3, total.want);
                println!(
                    "GRID w_emb={w_emb:.2} t_lo={t_lo:.2}: recall@3={:.1}% ({}/{}) chitchat_wrong={}",
                    r3 * 100.0,
                    total.hit3,
                    total.want,
                    total.chitchat_wrong,
                );
            }
        }
    }

    if let Ok(out_path) = std::env::var("EVAL_BASELINE_OUT") {
        let dest = resolve_path(&out_path, false);
        if let Some(parent) = dest.parent() {
            std::fs::create_dir_all(parent).expect("create EVAL_BASELINE_OUT dir");
        }
        let doc = serde_json::json!({
            "set": eval_set,
            "lines": rows.len(),
            "pickers": pickers_json,
        });
        let pretty = serde_json::to_string_pretty(&doc).expect("serialize baseline JSON");
        std::fs::write(&dest, format!("{pretty}\n")).expect("write EVAL_BASELINE_OUT");
    }
}
