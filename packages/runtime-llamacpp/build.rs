#[cfg(not(feature = "native"))]
fn main() {}

#[cfg(feature = "native")]
fn main() {
    use std::collections::BTreeSet;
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

    fn find_archive_dir(root: &Path, file_name: &str) -> Option<PathBuf> {
        let entries = fs::read_dir(root).ok()?;
        let mut subdirs = Vec::new();
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                subdirs.push(path);
            } else if path.file_name().and_then(|n| n.to_str()) == Some(file_name) {
                return path.parent().map(Path::to_path_buf);
            }
        }
        for dir in subdirs {
            if let Some(found) = find_archive_dir(&dir, file_name) {
                return Some(found);
            }
        }
        None
    }

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let is_android = target_os == "android";
    let is_ios = target_os == "ios";
    // aarch64-apple-ios-sim: the simulator SDK and target triple.
    let is_ios_sim = is_ios && env::var("TARGET").unwrap_or_default().ends_with("-sim");
    let ios_min = env::var("IPHONEOS_DEPLOYMENT_TARGET").unwrap_or_else(|_| "15.0".to_string());
    let ios_sdk = if is_ios_sim {
        "iphonesimulator"
    } else {
        "iphoneos"
    };
    let ios_sysroot = if is_ios {
        let out = std::process::Command::new("xcrun")
            .args(["--sdk", ios_sdk, "--show-sdk-path"])
            .output()
            .expect("run xcrun to find the iOS SDK");
        Some(String::from_utf8_lossy(&out.stdout).trim().to_string())
    } else {
        None
    };

    let manifest_dir =
        PathBuf::from(env::var("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR unset"));
    let shim_dir = manifest_dir.join("shim");
    let shim_header = shim_dir.join("nova_chat.h");
    let shim_cpp = shim_dir.join("nova_chat.cpp");
    let shim_cmake = shim_dir.join("CMakeLists.txt");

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
    println!("cargo:rerun-if-env-changed=IPHONEOS_DEPLOYMENT_TARGET");
    println!("cargo:rerun-if-changed={}", header.display());
    println!("cargo:rerun-if-changed={}", shim_header.display());
    println!("cargo:rerun-if-changed={}", shim_cpp.display());
    println!("cargo:rerun-if-changed={}", shim_cmake.display());

    let mut config = cmake::Config::new(&shim_dir);
    config
        .profile("Release")
        .define("LLAMA_CPP_DIR", &llama_dir)
        .define("CMAKE_BUILD_TYPE", "Release")
        .define("CMAKE_INSTALL_LIBDIR", "lib")
        .define("BUILD_SHARED_LIBS", "OFF")
        .define("GGML_NATIVE", "OFF")
        .define("GGML_OPENMP", "OFF")
        .define("GGML_LLAMAFILE", "OFF")
        .define("LLAMA_OPENSSL", "OFF")
        .define("LLAMA_BUILD_COMMON", "ON")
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

    if let Some(sysroot) = &ios_sysroot {
        config
            .define("CMAKE_OSX_SYSROOT", sysroot)
            .define("CMAKE_OSX_DEPLOYMENT_TARGET", &ios_min)
            .define("GGML_METAL", "ON")
            .define("GGML_METAL_EMBED_LIBRARY", "ON");
    }

    let dst = config.build();
    let lib_dir = dst.join("lib");
    let build_dir = dst.join("build");
    let kleidiai_dir = build_dir.join("llama.cpp/_deps/kleidiai-build");
    let out_path = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR unset"));

    if is_android {
        let candidates = [
            lib_dir.join("libadreno-opencl-kernels.so"),
            build_dir.join("bin/libadreno-opencl-kernels.so"),
            build_dir.join("llama.cpp/bin/libadreno-opencl-kernels.so"),
        ];
        if let Some(src) = candidates.iter().find(|p| p.is_file()) {
            let dest = out_path.join("libadreno-opencl-kernels.so");
            fs::copy(src, &dest).expect("copy libadreno-opencl-kernels.so into OUT_DIR");
            println!("cargo:warning=ADRENO_KERNELS={}", dest.display());
        } else {
            println!("cargo:warning=libadreno-opencl-kernels.so not found in CMake output");
        }
    }

    let mut search_dirs = BTreeSet::new();
    search_dirs.insert(lib_dir.clone());
    if kleidiai_dir.is_dir() {
        search_dirs.insert(kleidiai_dir.clone());
    }

    let mut static_libs = vec![
        "nova_chat",
        "llama-common",
        "llama-common-base",
        "cpp-httplib",
        "llama",
        "ggml",
    ];
    if is_android {
        static_libs.push("ggml-opencl");
    }
    static_libs.push("ggml-cpu");
    static_libs.push("ggml-base");

    for lib in &static_libs {
        let archive = format!("lib{lib}.a");
        if !lib_dir.join(&archive).is_file() {
            if let Some(dir) = find_archive_dir(&build_dir, &archive) {
                search_dirs.insert(dir);
            }
        }
    }
    if is_android
        && !lib_dir.join("libkleidiai.a").is_file()
        && !kleidiai_dir.join("libkleidiai.a").is_file()
    {
        if let Some(dir) = find_archive_dir(&build_dir, "libkleidiai.a") {
            search_dirs.insert(dir);
        }
    }
    for dir in &search_dirs {
        println!("cargo:rustc-link-search=native={}", dir.display());
    }

    // Link order matters for static archives.
    for lib in &static_libs {
        println!("cargo:rustc-link-lib=static={lib}");
    }
    if is_android
        && search_dirs
            .iter()
            .any(|d| d.join("libkleidiai.a").is_file())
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
            let stl_dir =
                PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR unset")).join("ndk-stl");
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
    } else if target_os == "macos" || is_ios {
        for extra in ["ggml-metal", "ggml-blas"] {
            let archive = format!("lib{extra}.a");
            if lib_dir.join(&archive).is_file() {
                println!("cargo:rustc-link-lib=static={extra}");
            } else if let Some(dir) = find_archive_dir(&build_dir, &archive) {
                println!("cargo:rustc-link-search=native={}", dir.display());
                println!("cargo:rustc-link-lib=static={extra}");
            }
        }
        println!("cargo:rustc-link-lib=c++");
        println!("cargo:rustc-link-lib=framework=Accelerate");
        println!("cargo:rustc-link-lib=framework=Metal");
        println!("cargo:rustc-link-lib=framework=Foundation");
        println!("cargo:rustc-link-lib=framework=MetalKit");

        // ggml-metal's `@available` checks call `__isPlatformVersionAtLeast` from clang's runtime, which rustc's
        // `-nodefaultlibs` link leaves out. Link it for the cdylib; `-bundle` keeps it out of the staticlib, where
        // Xcode's own link adds it.
        let rt = if is_ios_sim {
            "clang_rt.iossim"
        } else if is_ios {
            "clang_rt.ios"
        } else {
            "clang_rt.osx"
        };
        let sdk = if is_ios { ios_sdk } else { "macosx" };
        let out = std::process::Command::new("xcrun")
            .args(["--sdk", sdk, "clang", "--print-runtime-dir"])
            .output()
            .expect("run xcrun to find clang's runtime");
        let rt_dir = PathBuf::from(String::from_utf8_lossy(&out.stdout).trim());
        if rt_dir.join(format!("lib{rt}.a")).is_file() {
            println!("cargo:rustc-link-search=native={}", rt_dir.display());
            println!("cargo:rustc-link-lib=static:-bundle={rt}");
        } else {
            println!("cargo:warning=lib{rt}.a not found in {}", rt_dir.display());
        }
    }

    let mut bindgen = bindgen::Builder::default()
        .header(shim_header.to_str().unwrap())
        .clang_arg(format!("-I{}", shim_dir.display()))
        .clang_arg(format!("-I{}", llama_dir.join("include").display()))
        .clang_arg(format!("-I{}", llama_dir.join("ggml/include").display()))
        .allowlist_function("llama_.*")
        .allowlist_type("llama_.*")
        .allowlist_var("LLAMA_.*")
        .allowlist_function("nova_.*")
        .allowlist_type("nova_.*")
        .parse_callbacks(Box::new(bindgen::CargoCallbacks::new()));

    if is_android {
        bindgen = bindgen
            .clang_arg("-target")
            .clang_arg("aarch64-linux-android28");
        if let Some(sysroot) = &ndk_sysroot {
            bindgen = bindgen.clang_arg(format!("--sysroot={}", sysroot.display()));
        }
    }

    if let Some(sysroot) = &ios_sysroot {
        let triple = if is_ios_sim {
            format!("arm64-apple-ios{ios_min}-simulator")
        } else {
            format!("arm64-apple-ios{ios_min}")
        };
        bindgen = bindgen
            .clang_arg("-target")
            .clang_arg(triple)
            .clang_arg(format!("-isysroot{sysroot}"));
    }

    bindgen
        .generate()
        .expect("unable to generate nova_chat.h bindings")
        .write_to_file(out_path.join("bindings.rs"))
        .expect("unable to write bindings.rs");
}
