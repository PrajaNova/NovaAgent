use std::collections::{BTreeSet, HashMap};
use std::path::Path;
use std::process::Command;

use serde_json::Value;

#[derive(Debug, Clone, PartialEq, Eq)]
struct Edge {
    from: String,
    to: String,
}

fn is_adapter(name: &str, manifest_path: Option<&str>) -> bool {
    if let Some(path) = manifest_path {
        let normalized = path.replace('\\', "/");
        if normalized.contains("/crates/adapters/") {
            return true;
        }
    }
    ["runtime-", "format-", "source-", "store-"]
        .iter()
        .any(|prefix| name.starts_with(prefix))
}

fn check_layers(edges: &[Edge], adapters: &BTreeSet<String>) -> Vec<String> {
    const BRAIN_ALLOWED: &[&str] = &["nova-types", "nova-policy", "nova-ports"];
    let mut violations = Vec::new();

    for edge in edges {
        // (a) nova-brain depends only on nova-types, nova-policy, nova-ports.
        if edge.from == "nova-brain" && !BRAIN_ALLOWED.contains(&edge.to.as_str()) {
            violations.push(format!(
                "rule (a): {} -> {} (nova-brain may only depend on {:?})",
                edge.from, edge.to, BRAIN_ALLOWED
            ));
        }

        // (b) no adapter crate depends on nova-brain or another adapter.
        if adapters.contains(&edge.from) && (edge.to == "nova-brain" || adapters.contains(&edge.to))
        {
            violations.push(format!(
                "rule (b): {} -> {} (adapter may not depend on nova-brain or another adapter)",
                edge.from, edge.to
            ));
        }

        // (c) only nova-ffi depends on adapters.
        if adapters.contains(&edge.to) && edge.from != "nova-ffi" {
            violations.push(format!(
                "rule (c): {} -> {} (only nova-ffi may depend on adapters)",
                edge.from, edge.to
            ));
        }

        // (d) nova-ports depends only on nova-types.
        if edge.from == "nova-ports" && edge.to != "nova-types" {
            violations.push(format!(
                "rule (d): {} -> {} (nova-ports may only depend on nova-types)",
                edge.from, edge.to
            ));
        }
    }

    violations
}

fn workspace_metadata() -> (BTreeSet<String>, Vec<Edge>, BTreeSet<String>) {
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let workspace_root = manifest_dir.join("../..");
    let output = Command::new("cargo")
        .args(["metadata", "--format-version", "1", "--no-deps"])
        .current_dir(workspace_root)
        .output()
        .expect("run cargo metadata");
    assert!(
        output.status.success(),
        "cargo metadata failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let meta: Value = serde_json::from_slice(&output.stdout).expect("parse cargo metadata JSON");
    let member_ids: BTreeSet<&str> = meta["workspace_members"]
        .as_array()
        .expect("workspace_members array")
        .iter()
        .filter_map(Value::as_str)
        .collect();

    let mut id_to_name = HashMap::new();
    let mut member_names = BTreeSet::new();
    let mut adapters = BTreeSet::new();

    let packages = meta["packages"].as_array().expect("packages array");
    for pkg in packages {
        let id = pkg["id"].as_str().expect("package id");
        if !member_ids.contains(id) {
            continue;
        }
        let name = pkg["name"].as_str().expect("package name").to_string();
        let manifest_path = pkg["manifest_path"].as_str();
        id_to_name.insert(id, name.clone());
        if is_adapter(&name, manifest_path) {
            adapters.insert(name.clone());
        }
        member_names.insert(name);
    }

    let mut edges = Vec::new();
    for pkg in packages {
        let id = pkg["id"].as_str().expect("package id");
        let Some(from) = id_to_name.get(id) else {
            continue;
        };
        if let Some(deps) = pkg["dependencies"].as_array() {
            for dep in deps {
                if dep["kind"].as_str() == Some("dev") {
                    continue;
                }
                let to = dep["name"].as_str().expect("dep name");
                if member_names.contains(to) {
                    edges.push(Edge {
                        from: from.clone(),
                        to: to.to_string(),
                    });
                }
            }
        }
    }

    (member_names, edges, adapters)
}

#[test]
fn layer_rules_hold() {
    let (members, edges, adapters) = workspace_metadata();
    assert!(
        members.contains("nova-ports"),
        "nova-ports crate is missing from workspace members: {members:?}"
    );
    let violations = check_layers(&edges, &adapters);
    assert!(
        violations.is_empty(),
        "layer rule violations:\n{}",
        violations.join("\n")
    );
}

#[test]
fn layers_test_catches_a_bad_edge() {
    let adapters = BTreeSet::from(["runtime-hosted".to_string()]);
    let edges = vec![Edge {
        from: "nova-brain".to_string(),
        to: "runtime-hosted".to_string(),
    }];
    let violations = check_layers(&edges, &adapters);
    assert!(
        violations
            .iter()
            .any(|v| v.contains("nova-brain -> runtime-hosted")),
        "expected violation naming nova-brain -> runtime-hosted, got: {violations:?}"
    );
}
