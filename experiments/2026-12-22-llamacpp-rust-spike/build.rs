use std::env;
use std::path::Path;

fn main() {
    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("android") {
        return;
    }

    // llama-cpp-sys-2's `opencl` feature leaves the final -lOpenCL link to the
    // top-level crate so the device ICD loader can satisfy it at runtime.
    println!("cargo:rerun-if-env-changed=OPENCL_LIBRARY");
    if let Ok(lib_path) = env::var("OPENCL_LIBRARY") {
        if let Some(dir) = Path::new(&lib_path).parent() {
            println!("cargo:rustc-link-search=native={}", dir.display());
        }
    } else if let Ok(home) = env::var("HOME") {
        let dir = Path::new(&home).join("bench-llamacpp/ocl-prefix/lib");
        if dir.is_dir() {
            println!("cargo:rustc-link-search=native={}", dir.display());
        }
    }
    println!("cargo:rustc-link-lib=dylib=OpenCL");
}
