//! Prints one or two pages of a Hugging Face search: `cargo run -p source-hf --example list_catalog -- gemma`.
use source_hf::hf_catalog::{HfCatalogClient, HfSearchQuery};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let client = HfCatalogClient::new();
    let query = HfSearchQuery {
        text: std::env::args().nth(1).unwrap_or_default(),
        ..Default::default()
    };
    for g in client.fetch_tag_groups(None)? {
        println!("tags {}: {}", g.kind, g.tags.len());
    }
    let mut cursor = None;
    for page_no in 1..=2 {
        let page = client.search(&query, cursor.as_deref(), None)?;
        println!("-- page {page_no}: {} models", page.entries.len());
        for e in &page.entries {
            let tested = if e.tested { "tested" } else { "untested" };
            println!(
                "{} | {} | {} files | {} | {tested}",
                e.id,
                e.file_name,
                e.files.len(),
                e.architecture
            );
        }
        cursor = page.next_cursor;
        if cursor.is_none() {
            break;
        }
    }
    Ok(())
}
