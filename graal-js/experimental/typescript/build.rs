use std::{env, path::PathBuf, process::Command};

fn main() {
    println!("cargo:rerun-if-changed=typescript.seam");
    println!("cargo:rerun-if-env-changed=MYNA_JAR");
    let jar = env::var("MYNA_JAR").expect("Set MYNA_JAR to Elide's Myna 0.30.0 jar");
    println!("cargo:rerun-if-changed={jar}");
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("myna");
    let mut java = Command::new("java");
    java.args(["-jar", &jar]);
    let version = java.arg("--version").output().unwrap();
    assert_eq!(String::from_utf8_lossy(&version.stdout).trim(), "0.30.0");
    let status = Command::new("java")
        .args(["-jar", &jar, "generate", "typescript.seam", "--out"])
        .arg(&out)
        .status()
        .unwrap();
    assert!(status.success());

    // Consume the pinned fork's generated schema from Cargo's actual checkout.
    println!("cargo:rerun-if-changed=generate-layout.py");
    println!("cargo:rerun-if-changed=Cargo.lock");
    let layout = Command::new("python3")
        .args(["generate-layout.py", "--from-cargo"])
        .arg(&out)
        .status()
        .unwrap();
    assert!(layout.success(), "Oxc layout generation failed");
}
