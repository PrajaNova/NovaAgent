use source_hf::hf_catalog::HfCatalogClient;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let client = HfCatalogClient::new();
    let entries = client.fetch_catalog()?;
    for entry in entries {
        let size = client
            .fetch_file_info(&entry.id, &entry.sha, &entry.file_name)
            .ok()
            .and_then(|i| i.size_bytes)
            .map(|b| format!("{:.2} GB", b as f64 / 1_000_000_000.0))
            .unwrap_or_else(|| "unknown".to_string());
        println!(
            "{} | {} | {} | {}",
            entry.id, entry.file_name, size, entry.architecture
        );
    }
    Ok(())
}
