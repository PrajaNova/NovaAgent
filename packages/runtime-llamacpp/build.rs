#[cfg(not(feature = "native"))]
fn main() {}

#[cfg(feature = "native")]
fn main() {
    use std::env;
    use std::fs;
    use std::path::{Path, PathBuf};

    fn env_path(key: &str, default_rel: &str) -> PathBuf {
        if let Ok(val) = env::var(key) {
            return PathBuf::from(val);
        }
        let home = env::var("HOME").unwrap_or_else(|_| panic!("{key} unset and HOME unset"));
        PathBuf::from(home).join(default_rel)
    }

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let is_android = target_os == "android";

    let llama_dir = env_path("LLAMA_CPP_DIR", "bench-llamacpp/llama.cpp");
    let header = llama_dir.join("include/llama.h");
    if !header.is_file() {
        panic!(
            "llama.cpp checkout not found at {} (missing {}). Set LLAMA_CPP_DIR to a llama.cpp checkout at commit 8fc9d4a.",
            llama_dir.display(),
            header.display()
        );
    }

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
    let ocl_library = env_path(
        "OPENCL_LIBRARY",
        "bench-llamacpp/ocl-prefix/lib/libOpenCL.so",
    );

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
    let out_path = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR unset"));

    if is_android {
        let candidates = [
            lib_dir.join("libadreno-opencl-kernels.so"),
            dst.join("build/bin/libadreno-opencl-kernels.so"),
        ];
        if let Some(src) = candidates.iter().find(|p| p.is_file()) {
            let dest = out_path.join("libadreno-opencl-kernels.so");
            fs::copy(src, &dest).expect("copy libadreno-opencl-kernels.so into OUT_DIR");
            println!("cargo:warning=ADRENO_KERNELS={}", dest.display());
        } else {
            println!("cargo:warning=libadreno-opencl-kernels.so not found in CMake output");
        }
    }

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
        && (lib_dir.join("libkleidiai.a").is_file() || kleidiai_dir.join("libkleidiai.a").is_file())
    {
        println!("cargo:rustc-link-lib=static=kleidiai");
    }

    let ndk_sysroot = if is_android {
        env::var("ANDROID_NDK_HOME").ok().and_then(|ndk| {
            let prebuilt = Path::new(&ndk).join("toolchains/llvm/prebuilt");
            ["darwin-arm64", "darwin-x86_64", "linux-x86_64"]
                .into_iter()
                .map(|host| prebuilt.join(host).join("sysroot"))
                .find(|p| p.is_dir())
        })
    } else {
        None
    };

    if is_android {
        if let Some(sysroot) = &ndk_sysroot {
            // Do NOT add the NDK's usr/lib/aarch64-linux-android folder itself to the link
            // search path: it also holds libc.a, libm.a and libdl.a, and the linker would pick
            // those static copies over the system's shared libraries, embedding a private bionic
            // whose getauxval() crashes at startup. Copy only the two C++ archives we need.
            let arch_lib = sysroot.join("usr/lib/aarch64-linux-android");
            let stl_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR")).join("ndk-stl");
            fs::create_dir_all(&stl_dir).expect("create ndk-stl dir");
            for name in ["libc++_static.a", "libc++abi.a"] {
                let src = arch_lib.join(name);
                if src.is_file() {
                    fs::copy(&src, stl_dir.join(name)).expect("copy NDK C++ archive");
                }
            }
            println!("cargo:rustc-link-search=native={}", stl_dir.display());
        }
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
        if lib_dir.join("libggml-metal.a").is_file() {
            println!("cargo:rustc-link-lib=static=ggml-metal");
        }
        if lib_dir.join("libggml-blas.a").is_file() {
            println!("cargo:rustc-link-lib=static=ggml-blas");
        }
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
        bindgen = bindgen
            .clang_arg("-target")
            .clang_arg("aarch64-linux-android28");
        if let Some(sysroot) = &ndk_sysroot {
            bindgen = bindgen.clang_arg(format!("--sysroot={}", sysroot.display()));
        }
    }

    bindgen
        .generate()
        .expect("unable to generate llama.h bindings")
        .write_to_file(out_path.join("bindings.rs"))
        .expect("unable to write bindings.rs");
}
