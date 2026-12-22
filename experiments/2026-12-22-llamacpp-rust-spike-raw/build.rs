use std::env;
use std::path::{Path, PathBuf};

fn env_path(key: &str, default_rel: &str) -> PathBuf {
    if let Ok(val) = env::var(key) {
        return PathBuf::from(val);
    }
    let home = env::var("HOME").unwrap_or_else(|_| panic!("{key} unset and HOME unset"));
    PathBuf::from(home).join(default_rel)
}

fn main() {
    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let is_android = target_os == "android";

    let llama_dir = env_path("LLAMA_CPP_DIR", "bench-llamacpp/llama.cpp");
    let header = llama_dir.join("include/llama.h");
    assert!(
        header.is_file(),
        "llama.cpp header not found at {}",
        header.display()
    );

    println!("cargo:rerun-if-env-changed=LLAMA_CPP_DIR");
    println!("cargo:rerun-if-env-changed=OPENCL_INCLUDE_DIR");
    println!("cargo:rerun-if-env-changed=OPENCL_LIBRARY");
    println!("cargo:rerun-if-env-changed=ANDROID_NDK_HOME");
    println!("cargo:rerun-if-changed={}", header.display());

    let mut config = cmake::Config::new(&llama_dir);
    config
        .profile("Release")
        .define("CMAKE_BUILD_TYPE", "Release")
        .define("CMAKE_INSTALL_LIBDIR", "lib")
        .define("BUILD_SHARED_LIBS", "OFF")
        .define("GGML_NATIVE", "OFF")
        .define("GGML_OPENMP", "OFF")
        .define("GGML_LLAMAFILE", "OFF")
        .define("LLAMA_OPENSSL", "OFF")
        .define("LLAMA_BUILD_COMMON", "OFF")
        .define("LLAMA_BUILD_APP", "OFF")
        .define("LLAMA_BUILD_TOOLS", "OFF")
        .define("LLAMA_BUILD_EXAMPLES", "OFF")
        .define("LLAMA_BUILD_TESTS", "OFF")
        .define("LLAMA_BUILD_SERVER", "OFF")
        .define("LLAMA_BUILD_MTMD", "OFF");

    let ocl_include = env_path("OPENCL_INCLUDE_DIR", "bench-llamacpp/ocl-prefix/include");
    let ocl_library = env_path("OPENCL_LIBRARY", "bench-llamacpp/ocl-prefix/lib/libOpenCL.so");

    if is_android {
        config
            .define("ANDROID_ABI", "arm64-v8a")
            .define("ANDROID_PLATFORM", "android-28")
            .define("ANDROID_STL", "c++_static")
            .define("GGML_OPENCL", "ON")
            .define("GGML_OPENCL_EMBED_KERNELS", "ON")
            .define("GGML_OPENCL_TARGET_VERSION", "300")
            .define("GGML_OPENCL_USE_ADRENO_KERNELS", "ON")
            .define("GGML_OPENCL_USE_ADRENO_BIN_KERNELS", "ON")
            .define("GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH", "ON")
            .define("GGML_CPU_KLEIDIAI", "ON")
            .define("OpenCL_INCLUDE_DIR", &ocl_include)
            .define("OpenCL_LIBRARY", &ocl_library);

        if env::var("CMAKE_TOOLCHAIN_FILE").is_err() {
            if let Ok(ndk) = env::var("ANDROID_NDK_HOME") {
                config.define(
                    "CMAKE_TOOLCHAIN_FILE",
                    Path::new(&ndk).join("build/cmake/android.toolchain.cmake"),
                );
            }
        }
    }

    let dst = config.build();
    let lib_dir = dst.join("lib");
    let kleidiai_dir = dst.join("build/_deps/kleidiai-build");

    println!("cargo:rustc-link-search=native={}", lib_dir.display());
    if kleidiai_dir.is_dir() {
        println!("cargo:rustc-link-search=native={}", kleidiai_dir.display());
    }

    // Link order matters for static archives.
    println!("cargo:rustc-link-lib=static=llama");
    println!("cargo:rustc-link-lib=static=ggml");
    if is_android {
        println!("cargo:rustc-link-lib=static=ggml-opencl");
    }
    println!("cargo:rustc-link-lib=static=ggml-cpu");
    println!("cargo:rustc-link-lib=static=ggml-base");
    if is_android
        && (lib_dir.join("libkleidiai.a").is_file()
            || kleidiai_dir.join("libkleidiai.a").is_file())
    {
        println!("cargo:rustc-link-lib=static=kleidiai");
    }

    if is_android {
        println!("cargo:rustc-link-lib=static=c++_static");
        println!("cargo:rustc-link-lib=static=c++abi");
        if let Some(dir) = ocl_library.parent() {
            println!("cargo:rustc-link-search=native={}", dir.display());
        }
        println!("cargo:rustc-link-lib=dylib=OpenCL");
        println!("cargo:rustc-link-lib=dylib=dl");
        println!("cargo:rustc-link-lib=dylib=m");
        println!("cargo:rustc-link-lib=dylib=log");
    } else if target_os == "macos" {
        println!("cargo:rustc-link-lib=c++");
        println!("cargo:rustc-link-lib=framework=Accelerate");
        println!("cargo:rustc-link-lib=framework=Metal");
        println!("cargo:rustc-link-lib=framework=Foundation");
        println!("cargo:rustc-link-lib=framework=MetalKit");
    }

    let mut bindgen = bindgen::Builder::default()
        .header(header.to_str().unwrap())
        .clang_arg(format!("-I{}", llama_dir.join("include").display()))
        .clang_arg(format!("-I{}", llama_dir.join("ggml/include").display()))
        .allowlist_function("llama_.*")
        .allowlist_type("llama_.*")
        .allowlist_var("LLAMA_.*")
        .parse_callbacks(Box::new(bindgen::CargoCallbacks::new()));

    if is_android {
        bindgen = bindgen.clang_arg("-target").clang_arg("aarch64-linux-android28");
        if let Ok(ndk) = env::var("ANDROID_NDK_HOME") {
            let sysroot =
                Path::new(&ndk).join("toolchains/llvm/prebuilt/darwin-x86_64/sysroot");
            if sysroot.is_dir() {
                bindgen = bindgen.clang_arg(format!("--sysroot={}", sysroot.display()));
            }
        }
    }

    let out_path = PathBuf::from(env::var("OUT_DIR").unwrap());
    bindgen
        .generate()
        .expect("unable to generate llama.h bindings")
        .write_to_file(out_path.join("bindings.rs"))
        .expect("unable to write bindings.rs");
}
