use std::{fs, io, path::PathBuf};

const SCHEMAS: &str = "../../protocol/schemas";

fn main() -> io::Result<()> {
    // Re-run when a schema is added or removed, not only when one changes.
    println!("cargo:rerun-if-changed={SCHEMAS}");
    let mut protos: Vec<PathBuf> = fs::read_dir(SCHEMAS)?
        .map(|entry| entry.map(|e| e.path()))
        .collect::<io::Result<_>>()?;
    protos.retain(|p| p.extension().is_some_and(|ext| ext == "proto"));
    protos.sort();
    prost_build::Config::new()
        // `Message::full_name()` gives the value for Envelope.message_type.
        .enable_type_names()
        .compile_protos(&protos, &[SCHEMAS])
}
