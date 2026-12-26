//! Embedding + BM25 retrieval eval over `fresh.txt` or `heldout.txt`.
//!
//! EMBED_MODEL=/path/to/embed.gguf EVAL_SET=tools/eval/heldout.txt EMBED_GRID=1 \
//!   EVAL_BASELINE_OUT=tools/eval/embed_out.json \
//!   cargo test -p nova-ffi --features runtime-llamacpp --release retrieval_embed_report -- --ignored --nocapture

use std::collections::{BTreeMap, HashSet};
use std::path::PathBuf;
use std::time::Instant;

use nova_brain::retrieval::{
    pick_top, select_results, select_results_relative, split_request, CatalogIndex,
    RetrievalConfig, ScoredEntry,
};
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
        .filter(|s| !s.entry.kind.is_none())
        .take(limit)
        .map(|s| s.entry.id.clone())
        .collect()
}

fn format_summary_line(label: &str, st: &Stats, is_heldout: bool) -> String {
    let r1 = Stats::ratio(st.hit1, st.want);
    let r3 = Stats::ratio(st.hit3, st.want);
    if is_heldout {
        let sr3 = Stats::ratio(st.skill_hit3, st.skill_lines);
        format!(
            "BASELINE {label}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) skill@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
            r1 * 100.0,
            st.hit1,
            st.want,
            r3 * 100.0,
            st.hit3,
            st.want,
            sr3 * 100.0,
            st.skill_hit3,
            st.skill_lines,
            st.full,
            st.lines,
            st.chitchat_wrong,
            st.extra,
        )
    } else {
        format!(
            "BASELINE {label}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
            r1 * 100.0,
            st.hit1,
            st.want,
            r3 * 100.0,
            st.hit3,
            st.want,
            st.full,
            st.lines,
            st.chitchat_wrong,
            st.extra,
        )
    }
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
    let cat_off_start = Instant::now();
    let index_off =
        CatalogIndex::build_with_none_and_search(&embedder, &specs, &skills, true, false)
            .expect("embed catalog (search text off)");
    let catalog_embed_ms_off = cat_off_start.elapsed().as_secs_f64() * 1000.0;

    let cat_on_start = Instant::now();
    let index_on = CatalogIndex::build_with_none_and_search(&embedder, &specs, &skills, true, true)
        .expect("embed catalog (search text on)");
    let catalog_embed_ms_on = cat_on_start.elapsed().as_secs_f64() * 1000.0;

    let embed_pass = |label: &str| {
        let mut req_vecs: Vec<Vec<f32>> = Vec::with_capacity(rows.len());
        let mut ctx_vecs: Vec<Option<Vec<f32>>> = Vec::with_capacity(rows.len());
        let mut part_vecs: Vec<Vec<(String, Vec<f32>)>> = Vec::with_capacity(rows.len());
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

            let q = row.ctx_req.as_deref().unwrap_or(row.req);
            let parts = split_request(q);
            if parts.len() > 1 {
                let texts: Vec<String> = parts.iter().map(|s| (*s).to_string()).collect();
                let vecs = embedder.embed(&texts).expect("embed split parts");
                part_vecs.push(texts.into_iter().zip(vecs).collect());
            } else {
                part_vecs.push(Vec::new());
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
        let cat_ms = if label == "on" {
            catalog_embed_ms_on
        } else {
            catalog_embed_ms_off
        };
        println!(
            "TIMING search_text={label} model={} catalog_embed_ms={cat_ms:.1} request_embed_mean_ms={mean_ms:.2} request_embed_p95_ms={p95_ms:.2} requests={}",
            embedder.model_id(),
            rows.len()
        );
        (req_vecs, ctx_vecs, part_vecs)
    };

    let (req_vecs_off, ctx_vecs_off, part_vecs_off) = embed_pass("off");
    let (req_vecs_on, ctx_vecs_on, part_vecs_on) = embed_pass("on");

    let run_report = |tag: &str,
                      index: &CatalogIndex,
                      req_vecs: &[Vec<f32>],
                      ctx_vecs: &[Option<Vec<f32>>],
                      part_vecs: &[Vec<(String, Vec<f32>)>],
                      use_search_text: bool| {
        let default_cfg = RetrievalConfig {
            use_search_text,
            ..RetrievalConfig::default()
        };
        let emb_only_cfg = RetrievalConfig {
            w_emb: 1.0,
            w_bm25: 0.0,
            ..default_cfg
        };

        let mut pickers = vec!["embed", "embed+bm25", "embed+bm25+cut"];
        if is_heldout {
            pickers.push("embed+bm25 ctx");
        }
        pickers.extend([
            "embed+bm25 v2",
            "embed+bm25 v2 none",
            "embed+bm25 v2 relfloor",
            "router+embed",
        ]);

        let score_row_v2 = |i: usize, row: &EvalRow<'_>, cfg: &RetrievalConfig| {
            let (q, v) = match (&row.ctx_req, &ctx_vecs[i]) {
                (Some(cq), Some(cv)) => (cq.as_str(), cv.as_slice()),
                _ => (row.req, req_vecs[i].as_slice()),
            };
            let part_refs: Vec<(&str, &[f32])> = part_vecs[i]
                .iter()
                .map(|(pq, pv)| (pq.as_str(), pv.as_slice()))
                .collect();
            index.score_merged((q, v), &part_refs, cfg)
        };

        println!("=== search_text={tag} ===");
        let mut pickers_json = serde_json::Map::new();
        for picker in pickers {
            let mut total = Stats::default();
            let mut total_at3 = Stats::default();
            let mut by_group: BTreeMap<String, Stats> = BTreeMap::new();

            for (i, row) in rows.iter().enumerate() {
                let picks = match picker {
                    "embed" => {
                        let ranked =
                            index.score_with_embedding(row.req, &req_vecs[i], &emb_only_cfg);
                        picks_from_scored(&ranked, MAX_HITS)
                    }
                    "embed+bm25" => {
                        let ranked =
                            index.score_with_embedding(row.req, &req_vecs[i], &default_cfg);
                        picks_from_scored(&ranked, MAX_HITS)
                    }
                    "embed+bm25+cut" => {
                        let ranked =
                            index.score_with_embedding(row.req, &req_vecs[i], &default_cfg);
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
                    "embed+bm25 v2" => {
                        let split = score_row_v2(i, row, &default_cfg);
                        let top = pick_top(&split, MAX_HITS, None);
                        picks_from_scored(&top, MAX_HITS)
                    }
                    "embed+bm25 v2 none" => {
                        let split = score_row_v2(i, row, &default_cfg);
                        let top = pick_top(&split, MAX_HITS, Some(default_cfg.m_none));
                        picks_from_scored(&top, MAX_HITS)
                    }
                    "embed+bm25 v2 relfloor" => {
                        let split = score_row_v2(i, row, &default_cfg);
                        let cut = select_results_relative(&split.ranked, &default_cfg);
                        picks_from_scored(&cut, cut.len())
                    }
                    "router+embed" => {
                        let q = row.ctx_req.as_deref().unwrap_or(row.req);
                        let split = score_row_v2(i, row, &default_cfg);
                        let mut out: Vec<String> = Vec::with_capacity(MAX_HITS);
                        for tool in nova_brain::router::predict(q) {
                            if !out.iter().any(|p| p == tool) {
                                out.push(tool.to_string());
                            }
                        }
                        let emb = pick_top(&split, MAX_HITS, Some(default_cfg.m_none));
                        for s in emb {
                            if out.len() >= MAX_HITS {
                                break;
                            }
                            if !out.iter().any(|p| p == &s.entry.id) {
                                out.push(s.entry.id.clone());
                            }
                        }
                        out
                    }
                    _ => unreachable!(),
                };

                total.record(row, &picks);
                total_at3.record(row, &picks[..picks.len().min(3)]);
                if let Some(g) = row.group {
                    by_group
                        .entry(g.to_string())
                        .or_default()
                        .record(row, &picks);
                }
            }

            println!(
                "{}",
                format_summary_line(&format!("{picker} [{tag}]"), &total, is_heldout)
            );
            println!(
                "{}",
                format_summary_line(&format!("{picker} [{tag}] @3"), &total_at3, is_heldout)
            );
            if is_heldout {
                let mut groups_json = serde_json::Map::new();
                for (g, st) in &by_group {
                    let gr1 = Stats::ratio(st.hit1, st.want);
                    let gr3 = Stats::ratio(st.hit3, st.want);
                    let gsr3 = Stats::ratio(st.skill_hit3, st.skill_lines);
                    println!(
                        "  GROUP {picker} [{tag}]/{g}: recall@1={:.1}% ({}/{}) recall@3={:.1}% ({}/{}) skill@3={:.1}% ({}/{}) full={}/{} chitchat_wrong={} extra_picks={}",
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
                pickers_json.insert(picker.to_string(), total.to_json(false));
            }
        }
        pickers_json
    };

    let _off_json = run_report(
        "off",
        &index_off,
        &req_vecs_off,
        &ctx_vecs_off,
        &part_vecs_off,
        false,
    );
    let pickers_json = run_report(
        "on",
        &index_on,
        &req_vecs_on,
        &ctx_vecs_on,
        &part_vecs_on,
        true,
    );

    if std::env::var("EMBED_GRID").as_deref() != Ok("0") {
        let on_cfg = RetrievalConfig {
            use_search_text: true,
            ..RetrievalConfig::default()
        };
        for w_emb in [0.8_f32, 0.9, 1.0] {
            for m_none in [0.05_f32, 0.08, 0.11] {
                let cfg = RetrievalConfig {
                    w_emb,
                    w_bm25: 1.0 - w_emb,
                    m_none,
                    ..on_cfg
                };
                let mut total = Stats::default();
                let mut total_at3 = Stats::default();
                for (i, row) in rows.iter().enumerate() {
                    let (q, v) = match (&row.ctx_req, &ctx_vecs_on[i]) {
                        (Some(cq), Some(cv)) => (cq.as_str(), cv.as_slice()),
                        _ => (row.req, req_vecs_on[i].as_slice()),
                    };
                    let part_refs: Vec<(&str, &[f32])> = part_vecs_on[i]
                        .iter()
                        .map(|(pq, pv)| (pq.as_str(), pv.as_slice()))
                        .collect();
                    let split = index_on.score_merged((q, v), &part_refs, &cfg);
                    let top = pick_top(&split, MAX_HITS, Some(cfg.m_none));
                    let picks = picks_from_scored(&top, MAX_HITS);
                    total.record(row, &picks);
                    total_at3.record(row, &picks[..picks.len().min(3)]);
                }
                let r3 = Stats::ratio(total.hit3, total.want);
                println!(
                    "GRID [on] w_emb={w_emb:.2} M={m_none:.2}: recall@3={:.1}% ({}/{}) chitchat_wrong={} chitchat_wrong@3={}",
                    r3 * 100.0,
                    total.hit3,
                    total.want,
                    total.chitchat_wrong,
                    total_at3.chitchat_wrong,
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
