use std::{
    env, fs,
    path::{Path, PathBuf},
    process::Command,
};

fn main() {
    assert_eq!(
        env::var("TARGET").unwrap(),
        "x86_64-unknown-linux-gnu",
        "unsupported TypeScript seam target"
    );

    // A dependency build must not run Cargo metadata on the embedder's graph.
    // The generated Rust layout assertions still run at compile time in all profiles.
    println!("cargo:rerun-if-env-changed=GRAALJS_TS_GENERATE");
    let Some(mode) = env::var_os("GRAALJS_TS_GENERATE") else {
        return;
    };
    assert!(
        mode == "check" || mode == "update",
        "expected GRAALJS_TS_GENERATE=check or update"
    );
    println!("cargo:rerun-if-changed=typescript.seam");
    println!("cargo:rerun-if-env-changed=MYNA_JAR");
    let jar = env::var("MYNA_JAR").expect("Set MYNA_JAR to Elide's Myna 0.31.0 jar");
    println!("cargo:rerun-if-changed={jar}");
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("myna");
    let mut java = Command::new("java");
    java.args(["-jar", &jar]);
    let version = java.arg("--version").output().unwrap();
    assert_eq!(String::from_utf8_lossy(&version.stdout).trim(), "0.31.0");
    let status = Command::new("java")
        .args(["-jar", &jar, "generate", "typescript.seam", "--out"])
        .arg(&out)
        .status()
        .unwrap();
    assert!(status.success());

    annotate_bindings(&out);

    // Consume the pinned fork's generated schema from Cargo's actual checkout.
    println!("cargo:rerun-if-changed=generate-layout.py");
    println!("cargo:rerun-if-changed=Cargo.lock");
    let layout = Command::new("python3")
        .args(["generate-layout.py", "--from-cargo"])
        .arg(&out)
        .status()
        .unwrap();
    assert!(layout.success(), "Oxc layout generation failed");

    for path in [
        "src/generated/layout.rs",
        "src/generated/seam.rs",
        "src/generated/snapshots.rs",
        "generated/com/oracle/truffle/js/typescript/TsConfigException.java",
        "generated/com/oracle/truffle/js/typescript/TsConfigSnapshot.java",
        "generated/com/oracle/truffle/js/typescript/TsConfigWriter.java",
        "svm/generated/com/oracle/truffle/js/typescript/TsConfigNativeSnapshot.java",
        "generated/com/oracle/truffle/js/typescript/OxcLayout.java",
        "generated/com/oracle/truffle/js/typescript/TsNativesFFM.java",
        "svm/generated/com/oracle/truffle/js/typescript/TsNatives.java",
        "svm/generated/com/oracle/truffle/js/typescript/TsNativesDirectives.java",
        "svm/generated/META-INF/native-image/dev.elide.myna/com.oracle.truffle.js.typescript.TsNatives/native-image.properties",
    ] {
        println!("cargo:rerun-if-changed={path}");
        let checked_in = Path::new(path);
        let generated = if let Some(resource) = path.strip_prefix("svm/generated/META-INF/") {
            out.join("META-INF").join(resource)
        } else {
            out.join(checked_in.file_name().unwrap())
        };
        if fs::read(checked_in).ok() != Some(fs::read(&generated).unwrap()) {
            assert!(
                mode == "update",
                "{path} is stale. Run GRAALJS_TS_GENERATE=update cargo build --locked"
            );
            fs::create_dir_all(checked_in.parent().unwrap()).unwrap();
            fs::copy(generated, checked_in).unwrap();
        }
    }
}

// Myna 0.31.0 emits unannotated optional columns, validation results and owners.
// Keep the generated sources in the same null-marked package as their clients.
// Check the patterns on every regeneration so generator changes require review.
fn annotate_bindings(out: &Path) {
    let annotate = |name: &str, edits: &[(&str, &str, usize)]| {
        let file = out.join(name);
        let mut source = fs::read_to_string(&file).unwrap();
        for &(before, after, count) in edits {
            assert_eq!(
                source.matches(before).count(),
                count,
                "unexpected {name} signature: {before}"
            );
            source = source.replace(before, after);
        }
        fs::write(file, source).unwrap();
    };
    annotate(
        "TsConfigSnapshot.java",
        &[
            (
                "long[] enumVals",
                "long @org.jspecify.annotations.Nullable [] enumVals",
                1,
            ),
            (
                "HeaderCheck accept",
                "@org.jspecify.annotations.Nullable HeaderCheck accept",
                2,
            ),
            (
                "int[] check",
                "int @org.jspecify.annotations.Nullable [] check",
                3,
            ),
            (
                "int[] validateCols",
                "int @org.jspecify.annotations.Nullable [] validateCols",
                1,
            ),
            (
                "String options_baseUrl(",
                "@org.jspecify.annotations.Nullable String options_baseUrl(",
                1,
            ),
            (
                "String baseUrl()",
                "@org.jspecify.annotations.Nullable String baseUrl()",
                1,
            ),
        ],
    );
    annotate(
        "TsConfigNativeSnapshot.java",
        &[(
            "int[] checkPointer",
            "int @org.jspecify.annotations.Nullable [] checkPointer",
            1,
        )],
    );
    annotate(
        "TsNativesFFM.java",
        &[
            (
                "= matchesLoader(this.compatible_address",
                "= this.compatible_address != null && matchesLoader(this.compatible_address",
                1,
            ),
            (
                "= matchesLoader(this.park_address",
                "= this.park_address != null && matchesLoader(this.park_address",
                1,
            ),
            (
                "NativeDestructor destructor, Thread requiredThread",
                "NativeDestructor destructor, @org.jspecify.annotations.Nullable Thread requiredThread",
                1,
            ),
            (
                "<T> T create(LibraryBinding binding, ResourceFactory<T> factory, MemorySegment",
                "<T> @org.jspecify.annotations.Nullable T create(LibraryBinding binding, ResourceFactory<T> factory, MemorySegment",
                1,
            ),
        ],
    );
}
